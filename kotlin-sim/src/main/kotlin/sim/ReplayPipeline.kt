package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.RoundUtil
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

object ZoneIdCache {
    private val cache = ConcurrentHashMap<String, ZoneId>()
    private val fallback = ZoneId.of("Europe/London")

    private class OffsetSlot {
        var zone: ZoneId? = null
        var epoch15m: Long = Long.MIN_VALUE
        var offsetSec: Int = 0
    }

    private val tlsSlot = ThreadLocal.withInitial { OffsetSlot() }

    fun get(id: String): ZoneId = cache.computeIfAbsent(id) {
        runCatching { ZoneId.of(it) }.getOrElse { fallback }
    }

    /** Fast check whether UTC offset is constant across [startMs, endMs] (true 99.98% of the time). */
    fun constantOffsetOrNull(zone: ZoneId, startMs: Long, endMs: Long): Int? {
        val sSec = Math.floorDiv(startMs, 1000L)
        val eSec = Math.floorDiv(endMs, 1000L)
        val rules = zone.rules
        val offS = rules.getOffset(Instant.ofEpochSecond(sSec)).totalSeconds
        val offE = rules.getOffset(Instant.ofEpochSecond(eSec)).totalSeconds
        return if (offS == offE) offS else null
    }

    fun localSecondsFromMidnightWithOffset(epochMs: Long, offsetSec: Int): Int {
        val epochSec = Math.floorDiv(epochMs, 1000L)
        return Math.floorMod(epochSec + offsetSec, 86400L).toInt()
    }
    /** DST-exact local seconds from midnight without allocating ZonedDateTime or Instant in hot loops. */
    fun localSecondsFromMidnight(zone: ZoneId, epochMs: Long): Int {
        val epochSec = Math.floorDiv(epochMs, 1000L)
        val epoch15m = Math.floorDiv(epochSec, 900L)
        val slot = tlsSlot.get()
        val offsetSec = if (slot.zone === zone && slot.epoch15m == epoch15m) {
            slot.offsetSec
        } else {
            val off = zone.rules.getOffset(Instant.ofEpochSecond(epochSec)).totalSeconds
            slot.zone = zone
            slot.epoch15m = epoch15m
            slot.offsetSec = off
            off
        }
        return Math.floorMod(epochSec + offsetSec, 86400L).toInt()
    }
}

@Serializable
data class TimedBlock(
    val timeAsSeconds: Int,
    val value: Double
)

@Serializable
data class TimedTargetBlock(
    val timeAsSeconds: Int,
    val low: Double,
    val high: Double
)

data class BaseProfileSchedule(
    val name: String,
    val isMmol: Boolean,
    val timezoneId: String,
    val diaHours: Double,
    val peakMinutes: Int,
    val basalBlocks: List<TimedBlock>,
    val isfBlocks: List<TimedBlock>,
    val icBlocks: List<TimedBlock>,
    val targetBlocks: List<TimedTargetBlock>
) {
    val cachedZone: ZoneId = ZoneIdCache.get(timezoneId)
    val maxDailyBasalRaw: Double = basalBlocks.maxOfOrNull { it.value } ?: 0.0
}

data class ProfileSwitchEvent(
    val timestampMs: Long,
    val baseSchedule: BaseProfileSchedule,
    val percentage: Int,
    /** 0L means permanent switch; > 0L means timed override (causal originalDurationMs). */
    val causalDurationMs: Long,
    val timeshiftHours: Int = 0
)

data class EffectiveProfileAtTime(
    val baseName: String,
    val percentage: Int,
    val diaHours: Double,
    val peakMinutes: Int,
    val currentBasalUhr: Double,
    val maxDailyBasalUhr: Double,
    val isfMgdl: Double,
    val icGramsPerU: Double,
    val targetLowMgdl: Double,
    val targetHighMgdl: Double
) {
    val targetMidMgdl: Double get() = (targetLowMgdl + targetHighMgdl) / 2.0
}

class ProfileTimeline(
    switches: List<ProfileSwitchEvent>,
    /** Omnipod Dash BLE CommandLoadProfile revert commit latency (per ProfileSwitchScheduler.kt:28). */
    private val profileRevertCommitLatencyMs: Long = 0L
) {
    private val sorted: List<ProfileSwitchEvent> = run {
        var isSorted = true
        for (i in 1 until switches.size) {
            if (switches[i].timestampMs < switches[i - 1].timestampMs) {
                isSorted = false; break
            }
        }
        if (isSorted) switches else switches.sortedBy { it.timestampMs }
    }

    private fun lookupBlock(blocks: List<TimedBlock>, secFromMidnight: Int): Double {
        if (blocks.isEmpty()) return 0.0
        var chosen = blocks.first().value
        for (b in blocks) {
            if (b.timeAsSeconds <= secFromMidnight) chosen = b.value else break
        }
        return chosen
    }

    private fun lookupTargetBlock(blocks: List<TimedTargetBlock>, secFromMidnight: Int): Pair<Double, Double> {
        if (blocks.isEmpty()) return 5.5 to 5.5
        var chosen = blocks.first().low to blocks.first().high
        for (b in blocks) {
            if (b.timeAsSeconds <= secFromMidnight) chosen = b.low to b.high else break
        }
        return chosen
    }

    private fun activeSwitchAt(timestampMs: Long): ProfileSwitchEvent? {
        if (sorted.isEmpty()) return null
        // Binary search last switch with s.timestampMs <= timestampMs
        var lo = 0
        var hi = sorted.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid].timestampMs <= timestampMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) {
            // Fallback to earliest known permanent switch (unshifted) if before earliest seed
            val firstPerm = sorted.firstOrNull { it.causalDurationMs == 0L } ?: sorted.first()
            return firstPerm.copy(percentage = if (firstPerm.causalDurationMs == 0L) firstPerm.percentage else 100, causalDurationMs = 0L)
        }
        val latest = sorted[idx]
        if (latest.causalDurationMs == 0L || timestampMs < latest.timestampMs + latest.causalDurationMs + profileRevertCommitLatencyMs) {
            return latest
        }
        // Timed override expired -> revert to most recent prior permanent (causalDurationMs == 0L) switch
        for (k in idx - 1 downTo 0) {
            if (sorted[k].causalDurationMs == 0L) return sorted[k]
        }
        return latest.copy(percentage = 100, causalDurationMs = 0L)
    }

    fun resolveSwitchAt(timestampMs: Long): ProfileSwitchEvent? = activeSwitchAt(timestampMs)

    fun basalForSwitchAt(sw: ProfileSwitchEvent, timestampMs: Long): Double {
        val sched = sw.baseSchedule
        val shiftedMs = timestampMs + sw.timeshiftHours * 3_600_000L
        val sec = ZoneIdCache.localSecondsFromMidnight(sched.cachedZone, shiftedMs)
        val scaled = lookupBlock(sched.basalBlocks, sec) * sw.percentage.coerceAtLeast(1) / 100.0
        // Per CommandQueueImplementation.kt:255: EPS stores Omnipod Dash pump-rounded basalBlocks (0.05 U/h step)
        return RoundUtil.roundTo(scaled, 0.05)
    }

    fun basalForSwitchAtFast(sw: ProfileSwitchEvent, timestampMs: Long, constOffsetSec: Int?): Double {
        val sched = sw.baseSchedule
        val shiftedMs = timestampMs + sw.timeshiftHours * 3_600_000L
        val sec = if (constOffsetSec != null) {
            ZoneIdCache.localSecondsFromMidnightWithOffset(shiftedMs, constOffsetSec)
        } else {
            ZoneIdCache.localSecondsFromMidnight(sched.cachedZone, shiftedMs)
        }
        val scaled = lookupBlock(sched.basalBlocks, sec) * sw.percentage.coerceAtLeast(1) / 100.0
        return RoundUtil.roundTo(scaled, 0.05)
    }

    fun resolveAt(timestampMs: Long): EffectiveProfileAtTime? {
        val sw = activeSwitchAt(timestampMs) ?: return null
        val sched = sw.baseSchedule
        val shiftedMs = timestampMs + sw.timeshiftHours * 3_600_000L
        val sec = ZoneIdCache.localSecondsFromMidnight(sched.cachedZone, shiftedMs)

        val baseBasal = lookupBlock(sched.basalBlocks, sec)
        val baseIsf = lookupBlock(sched.isfBlocks, sec)
        val baseIc = lookupBlock(sched.icBlocks, sec)
        val (baseLow, baseHigh) = lookupTargetBlock(sched.targetBlocks, sec)
        val scaled = ProfileScaler.scaleValues(
            baseBasalUhr = baseBasal,
            baseIsfRaw = baseIsf,
            baseIcGramsPerU = baseIc,
            baseTargetLowRaw = baseLow,
            baseTargetHighRaw = baseHigh,
            isMmol = sched.isMmol,
            percentage = sw.percentage
        )
        val maxDailyBasal = (if (sched.basalBlocks.isNotEmpty()) sched.maxDailyBasalRaw else baseBasal) * sw.percentage / 100.0
        return EffectiveProfileAtTime(
            baseName = sched.name,
            percentage = sw.percentage,
            diaHours = sched.diaHours,
            peakMinutes = sched.peakMinutes,
            currentBasalUhr = scaled.basalUhr,
            maxDailyBasalUhr = maxDailyBasal,
            isfMgdl = scaled.isfMgdl,
            icGramsPerU = scaled.icGramsPerU,
            targetLowMgdl = scaled.targetLowMgdl,
            targetHighMgdl = scaled.targetHighMgdl
        )
    }
}

data class LoopSensSample(val timestampMs: Long, val variableSensMgdl: Double?)

/** Exact AndroidAPS IsfForCarbs (24h window, latest sample per 5-minute slot). */
class IsfForCarbsLookup(
    samples: List<LoopSensSample>,
    private val liveSortedList: Boolean = false
) {
    private val backing: List<LoopSensSample> = if (liveSortedList) {
        samples
    } else {
        var isSorted = true
        for (i in 1 until samples.size) {
            if (samples[i].timestampMs < samples[i - 1].timestampMs) {
                isSorted = false; break
            }
        }
        if (isSorted) samples else samples.sortedBy { it.timestampMs }
    }

    companion object {
        private const val WINDOW_MS = 24 * 3_600_000L
        private const val SLOT_MS = 5 * 60_000L
    }

    private fun validVal(idx: Int): Double {
        val v = backing[idx].variableSensMgdl
        return if (v != null && v.isFinite() && v > 0.0) v else Double.NaN
    }

    fun averageMgdl(timestampMs: Long): Double? {
        val newest = lastIndexAtOrBefore(timestampMs)
        val windowStart = timestampMs - WINDOW_MS
        if (newest < 0 || backing[newest].timestampMs <= windowStart) return null
        val newestVal = validVal(newest)
        if (newestVal.isNaN()) return null
        var sum = 0.0
        var count = 0
        var newerSlot = Long.MIN_VALUE
        var i = newest
        while (i >= 0 && backing[i].timestampMs > windowStart) {
            val slot = Math.floorDiv(backing[i].timestampMs, SLOT_MS)
            if (slot != newerSlot) {
                val v = validVal(i)
                if (!v.isNaN()) {
                    sum += v
                    count++
                }
                newerSlot = slot
            }
            i--
        }
        return if (count > 0) sum / count else null
    }

    fun isfMgdl(profile: EffectiveProfileAtTime, timestampMs: Long, resultsUntilMs: Long = timestampMs): Double =
        averageMgdl(resultsUntilMs) ?: profile.isfMgdl

    private fun lastIndexAtOrBefore(timestampMs: Long): Int {
        var low = 0
        var high = backing.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (backing[mid].timestampMs <= timestampMs) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return found
    }
}

object DynIsfSensitivityRatio {
    fun computeRatio(
        adjustSensitivity: Boolean,
        tddLast24h: Double,
        tdd7d: Double,
        tddLast24hCarbs: Double,
        tdd7dCarbs: Double,
        all7DaysHaveCarbs: Boolean
    ): AutosensResult {
        if (!adjustSensitivity || tdd7d <= 0.0 || !tddLast24h.isFinite() || !tdd7d.isFinite()) {
            return AutosensResult(ratio = 1.0, ratioFromTdd = 1.0, ratioFromCarbs = 1.0)
        }
        val tddRatio = tddLast24h / tdd7d
        val carbsRatio = if (tddLast24hCarbs != 0.0 && tdd7dCarbs != 0.0 && all7DaysHaveCarbs) {
            ((tddLast24hCarbs / tdd7dCarbs - 1.0) * 0.6) + 1.0
        } else {
            1.0
        }
        return AutosensResult(
            ratio = if (carbsRatio > 0.0) tddRatio / carbsRatio else tddRatio,
            ratioFromTdd = tddRatio,
            ratioFromCarbs = carbsRatio
        )
    }
}

data class SgvSample(val timestampMs: Long, val mgdl: Double)
data class BolusSample(val timestampMs: Long, val units: Double, val isSmb: Boolean)
data class CarbSample(val timestampMs: Long, val grams: Double)

object IobHistoryMath {
    fun roundUpToMinute(timeMs: Long): Long =
        if (timeMs % 60_000L == 0L) timeMs else (timeMs / 60_000L + 1L) * 60_000L

    /**
     * Exact AndroidAPS bolus + temp basal IOB calculation at [evalTimeMs] given causal cutoff [nowMs].
     */
    fun calculateIobAt(
        evalTimeMs: Long,
        nowMs: Long,
        boluses: List<BolusSample>,
        tempBasals: List<RawTempBasalRecord>,
        profileTimeline: ProfileTimeline,
        sensitivityRatioForBasal: Double = 1.0,
        bolusSnoozeDivisor: Double = 2.0,
        includeZeroTempAfterNow: Boolean = false
    ): IobTotal {
        val profNow = profileTimeline.resolveAt(min(evalTimeMs, nowMs))
            ?: return IobTotal(evalTimeMs)
        val diaHours = profNow.diaHours
        val peakMin = profNow.peakMinutes
        val diaMs = (diaHours * 3_600_000.0).toLong()
        val windowStart = evalTimeMs - diaMs

        val curve = InsulinCurve.paramsFor(peakMin, diaHours)
        val td = curve.td
        val invTau = curve.invTau
        // 1. Bolus IOB
        val bolusTotal = IobTotal(evalTimeMs)
        for (i in boluses.indices) {
            val b = boluses[i]
            if (b.timestampMs > nowMs || b.timestampMs >= evalTimeMs) continue
            if (b.timestampMs < windowStart) continue
            val u = b.units
            if (u == 0.0) continue
            val minAgo = (evalTimeMs - b.timestampMs) / 60_000.0
            if (minAgo >= 0.0 && minAgo < td) {
                val e = exp(-minAgo * invTau)
                bolusTotal.iob += curve.iobAt(u, minAgo, e)
                bolusTotal.activity += curve.activityAt(u, minAgo, e)
            }
            if (u > 0.0 && b.timestampMs > bolusTotal.lastBolusTime) {
                bolusTotal.lastBolusTime = b.timestampMs
            }
            if (!b.isSmb && bolusSnoozeDivisor > 0.0) {
                val snoozeMin = minAgo * bolusSnoozeDivisor
                if (snoozeMin >= 0.0 && snoozeMin < td) {
                    bolusTotal.bolussnooze += curve.iobAt(u, snoozeMin, exp(-snoozeMin * invTau))
                }
            }
        }
        // Also track newest bolus up to nowMs even if outside windowStart (matches persistenceLayer.getNewestBolus)
        for (i in boluses.size - 1 downTo 0) {
            val b = boluses[i]
            if (b.timestampMs <= nowMs && b.units > 0.0) {
                if (b.timestampMs > bolusTotal.lastBolusTime) bolusTotal.lastBolusTime = b.timestampMs
                break
            }
        }
        bolusTotal.round()

        // 2. Temp Basal IOB (per IobCobCalculatorPlugin.kt:693-702 — active temp truncated at nowMs!)
        val basalTotal = IobTotal(evalTimeMs)
        val profNowSwitch = profileTimeline.resolveSwitchAt(min(evalTimeMs, nowMs))
        val calcConstOff = profNowSwitch?.let {
            ZoneIdCache.constantOffsetOrNull(it.baseSchedule.cachedZone, windowStart, evalTimeMs)
        }
        val calcZone = profNowSwitch?.baseSchedule?.cachedZone
        for (idx in tempBasals.indices) {
            val tb = tempBasals[idx]
            if (tb.startMs > nowMs || tb.startMs > evalTimeMs) continue
            if (tb.storedDurationMs <= 0L) continue
            val nextStartBeforeNow = if (idx + 1 < tempBasals.size && tempBasals[idx + 1].startMs <= nowMs) {
                tempBasals[idx + 1].startMs
            } else {
                Long.MAX_VALUE
            }
            val causalEndAtNow = min(min(tb.startMs + tb.storedDurationMs, nextStartBeforeNow), nowMs)
            if (causalEndAtNow <= windowStart) continue
            val effectiveEnd = min(causalEndAtNow, evalTimeMs)
            // Per DurationExtensions.kt:18: TB.getPassedDurationToTimeInMinutes returns Int via roundToInt()
            val realDurationMin = ((effectiveEnd - tb.startMs) / 60_000.0).roundToInt().toDouble()
            if (realDurationMin <= 0.0) continue

            addTempBasalSegmentIob(
                target = basalTotal,
                segStartMs = tb.startMs,
                realDurationMin = realDurationMin,
                rateUhr = tb.rateUhr,
                evalTimeMs = evalTimeMs,
                diaMs = diaMs,
                diaHours = diaHours,
                peakMin = peakMin,
                profileTimeline = profileTimeline,
                sensitivityRatio = sensitivityRatioForBasal,
                curve = curve,
                hintZone = calcZone,
                hintConstOff = calcConstOff
            )
        }
        basalTotal.round()

        if (includeZeroTempAfterNow) {
            val basalWithZt = basalTotal.copy()
            val ztStart = nowMs + 60_000L
            if (ztStart < evalTimeMs) {
                val ztEnd = min(evalTimeMs, ztStart + 240 * 60_000L)
                val ztDurMin = ((ztEnd - ztStart) / 60_000.0).roundToInt().toDouble()
                if (ztDurMin > 0.0) {
                    addTempBasalSegmentIob(
                        target = basalWithZt,
                        segStartMs = ztStart,
                        realDurationMin = ztDurMin,
                        rateUhr = 0.0,
                        evalTimeMs = evalTimeMs,
                        diaMs = diaMs,
                        diaHours = diaHours,
                        peakMin = peakMin,
                        profileTimeline = profileTimeline,
                        sensitivityRatio = sensitivityRatioForBasal,
                        curve = curve,
                        hintZone = calcZone,
                        hintConstOff = calcConstOff
                    )
                }
            }
            basalTotal.iobWithZeroTemp = IobTotal.combine(bolusTotal, basalWithZt.round()).round()
        }

        return IobTotal.combine(bolusTotal, basalTotal).round()
    }

    private fun addTempBasalSegmentIob(
        target: IobTotal,
        segStartMs: Long,
        realDurationMin: Double,
        rateUhr: Double,
        evalTimeMs: Long,
        diaMs: Long,
        diaHours: Double,
        peakMin: Int,
        profileTimeline: ProfileTimeline,
        sensitivityRatio: Double,
        curve: InsulinCurveParams = InsulinCurve.paramsFor(peakMin, diaHours),
        hintZone: ZoneId? = null,
        hintConstOff: Int? = null
    ) {
        // Per IobCobCalculatorPlugin.kt:697: profile = profileFunction.getProfile(t.timestamp)
        val profileAtStart = profileTimeline.resolveSwitchAt(segStartMs) ?: return
        val diaAgo = evalTimeMs - diaMs
        val intervals = ceil(realDurationMin / 5.0).toInt()
        if (intervals <= 0) return
        val td = curve.td
        val invTau = curve.invTau
        val spacingMin = realDurationMin / intervals.toDouble()
        val spacingStepMs = spacingMin * 60_000.0
        val spacingHr = spacingMin / 60.0
        val constOff = if (profileAtStart.timeshiftHours == 0 && profileAtStart.baseSchedule.cachedZone === hintZone) {
            hintConstOff
        } else null
        for (j in 0 until intervals) {
            val calcDate = (segStartMs + (j + 0.5) * spacingStepMs).toLong()
            if (calcDate <= diaAgo || calcDate > evalTimeMs) continue
            val scheduledBasal = profileTimeline.basalForSwitchAtFast(profileAtStart, calcDate, constOff) * sensitivityRatio
            val netBasalRate = rateUhr - scheduledBasal
            val bolusSize = netBasalRate * spacingHr
            val minAgo = (evalTimeMs - calcDate) / 60_000.0
            if (bolusSize != 0.0 && minAgo >= 0.0 && minAgo < td) {
                val e = exp(-minAgo * invTau)
                target.basaliob += curve.iobAt(bolusSize, minAgo, e)
                target.activity += curve.activityAt(bolusSize, minAgo, e)
            }
            target.netbasalinsulin += bolusSize
            if (bolusSize > 0.0) target.hightempinsulin += bolusSize
            target.netInsulin += bolusSize
        }
    }

    fun calculateSmbIobArray(
        nowMs: Long,
        boluses: List<BolusSample>,
        tempBasals: List<RawTempBasalRecord>,
        profileTimeline: ProfileTimeline,
        sensitivityRatio: Double,
        exerciseMode: Boolean,
        halfBasalExerciseTarget: Int,
        isTempTarget: Boolean,
        effectiveTargetMgdl: Double,
        bolusSnoozeDivisor: Double = 2.0
    ): Array<IobTotal> {
        var effRatio = sensitivityRatio
        val normalTarget = Constants.NORMAL_TARGET_MGDL.toDouble()
        if (exerciseMode && isTempTarget && effectiveTargetMgdl >= normalTarget + 5.0) {
            val c = halfBasalExerciseTarget - normalTarget
            effRatio = c / (c + effectiveTargetMgdl - normalTarget)
        }
        val profNow = profileTimeline.resolveAt(nowMs)
            ?: return Array(48) { idx -> IobTotal(nowMs + idx * 300_000L) }
        val diaHours = profNow.diaHours
        val peakMin = profNow.peakMinutes
        val diaMs = (diaHours * 3_600_000.0).toLong()
        val curve = InsulinCurve.paramsFor(peakMin, diaHours)
        val td = curve.td
        val invTau = curve.invTau
        val stepDecay = curve.stepDecay5m
        val snoozeDecay = if (bolusSnoozeDivisor > 0.0) exp(-5.0 * bolusSnoozeDivisor * invTau) else 1.0

        val slots = 48
        val bolIob = DoubleArray(slots)
        val bolAct = DoubleArray(slots)
        val bolSnooze = DoubleArray(slots)
        val basIob = DoubleArray(slots)
        val basAct = DoubleArray(slots)
        val basNet = DoubleArray(slots)
        val basHigh = DoubleArray(slots)
        val basNetIns = DoubleArray(slots)

        // Track newest bolus up to nowMs (identical for all 48 slots)
        var newestBolusTime = 0L
        for (i in boluses.size - 1 downTo 0) {
            val b = boluses[i]
            if (b.timestampMs <= nowMs && b.units > 0.0) {
                newestBolusTime = b.timestampMs
                break
            }
        }
        val minWindowStart = nowMs - diaMs

        // 1. Batched Bolus IOB across all 48 future slots (1 exp() per active bolus instead of 48!)
        for (i in boluses.indices) {
            val b = boluses[i]
            val bTs = b.timestampMs
            if (bTs > nowMs || bTs < minWindowStart) continue
            val u = b.units
            if (u == 0.0) continue
            val baseMinAgo = (nowMs - bTs) / 60_000.0
            // idx = 0 requires bTs < nowMs; idx >= 1 allows bTs == nowMs
            val firstIdx = if (bTs < nowMs) 0 else 1
            var minAgo = baseMinAgo + firstIdx * 5.0
            if (minAgo >= td) continue
            var expTerm = exp(-minAgo * invTau)
            val doSnooze = !b.isSmb && bolusSnoozeDivisor > 0.0
            var snoozeMin = if (doSnooze) minAgo * bolusSnoozeDivisor else 0.0
            var snoozeExp = if (doSnooze && snoozeMin < td) exp(-snoozeMin * invTau) else 0.0
            for (idx in firstIdx until slots) {
                if (minAgo >= td) break
                val evalMs = nowMs + idx * 300_000L
                if (bTs >= evalMs - diaMs) {
                    bolIob[idx] += curve.iobAt(u, minAgo, expTerm)
                    bolAct[idx] += curve.activityAt(u, minAgo, expTerm)
                    if (doSnooze && snoozeMin < td) {
                        bolSnooze[idx] += curve.iobAt(u, snoozeMin, snoozeExp)
                    }
                }
                minAgo += 5.0
                expTerm *= stepDecay
                if (doSnooze) {
                    snoozeMin += 5.0 * bolusSnoozeDivisor
                    snoozeExp *= snoozeDecay
                }
            }
        }

        // 2. Batched Historical Temp Basal IOB: extract micro-pulses ONCE for all 48 slots!
        val histConstOff = ZoneIdCache.constantOffsetOrNull(profNow.let { profileTimeline.resolveSwitchAt(nowMs)!!.baseSchedule.cachedZone }, minWindowStart, nowMs)
        for (idxTb in tempBasals.indices) {
            val tb = tempBasals[idxTb]
            if (tb.startMs > nowMs || tb.storedDurationMs <= 0L) continue
            val nextStartBeforeNow = if (idxTb + 1 < tempBasals.size && tempBasals[idxTb + 1].startMs <= nowMs) {
                tempBasals[idxTb + 1].startMs
            } else {
                Long.MAX_VALUE
            }
            val causalEndAtNow = min(min(tb.startMs + tb.storedDurationMs, nextStartBeforeNow), nowMs)
            if (causalEndAtNow <= minWindowStart) continue
            val realDurationMin = ((causalEndAtNow - tb.startMs) / 60_000.0).roundToInt().toDouble()
            if (realDurationMin <= 0.0) continue
            val profileAtStart = profileTimeline.resolveSwitchAt(tb.startMs) ?: continue
            val intervals = ceil(realDurationMin / 5.0).toInt()
            if (intervals <= 0) continue
            val spacingMin = realDurationMin / intervals.toDouble()
            val spacingStepMs = spacingMin * 60_000.0
            val spacingHr = spacingMin / 60.0
            val tbOff = if (profileAtStart.timeshiftHours == 0 && profileAtStart.baseSchedule.cachedZone === profileTimeline.resolveSwitchAt(nowMs)!!.baseSchedule.cachedZone) histConstOff else null

            for (j in 0 until intervals) {
                val calcDate = (tb.startMs + (j + 0.5) * spacingStepMs).toLong()
                if (calcDate <= minWindowStart || calcDate > nowMs) continue
                val scheduledBasal = profileTimeline.basalForSwitchAtFast(profileAtStart, calcDate, tbOff) * effRatio
                val bolusSize = (tb.rateUhr - scheduledBasal) * spacingHr
                val baseMinAgo = (nowMs - calcDate) / 60_000.0
                var minAgo = baseMinAgo
                var expTerm = if (bolusSize != 0.0 && minAgo < td) exp(-minAgo * invTau) else 0.0
                for (slot in 0 until slots) {
                    val evalMs = nowMs + slot * 300_000L
                    if (calcDate <= evalMs - diaMs) break
                    if (bolusSize != 0.0 && minAgo < td) {
                        basIob[slot] += curve.iobAt(bolusSize, minAgo, expTerm)
                        basAct[slot] += curve.activityAt(bolusSize, minAgo, expTerm)
                    }
                    basNet[slot] += bolusSize
                    if (bolusSize > 0.0) basHigh[slot] += bolusSize
                    basNetIns[slot] += bolusSize
                    minAgo += 5.0
                    expTerm *= stepDecay
                }
            }
        }

        // 3. Assemble 48 IobTotal entries + exact future Zero-Temp overlay (zero intermediate IobTotal allocations!)
        val ztStart = nowMs + 60_000L
        val profileAtZtStart = profileTimeline.resolveSwitchAt(ztStart)
        val ztShiftMs = (profileAtZtStart?.timeshiftHours ?: 0) * 3_600_000L
        val ztConstOff = if (profileAtZtStart != null) {
            ZoneIdCache.constantOffsetOrNull(
                profileAtZtStart.baseSchedule.cachedZone,
                ztStart + ztShiftMs,
                ztStart + 245 * 60_000L + ztShiftMs
            )
        } else null
        var ztAllSameBasal = false
        var ztConstBasalVal = Double.NaN
        if (profileAtZtStart != null && ztConstOff != null) {
            val secStart = ZoneIdCache.localSecondsFromMidnightWithOffset(ztStart + ztShiftMs, ztConstOff)
            val secEnd = secStart + 240 * 60
            val blocks = profileAtZtStart.baseSchedule.basalBlocks
            var crosses = false
            for (b in blocks) {
                val t = b.timeAsSeconds
                if (secEnd < 86400) {
                    if (t in (secStart + 1)..secEnd) {
                        crosses = true; break
                    }
                } else {
                    if (t > secStart || t <= secEnd - 86400) {
                        crosses = true; break
                    }
                }
            }
            if (!crosses) {
                ztAllSameBasal = true
                ztConstBasalVal = profileTimeline.basalForSwitchAtFast(profileAtZtStart, ztStart, ztConstOff) * effRatio
            }
        }
        val out = Array(slots) { slot ->
            val evalMs = nowMs + slot * 300_000L
            // Exact equivalent of bTot.round()
            val bIobR = RoundUtil.roundTo(bolIob[slot], 0.001)
            val bActR = RoundUtil.roundTo(bolAct[slot], 0.0001)
            val bSnzR = RoundUtil.roundTo(bolSnooze[slot], 0.0001)
            // Exact equivalent of basTot.round()
            val basIobR = RoundUtil.roundTo(basIob[slot], 0.001)
            val basActR = RoundUtil.roundTo(basAct[slot], 0.0001)
            val basNetR = RoundUtil.roundTo(basNet[slot], 0.001)
            val basHighR = RoundUtil.roundTo(basHigh[slot], 0.001)
            val basNetInsR = RoundUtil.roundTo(basNetIns[slot], 0.001)

            // Include zero-temp after nowMs + 60s
            var ztIob = basIobR
            var ztAct = basActR
            var ztNet = basNetR
            var ztHigh = basHighR
            var ztNetIns = basNetInsR
            if (profileAtZtStart != null && ztStart < evalMs) {
                val ztEnd = min(evalMs, ztStart + 240 * 60_000L)
                val ztDurMin = ((ztEnd - ztStart) / 60_000.0).roundToInt().toDouble()
                if (ztDurMin > 0.0) {
                    val intervals = ceil(ztDurMin / 5.0).toInt()
                    val spacingMin = ztDurMin / intervals.toDouble()
                    val spacingStepMs = spacingMin * 60_000.0
                    val spacingHr = spacingMin / 60.0
                    val diaAgo = evalMs - diaMs
                    val ztExpGrow = exp(spacingMin * invTau)
                    var ztExpCur = Double.NaN
                    var prevJ = -2
                    val constBasalVal = ztConstBasalVal
                    for (j in 0 until intervals) {
                        val calcDate = (ztStart + (j + 0.5) * spacingStepMs).toLong()
                        if (calcDate <= diaAgo || calcDate > evalMs) continue
                        val scheduledBasal = if (ztAllSameBasal) {
                            constBasalVal
                        } else {
                            profileTimeline.basalForSwitchAtFast(profileAtZtStart, calcDate, ztConstOff) * effRatio
                        }
                        val bolusSize = -scheduledBasal * spacingHr
                        val minAgo = (evalMs - calcDate) / 60_000.0
                        if (bolusSize != 0.0 && minAgo >= 0.0 && minAgo < td) {
                            val expTerm = if (prevJ == j - 1 && !ztExpCur.isNaN()) {
                                ztExpCur * ztExpGrow
                            } else {
                                exp(-minAgo * invTau)
                            }
                            ztExpCur = expTerm
                            prevJ = j
                            ztIob += curve.iobAt(bolusSize, minAgo, expTerm)
                            ztAct += curve.activityAt(bolusSize, minAgo, expTerm)
                        }
                        ztNet += bolusSize
                        if (bolusSize > 0.0) ztHigh += bolusSize
                        ztNetIns += bolusSize
                    }
                }
            }
            val ztIobR = RoundUtil.roundTo(ztIob, 0.001)
            val ztActR = RoundUtil.roundTo(ztAct, 0.0001)
            val ztNetR = RoundUtil.roundTo(ztNet, 0.001)
            val ztHighR = RoundUtil.roundTo(ztHigh, 0.001)
            val ztNetInsR = RoundUtil.roundTo(ztNetIns, 0.001)

            val combinedZt = IobTotal(
                time = evalMs,
                iob = RoundUtil.roundTo(bIobR + ztIobR, 0.001),
                activity = RoundUtil.roundTo(bActR + ztActR, 0.0001),
                bolussnooze = bSnzR,
                basaliob = ztIobR,
                netbasalinsulin = ztNetR,
                hightempinsulin = ztHighR,
                netInsulin = ztNetInsR,
                lastBolusTime = newestBolusTime
            )
            IobTotal(
                time = evalMs,
                iob = RoundUtil.roundTo(bIobR + basIobR, 0.001),
                activity = RoundUtil.roundTo(bActR + basActR, 0.0001),
                bolussnooze = bSnzR,
                basaliob = basIobR,
                netbasalinsulin = basNetR,
                hightempinsulin = basHighR,
                netInsulin = basNetInsR,
                lastBolusTime = newestBolusTime,
                iobWithZeroTemp = combinedZt
            )
        }
        return out
    }
}

/** Exact AndroidAPS AutosensDataStore bucketing + DeltaCalculator + PrepareGraphDataRunner.runIobCobOref1. */
object Oref1CobReconstructor {
    data class BucketPoint(val timestampMs: Long, val rawReadingMs: Long, val mgdl: Double)

    /** Builds newest-first 5-minute bucketed glucose list matching AutosensDataStoreObject. */
    fun buildBucketsNewestFirst(sgvsNewestFirst: List<SgvSample>, maxHoursBack: Double = 10.0): List<BucketPoint> {
        if (sgvsNewestFirst.isEmpty()) return emptyList()
        val newestMs = sgvsNewestFirst.first().timestampMs
        val cutoffMs = newestMs - (maxHoursBack * 3_600_000.0).toLong()
        val window = sgvsNewestFirst.filter { it.timestampMs >= cutoffMs && it.mgdl > 0.0 }
        if (window.size < 2) {
            return window.map { BucketPoint(it.timestampMs, it.timestampMs, it.mgdl) }
        }
        val bData = ArrayList<BucketPoint>(window.size + 8)
        bData.add(BucketPoint(window[0].timestampMs, window[0].timestampMs, window[0].mgdl))
        var j = 0
        for (i in 1 until window.size) {
            val bgTime = window[i].timestampMs
            var lastBgTime = window[i - 1].timestampMs
            var elapsedMin = (bgTime - lastBgTime) / 60_000L // negative
            when {
                abs(elapsedMin) > 8L -> {
                    var lastVal = window[i - 1].mgdl
                    var remMin = abs(elapsedMin)
                    while (remMin > 5L) {
                        val nextTime = lastBgTime - 300_000L
                        val gapDelta = window[i].mgdl - lastVal
                        val nextBg = (lastVal + 5.0 / remMin.toDouble() * gapDelta).roundToLong().toDouble()
                        bData.add(BucketPoint(nextTime, nextTime, nextBg))
                        j++
                        remMin -= 5L
                        lastVal = nextBg
                        lastBgTime = nextTime
                    }
                    bData.add(BucketPoint(bgTime, bgTime, window[i].mgdl))
                    j++
                }
                abs(elapsedMin) > 2L -> {
                    bData.add(BucketPoint(bgTime, bgTime, window[i].mgdl))
                    j++
                }
                else -> {
                    val prev = bData[j]
                    bData[j] = prev.copy(mgdl = (prev.mgdl + window[i].mgdl) / 2.0)
                }
            }
        }
        return bData
    }

    fun computeGlucoseStatus(bucketsNewestFirst: List<BucketPoint>): GlucoseStatusSMB? {
        if (bucketsNewestFirst.isEmpty()) return null
        val now = bucketsNewestFirst[0]
        if (bucketsNewestFirst.size == 1) {
            return GlucoseStatusSMB(
                glucose = RoundUtil.roundTo(now.mgdl, 0.1),
                noise = 0.0,
                delta = 0.0,
                shortAvgDelta = 0.0,
                longAvgDelta = 0.0,
                date = now.timestampMs
            )
        }
        val lastDeltas = ArrayList<Double>(2)
        val shortDeltas = ArrayList<Double>(4)
        val longDeltas = ArrayList<Double>(6)

        for (i in 1 until bucketsNewestFirst.size) {
            val then = bucketsNewestFirst[i]
            if (then.mgdl <= 39.0) continue
            val minutesAgo = (now.timestampMs - then.timestampMs) / 60_000.0
            if (minutesAgo <= 0.0) continue
            val avgDel = (now.mgdl - then.mgdl) / minutesAgo * 5.0
            if (minutesAgo in 2.5..7.5) lastDeltas.add(avgDel)
            if (minutesAgo in 2.5..17.5) shortDeltas.add(avgDel)
            if (minutesAgo in 17.5..42.5) {
                longDeltas.add(avgDel)
            } else if (minutesAgo > 42.5) {
                break
            }
        }
        val shortAvg = if (shortDeltas.isEmpty()) 0.0 else shortDeltas.sum() / shortDeltas.size
        val delta = if (lastDeltas.isEmpty()) shortAvg else lastDeltas.sum() / lastDeltas.size
        val longAvg = if (longDeltas.isEmpty()) 0.0 else longDeltas.sum() / longDeltas.size
        return GlucoseStatusSMB(
            glucose = RoundUtil.roundTo(now.mgdl, 0.1),
            noise = 0.0,
            delta = RoundUtil.roundTo(delta, 0.01),
            shortAvgDelta = RoundUtil.roundTo(shortAvg, 0.01),
            longAvgDelta = RoundUtil.roundTo(longAvg, 0.01),
            date = now.timestampMs
        )
    }

    private data class ActiveCarbItem(val timeMs: Long, var remaining: Double)
    private data class BucketAutosensRow(
        val timeMs: Long,
        val avgDeviation: Double,
        var cob: Double,
        var slopeFromMax: Double,
        var slopeFromMin: Double,
        var usedMinCi: Double
    )

    fun computeMealData(
        nowMs: Long,
        sgvsNewestFirst: List<SgvSample>,
        boluses: List<BolusSample>,
        tempBasals: List<RawTempBasalRecord>,
        carbs: List<CarbSample>,
        profileTimeline: ProfileTimeline,
        isfForCarbs: IsfForCarbsLookup,
        min5mCarbImpact: Double = 8.0,
        absorptionCutoffHours: Double = 6.0,
        pastIobCache: MutableMap<Long, IobTotal>? = null,
        autosensCalcTimeMs: Long = nowMs,
        pastIsfCache: MutableMap<Long, Double>? = null,
        precomputedBucketsNewestFirst: List<BucketPoint>? = null,
        pastProfileCache: MutableMap<Long, EffectiveProfileAtTime>? = null
    ): MealData {
        val mealResult = MealData()
        val cutoffAgoMs = nowMs - (absorptionCutoffHours * 3_600_000.0).toLong()
        for (c in carbs) {
            if (c.timestampMs in (cutoffAgoMs + 1)..nowMs && c.grams != 0.0) {
                mealResult.carbs += c.grams
                if (c.timestampMs > mealResult.lastCarbTime) mealResult.lastCarbTime = c.timestampMs
            }
        }
        for (i in boluses.size - 1 downTo 0) {
            val b = boluses[i]
            if (b.timestampMs <= nowMs && b.units > 0.0) {
                mealResult.lastBolusTime = b.timestampMs
                break
            }
        }

        val maxHoursBack = absorptionCutoffHours + 2.5
        val buckets = if (precomputedBucketsNewestFirst != null && precomputedBucketsNewestFirst.isNotEmpty()) {
            val newestMs = precomputedBucketsNewestFirst[0].timestampMs
            val cutoffBucketMs = newestMs - (maxHoursBack * 3_600_000.0).toLong()
            var endIdx = precomputedBucketsNewestFirst.size
            while (endIdx > 0 && precomputedBucketsNewestFirst[endIdx - 1].timestampMs < cutoffBucketMs) {
                endIdx--
            }
            if (endIdx == precomputedBucketsNewestFirst.size) precomputedBucketsNewestFirst else precomputedBucketsNewestFirst.subList(0, endIdx)
        } else {
            buildBucketsNewestFirst(sgvsNewestFirst, maxHoursBack = maxHoursBack)
        }
        if (buckets.size < 4) {
            mealResult.mealCOB = mealResult.carbs
            return mealResult
        }

        val windowStartCarbMs = IobHistoryMath.roundUpToMinute(buckets.last().timestampMs) - 300_000L + 1L
        val windowEndCarbMs = IobHistoryMath.roundUpToMinute(buckets.first().timestampMs)
        val windowCarbs = carbs.filter { it.timestampMs in windowStartCarbMs..min(windowEndCarbMs, nowMs) && it.grams > 0.0 }

        val activeCarbs = ArrayList<ActiveCarbItem>()
        val rows = ArrayList<BucketAutosensRow>(buckets.size)
        var prevCob = 0.0
        var prevMealCarbs = 0.0
        var prevAbsorbing = false
        var prevMealStartCounter = 999
        var prevType = ""
        var prevUam = false
        val cutoffMs = (absorptionCutoffHours * 3_600_000.0).toLong()
        val nowRoundedUp = IobHistoryMath.roundUpToMinute(nowMs)
        var hourAgoPtr = -1

        for (i in buckets.size - 4 downTo 0) {
            val b0 = buckets[i]
            val b1 = buckets[i + 1]
            val b3 = buckets[i + 3]
            val bgTime = IobHistoryMath.roundUpToMinute(b0.timestampMs)
            if (bgTime > nowRoundedUp) continue
            if (b0.mgdl < 39.0 || b3.mgdl < 39.0) continue
            val prof = (if (pastProfileCache != null && bgTime < nowMs) pastProfileCache[bgTime] else null)
                ?: profileTimeline.resolveAt(bgTime)?.also {
                    if (pastProfileCache != null && bgTime < nowMs) pastProfileCache[bgTime] = it
                }
                ?: continue

            val delta = b0.mgdl - b1.mgdl
            val avgDelta = (b0.mgdl - b3.mgdl) / 3.0
            val rawMs = b0.rawReadingMs
            val sens = if (pastIsfCache != null && rawMs <= nowMs) {
                val cached = pastIsfCache[rawMs]
                if (cached != null) {
                    if (cached.isNaN()) prof.isfMgdl else cached
                } else {
                    val avg = isfForCarbs.averageMgdl(rawMs)
                    pastIsfCache[rawMs] = avg ?: Double.NaN
                    avg ?: prof.isfMgdl
                }
            } else {
                isfForCarbs.isfMgdl(prof, bgTime, resultsUntilMs = rawMs)
            }
            val cachedIob = if (bgTime <= nowMs) pastIobCache?.get(bgTime) else null
            val iob = cachedIob ?: IobHistoryMath.calculateIobAt(
                evalTimeMs = bgTime,
                nowMs = min(nowMs, bgTime),
                boluses = boluses,
                tempBasals = tempBasals,
                profileTimeline = profileTimeline,
                sensitivityRatioForBasal = 1.0,
                includeZeroTempAfterNow = false
            ).also {
                if (bgTime <= nowMs) pastIobCache?.put(bgTime, it)
            }
            val bgi = -iob.activity * sens * 5.0
            val deviation = delta - bgi
            val avgDeviation = ((avgDelta - bgi) * 1000.0).roundToLong() / 1000.0

            var slopeFromMax = 0.0
            var slopeFromMin = 999.0
            if (rows.size >= 12) {
                val hourAgoTarget = bgTime + 10_000L - 3_600_000L
                while (hourAgoPtr + 1 < rows.size && rows[hourAgoPtr + 1].timeMs <= hourAgoTarget) {
                    hourAgoPtr++
                }
                val startIdx = hourAgoPtr
                if (startIdx >= 0 && startIdx + 11 < rows.size) {
                    var maxDev = 0.0
                    var minDev = 999.0
                    for (past in 1 until 12) {
                        val ad = rows[startIdx + past]
                        val dtMs = (ad.timeMs - bgTime).toDouble()
                        if (dtMs != 0.0) {
                            val devSlope = (ad.avgDeviation - avgDeviation) / dtMs * 300_000.0
                            if (ad.avgDeviation > maxDev) {
                                slopeFromMax = min(0.0, devSlope)
                                maxDev = ad.avgDeviation
                            }
                            if (ad.avgDeviation < minDev) {
                                slopeFromMin = max(0.0, devSlope)
                                minDev = ad.avgDeviation
                            }
                        }
                    }
                }
            }

            var carbsFromBolus = 0.0
            val bucketFrom = bgTime - 300_000L + 1L
            for (c in windowCarbs) {
                if (c.timestampMs in bucketFrom..bgTime) {
                    carbsFromBolus += c.grams
                    activeCarbs.add(ActiveCarbItem(timeMs = c.timestampMs, remaining = c.grams))
                }
            }

            var cob = 0.0
            var mealCarbs = 0.0
            var absorbing = prevAbsorbing
            var mealStartCounter = prevMealStartCounter
            var type = prevType
            var uam = prevUam
            var usedMinCi = 0.0

            if (prevCob > 0.0) {
                val ci = max(deviation, min5mCarbImpact)
                val absorbed = ci * prof.icGramsPerU / sens
                cob = max(prevCob - absorbed, 0.0)
                mealCarbs = prevMealCarbs
                var remToDeduct = absorbed
                for (ac in activeCarbs) {
                    if (remToDeduct <= 0.0) break
                    if (ac.remaining > 0.0) {
                        val sub = min(remToDeduct, ac.remaining)
                        ac.remaining -= sub
                        remToDeduct -= sub
                    }
                }
                usedMinCi = min5mCarbImpact
            }

            // Remove carbs older than absorptionCutoffHours
            val iter = activeCarbs.iterator()
            while (iter.hasNext()) {
                val ac = iter.next()
                if (ac.timeMs + cutoffMs < bgTime) {
                    iter.remove()
                    if (ac.remaining > 0.0) cob = max(0.0, cob - ac.remaining)
                }
            }

            cob = max(cob + carbsFromBolus, 0.0)
            mealCarbs += carbsFromBolus

            if (cob > 0.0 || absorbing || mealCarbs > 0.0) {
                absorbing = deviation > 0.0
                if (mealStartCounter > 60 && cob < 0.5) absorbing = false
                if (!absorbing && cob < 0.5) mealCarbs = 0.0
                if (type != "csf") mealStartCounter = 0
                mealStartCounter++
                type = "csf"
            } else {
                if (iob.iob > 2.0 * prof.currentBasalUhr || uam || mealStartCounter < 9) {
                    mealStartCounter++
                    uam = deviation > 0.0
                    type = "uam"
                } else {
                    type = "non-meal"
                }
            }

            prevCob = cob
            prevMealCarbs = mealCarbs
            prevAbsorbing = absorbing
            prevMealStartCounter = mealStartCounter
            prevType = type
            prevUam = uam

            // Per PrepareGraphDataRunner.kt:485: only buckets strictly before autosensCalcTimeMs enter autosensDataTable!
            if (bgTime < autosensCalcTimeMs) {
                rows.add(
                    BucketAutosensRow(
                        timeMs = bgTime,
                        avgDeviation = avgDeviation,
                        cob = cob,
                        slopeFromMax = slopeFromMax,
                        slopeFromMin = slopeFromMin,
                        usedMinCi = usedMinCi
                    )
                )
            }
        }

        val lastRow = rows.lastOrNull()
        if (lastRow != null) {
            // Per IobCobCalculatorPlugin.kt:426: getMealData reads autosensData.cob directly
            mealResult.mealCOB = lastRow.cob
            mealResult.slopeFromMaxDeviation = lastRow.slopeFromMax
            mealResult.slopeFromMinDeviation = lastRow.slopeFromMin
            mealResult.usedMinCarbsImpact = lastRow.usedMinCi
        }
        return mealResult
    }
}

data class DecisionComparison(
    val rateMatched: Boolean,
    val smbMatched: Boolean,
    val fullMatched: Boolean,
    val rateDiffUhr: Double?,
    val smbDiffUnits: Double,
    val mismatchCategory: String?
)

object CarbExpander {
    /** Exact AndroidAPS AppRepository.expandCarbs (L731-743): expands eCarbs into 15-minute integer chunks. */
    fun expand(timestampMs: Long, grams: Double, durationMs: Long): List<CarbSample> {
        if (grams <= 0.0) return emptyList()
        if (durationMs <= 0L) return listOf(CarbSample(timestampMs, grams))
        var remaining = grams
        val ticks = (durationMs / 1000L / 60L / 15L).coerceAtLeast(1L)
        val out = ArrayList<CarbSample>(ticks.toInt())
        for (i in 0 until ticks) {
            val carbTime = timestampMs + i * 15L * 60_000L
            val smallAmount = (remaining / (ticks - i).toDouble()).roundToInt()
            remaining -= smallAmount.toDouble()
            if (smallAmount != 0) {
                out.add(CarbSample(carbTime, smallAmount.toDouble()))
            }
        }
        return out
    }
}

object SafetyBasalConstraint {
    /** Exact OpenAPSSMBPlugin.applyBasalConstraints + SafetyPlugin.applyBasalConstraints (L119 floorTo step). */
    fun maxBasalAllowed(
        maxBasalPref: Double,
        pumpCurrentBasalUhr: Double,
        pumpMaxDailyBasalUhr: Double,
        currentBasalMultiplier: Double = 4.0,
        maxDailyMultiplier: Double = 3.0,
        pumpTempAbsoluteStep: Double = 0.05
    ): Double {
        val prefCap = max(maxBasalPref, pumpMaxDailyBasalUhr)
        val fromCurrent = floor(currentBasalMultiplier * pumpCurrentBasalUhr * 100.0) / 100.0
        val fromDaily = floor(pumpMaxDailyBasalUhr * maxDailyMultiplier * 100.0) / 100.0
        val rawMin = min(prefCap, min(fromCurrent, fromDaily)).coerceAtLeast(0.0)
        return RoundUtil.floorTo(rawMin, pumpTempAbsoluteStep)
    }
}

object GateM1Scorer {
    fun scoreDecision(
        suggestedRate: Double?,
        suggestedDuration: Int?,
        suggestedUnits: Double?,
        currentTempRate: Double,
        currentTempDuration: Int,
        twinRate: Double?,
        twinDuration: Int?,
        twinUnits: Double?
    ): DecisionComparison {
        val sugSmb = suggestedUnits ?: 0.0
        val simSmb = twinUnits ?: 0.0
        val smbDiff = simSmb - sugSmb
        val smbOk = abs(smbDiff) <= 0.05 + 1e-6

        // Effective rate: when controller keeps current temp (rate == null), effective rate is currentTempRate (if running)
        val bothNoChange = suggestedRate == null && twinRate == null
        val bothExplicit = suggestedRate != null && twinRate != null
        val rateDiff: Double?
        val rateOk: Boolean
        when {
            bothNoChange -> {
                rateDiff = 0.0
                rateOk = true
            }
            bothExplicit -> {
                rateDiff = twinRate - suggestedRate
                val durBothZero = (suggestedDuration == 0 && twinDuration == 0)
                rateOk = durBothZero || abs(rateDiff) <= 0.05 + 1e-6
            }
            suggestedRate == null && twinRate != null -> {
                // Twin requested an explicit temp that may equal the already-running temp within 0.05 U/h
                rateDiff = if (currentTempDuration > 0) twinRate - currentTempRate else twinRate
                rateOk = currentTempDuration > 0 && abs(twinRate - currentTempRate) <= 0.05 + 1e-6
            }
            else -> {
                val reqSugRate = suggestedRate ?: 0.0
                rateDiff = if (currentTempDuration > 0) currentTempRate - reqSugRate else -reqSugRate
                rateOk = currentTempDuration > 0 && abs(reqSugRate - currentTempRate) <= 0.05 + 1e-6
            }
        }

        val fullOk = rateOk && smbOk
        val category = when {
            fullOk -> null
            !rateOk && !smbOk -> "BOTH_RATE_AND_SMB_DIFF"
            !smbOk -> "SMB_DIFF"
            suggestedRate == null && twinRate != null -> "TWIN_SET_TEMP_VS_NO_CHANGE"
            suggestedRate != null && twinRate == null -> "SUGGESTED_SET_TEMP_VS_TWIN_NO_CHANGE"
            else -> "RATE_VALUE_DIFF"
        }
        return DecisionComparison(
            rateMatched = rateOk,
            smbMatched = smbOk,
            fullMatched = fullOk,
            rateDiffUhr = rateDiff,
            smbDiffUnits = smbDiff,
            mismatchCategory = category
        )
    }
}
