package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.RoundUtil
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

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
)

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
    private val sorted = switches.sortedBy { it.timestampMs }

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
        val zone = runCatching { ZoneId.of(sched.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
        val shiftedMs = timestampMs + sw.timeshiftHours * 3_600_000L
        val zdt = Instant.ofEpochMilli(shiftedMs).atZone(zone)
        val sec = zdt.hour * 3600 + zdt.minute * 60 + zdt.second
        val scaled = lookupBlock(sched.basalBlocks, sec) * sw.percentage.coerceAtLeast(1) / 100.0
        // Per CommandQueueImplementation.kt:255: EPS stores Omnipod Dash pump-rounded basalBlocks (0.05 U/h step)
        return RoundUtil.roundTo(scaled, 0.05)
    }

    fun resolveAt(timestampMs: Long): EffectiveProfileAtTime? {
        val sw = activeSwitchAt(timestampMs) ?: return null
        val sched = sw.baseSchedule
        val zone = runCatching { ZoneId.of(sched.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
        val shiftedMs = timestampMs + sw.timeshiftHours * 3_600_000L
        val zdt = Instant.ofEpochMilli(shiftedMs).atZone(zone)
        val sec = zdt.hour * 3600 + zdt.minute * 60 + zdt.second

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
        val maxDailyBasal = (sched.basalBlocks.maxOfOrNull { it.value } ?: baseBasal) * sw.percentage / 100.0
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
class IsfForCarbsLookup(samples: List<LoopSensSample>) {
    private val sorted = samples.sortedBy { it.timestampMs }
    private val times = LongArray(sorted.size) { sorted[it].timestampMs }
    private val values = DoubleArray(sorted.size) { i ->
        sorted[i].variableSensMgdl?.takeIf { it.isFinite() && it > 0.0 } ?: Double.NaN
    }

    companion object {
        private const val WINDOW_MS = 24 * 3_600_000L
        private const val SLOT_MS = 5 * 60_000L
    }

    fun averageMgdl(timestampMs: Long): Double? {
        val newest = lastIndexAtOrBefore(timestampMs)
        val windowStart = timestampMs - WINDOW_MS
        if (newest < 0 || times[newest] <= windowStart || values[newest].isNaN()) return null
        var sum = 0.0
        var count = 0
        var newerSlot = Long.MIN_VALUE
        var i = newest
        while (i >= 0 && times[i] > windowStart) {
            val slot = Math.floorDiv(times[i], SLOT_MS)
            if (slot != newerSlot) {
                if (!values[i].isNaN()) {
                    sum += values[i]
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
        var high = times.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (times[mid] <= timestampMs) {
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

        // 1. Bolus IOB
        val bolusTotal = IobTotal(evalTimeMs)
        for (b in boluses) {
            if (b.timestampMs > nowMs || b.timestampMs >= evalTimeMs) continue
            if (b.timestampMs < windowStart) continue
            val minAgo = (evalTimeMs - b.timestampMs) / 60_000.0
            val c = InsulinCurve.calc(b.units, minAgo, peakMinutes = peakMin, diaHours = diaHours)
            bolusTotal.iob += c.iob
            bolusTotal.activity += c.activity
            if (b.units > 0.0 && b.timestampMs > bolusTotal.lastBolusTime) {
                bolusTotal.lastBolusTime = b.timestampMs
            }
            if (!b.isSmb && bolusSnoozeDivisor > 0.0) {
                val snoozeMin = minAgo * bolusSnoozeDivisor
                val sc = InsulinCurve.calc(b.units, snoozeMin, peakMinutes = peakMin, diaHours = diaHours)
                bolusTotal.bolussnooze += sc.iob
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
                sensitivityRatio = sensitivityRatioForBasal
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
                        sensitivityRatio = sensitivityRatioForBasal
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
        sensitivityRatio: Double
    ) {
        // Per IobCobCalculatorPlugin.kt:697: profile = profileFunction.getProfile(t.timestamp)
        val profileAtStart = profileTimeline.resolveSwitchAt(segStartMs) ?: return
        val diaAgo = evalTimeMs - diaMs
        val intervals = ceil(realDurationMin / 5.0).toInt()
        if (intervals <= 0) return
        val spacingMin = realDurationMin / intervals.toDouble()
        for (j in 0 until intervals) {
            val calcDate = (segStartMs + (j + 0.5) * spacingMin * 60_000.0).toLong()
            if (calcDate <= diaAgo || calcDate > evalTimeMs) continue
            val scheduledBasal = profileTimeline.basalForSwitchAt(profileAtStart, calcDate) * sensitivityRatio
            val netBasalRate = rateUhr - scheduledBasal
            val bolusSize = netBasalRate * spacingMin / 60.0
            val minAgo = (evalTimeMs - calcDate) / 60_000.0
            val c = InsulinCurve.calc(bolusSize, minAgo, peakMinutes = peakMin, diaHours = diaHours)
            target.basaliob += c.iob
            target.activity += c.activity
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
        return Array(48) { idx ->
            val t = nowMs + idx * 300_000L
            calculateIobAt(
                evalTimeMs = t,
                nowMs = nowMs,
                boluses = boluses,
                tempBasals = tempBasals,
                profileTimeline = profileTimeline,
                sensitivityRatioForBasal = effRatio,
                bolusSnoozeDivisor = bolusSnoozeDivisor,
                includeZeroTempAfterNow = true
            )
        }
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
        autosensCalcTimeMs: Long = nowMs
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

        val buckets = buildBucketsNewestFirst(sgvsNewestFirst, maxHoursBack = absorptionCutoffHours + 2.5)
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

        for (i in buckets.size - 4 downTo 0) {
            val b0 = buckets[i]
            val b1 = buckets[i + 1]
            val b3 = buckets[i + 3]
            val bgTime = IobHistoryMath.roundUpToMinute(b0.timestampMs)
            if (bgTime > IobHistoryMath.roundUpToMinute(nowMs)) continue
            if (b0.mgdl < 39.0 || b3.mgdl < 39.0) continue
            val prof = profileTimeline.resolveAt(bgTime) ?: continue

            val delta = b0.mgdl - b1.mgdl
            val avgDelta = (b0.mgdl - b3.mgdl) / 3.0
            val sens = isfForCarbs.isfMgdl(prof, bgTime, resultsUntilMs = b0.rawReadingMs)
            val cachedIob = if (bgTime < nowMs) pastIobCache?.get(bgTime) else null
            val iob = cachedIob ?: IobHistoryMath.calculateIobAt(
                evalTimeMs = bgTime,
                nowMs = min(nowMs, bgTime),
                boluses = boluses,
                tempBasals = tempBasals,
                profileTimeline = profileTimeline,
                sensitivityRatioForBasal = 1.0,
                includeZeroTempAfterNow = false
            ).also {
                if (bgTime < nowMs) pastIobCache?.put(bgTime, it)
            }
            val bgi = -iob.activity * sens * 5.0
            val deviation = delta - bgi
            val avgDeviation = ((avgDelta - bgi) * 1000.0).roundToLong() / 1000.0

            var slopeFromMax = 0.0
            var slopeFromMin = 999.0
            if (rows.size >= 12) {
                val hourAgoTarget = bgTime + 10_000L - 3_600_000L
                val startIdx = rows.indexOfLast { it.timeMs <= hourAgoTarget }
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
