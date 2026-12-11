package sim

import app.aaps.core.data.configuration.Constants
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
data class BolusWizardRecord(
    val timestampMs: Long,
    val carbsGrams: Double,
    val historicalCobGrams: Double = 0.0,
    val historicalBolusIob: Double = 0.0,
    val historicalBasalIob: Double = 0.0,
    val historicalGlucoseMgdl: Double = 0.0,
    val historicalIcGramsPerU: Double = 8.0,
    val historicalIsfMgdlPerU: Double = 45.0,
    val targetBgLowMgdl: Double = 99.0,
    val targetBgHighMgdl: Double = 99.0,
    val percentageCorrection: Int = 100,
    val otherCorrectionUnits: Double = 0.0,
    val superbolusInsulinUnits: Double = 0.0,
    val totalCalculatedUnits: Double = 0.0,
    val wasGlucoseUsed: Boolean = true,
    val wasTrendUsed: Boolean = true,
    val wasCobUsed: Boolean = true,
    val wasBolusIobUsed: Boolean = true,
    val wasBasalIobUsed: Boolean = true,
    val wasSuperbolusUsed: Boolean = false,
    val wasTempTargetUsed: Boolean = false,
    val unscaledIobMode: Boolean = true,
    val pairedMealIndex: Int? = null,
    val pairedBolusTimestampMs: Long? = null
)

@Serializable
data class MealReplayEvent(
    val timestampMs: Long,
    val carbsGrams: Double,
    val durationMs: Long = 0L,
    val pairedBolusUnits: Double = 0.0,
    val pairedBolusTimestampMs: Long = timestampMs
)

@Serializable
data class ManualOverrideTempTarget(
    val timestampMs: Long,
    val durationMs: Long,
    val lowMgdl: Double,
    val highMgdl: Double,
    val isAutomation: Boolean
)

@Serializable
data class ManualOverrideProfileSwitch(
    val timestampMs: Long,
    val percentage: Int,
    val causalDurationMs: Long,
    val timeshiftHours: Int,
    val isAutomation: Boolean
)

@Serializable
data class NightSummaryMetrics(
    val totalInsulinUnits: Double,
    val smbCount: Int,
    val automationTriggerCount: Int,
    val overnightMeanMgdl: Double,
    val overnightNadirMgdl: Double,
    val overnightNadirHour: Double,
    val hasL1Hypo: Boolean,
    val hasL2Hypo: Boolean,
    val titrPct: Double,
    val band5to6Pct: Double,
    val wakeupBgMgdl: Double,
    val overnightCvPct: Double,
    /** Half-hourly sleep CGM readings from 00:00 to 07:30 (16 points, NaN if missing). */
    val halfHourlyAgpMgdl: List<Double>,
    /** Any CGM reading < 4.2 mmol/L (xDrip low alarm threshold) during 00:00-07:30. */
    val hasXdripAlarm42: Boolean = false,
    /** Pure-sleep 00:00-05:30 metrics (excludes 06:00 wake-up dawn bias). */
    val pureSleepHasL1Hypo: Boolean = false,
    val pureSleepHasL2Hypo: Boolean = false,
    val pureSleepTitrPct: Double = Double.NaN,
    val pureSleepMeanMgdl: Double = Double.NaN,
    /** Ground-truth wearable/Health Connect sleep window metrics (NaN when no wearable sleep covers the night). */
    val actualSleepHasL1Hypo: Boolean = false,
    val actualSleepHasAlarm42: Boolean = false,
    val actualSleepTitrPct: Double = Double.NaN,
    val actualSleepMeanMgdl: Double = Double.NaN
)

data class NightRecord(
    val nightIndex: Int,
    val eveningDate: String,
    val startMs: Long, // 18:00 local
    val sleepStartMs: Long, // 00:00 local (step 72)
    val endMs: Long, // 07:30 local (step 162)
    val cgmGridMgdl: DoubleArray, // length 163 (steps 0..162, NaN if large gap)
    val cgmValid: BooleanArray, // length 163
    val inPostPodWindow: BooleanArray, // length 163 ([0, 3h] after Site Change)
    val mealEvents: List<MealReplayEvent>,
    /** All non-SMB boluses within +/-45 min of any declared carb (includes pre-boluses & split meal boluses). */
    val mealBoluses: List<BolusSample>,
    val manualCorrectionBoluses: List<BolusSample>,
    val tempTargetOverrides: List<ManualOverrideTempTarget>,
    val profileSwitchOverrides: List<ManualOverrideProfileSwitch>,
    val siteChangesInEveningMs: List<Long>,
    val lastPodChangeBeforeStartMs: Long?,
    val lastSettingsExportBeforeStartMs: Long?,
    val observedMetrics: NightSummaryMetrics,
    val bolusWizardEvents: List<BolusWizardRecord> = emptyList(),
    /** Optional wearable/Health Connect biometrics aligned to steps 0..162 (null when unavailable for this night). */
    val sleepMask: BooleanArray? = null,
    val stepsPer5m: DoubleArray? = null,
    val hrPer5m: DoubleArray? = null,
    val observedSleepSession: SleepSessionRecord? = null
)

data class CvFold(
    val foldIndex: Int,
    val trainIndices: List<Int>,
    val testIndices: List<Int>
)

data class ControllerSettings(
    val insulinPeakMinutes: Int = 75,
    val insulinDiaHours: Double = 9.0,
    val useDynamicSensitivity: Boolean = true,
    val dynIsfAdjustPercent: Double = 75.0,
    val dynIsfAdjustSensitivity: Boolean = true,
    val useSmb: Boolean = true,
    val useUam: Boolean = true,
    val enableSmbAlways: Boolean = false,
    val enableSmbWithCob: Boolean = true,
    val enableSmbAfterCarbs: Boolean = true,
    val enableSmbWithTempTarget: Boolean = false,
    val enableSmbWithHighTempTarget: Boolean = false,
    val sensitivityRaisesTarget: Boolean = false,
    val maxBasal: Double = 6.0,
    val maxIobSmb: Double = 15.0,
    val maxDailySafetyMultiplier: Double = 3.0,
    val currentBasalSafetyMultiplier: Double = 4.0,
    val min5mCarbImpactSmb: Double = 8.0,
    val absorptionCutoff: Double = 6.0,
    val smbIntervalMinutes: Int = 3,
    val smbMaxMinutes: Int = 30,
    val uamSmbMaxMinutes: Int = 30,
    val carbsReqThreshold: Int = 2,
    val bolusSnoozeDiaDivisor: Double = 2.0,
    val automationEventsJson: String = "[]"
)

data class LoadedReplayDataset(
    val settings: ControllerSettings,
    val timezoneId: String,
    val allSgvs: List<SgvSample>,
    val allBoluses: List<BolusSample>,
    val allCarbs: List<CarbSample>,
    val allTempBasals: List<RawTempBasalRecord>,
    val allTempTargets: List<TempTargetEvent>,
    val allProfileSwitches: List<ProfileSwitchEvent>,
    val allSiteChangesMs: List<Long>,
    val allSettingsExportsMs: List<Long>,
    val profileTimeline: ProfileTimeline,
    val tddEngine: TddCalculatorEngine,
    val nights: List<NightRecord>,
    val allBolusWizards: List<BolusWizardRecord> = emptyList(),
    val biometrics: BiometricsTimeline = BiometricsTimeline()
)

object NightMetricsCalculator {
    const val L1_MGDL = 3.9 * Constants.MMOLL_TO_MGDL // 70.271 mg/dL
    const val L2_MGDL = 3.0 * Constants.MMOLL_TO_MGDL // 54.055 mg/dL
    const val XDRIP_ALARM_42_MGDL = 4.2 * Constants.MMOLL_TO_MGDL // 75.676 mg/dL
    const val TITR_HIGH_MGDL = 7.8 * Constants.MMOLL_TO_MGDL // 140.542 mg/dL
    const val BAND_5_MGDL = 5.0 * Constants.MMOLL_TO_MGDL // 90.091 mg/dL
    const val BAND_6_MGDL = 6.0 * Constants.MMOLL_TO_MGDL // 108.109 mg/dL

    const val SLEEP_START_STEP = 72 // 00:00 (6h after 18:00)
    const val PURE_SLEEP_END_STEP = 138 // 05:30 (11.5h after 18:00 — avoids 06:00 wake-up bias)
    const val WAKEUP_0700_STEP = 156 // 07:00 (13h after 18:00)
    const val END_STEP = 162 // 07:30 (13.5h after 18:00)

    fun hasSustainedHypo(values: DoubleArray, thresholdMgdl: Double, minConsecutiveSteps: Int = 3): Boolean {
        var streak = 0
        for (v in values) {
            if (!v.isNaN() && v < thresholdMgdl) {
                streak++
                if (streak >= minConsecutiveSteps) return true
            } else {
                streak = 0
            }
        }
        return false
    }

    fun summarizeGrid(
        cgmGridMgdl: DoubleArray,
        totalInsulinUnits: Double,
        smbCount: Int,
        automationTriggerCount: Int,
        sleepMask: BooleanArray? = null
    ): NightSummaryMetrics {
        val sleepSlice = cgmGridMgdl.copyOfRange(SLEEP_START_STEP, min(cgmGridMgdl.size, END_STEP + 1))
        val validSleep = sleepSlice.filter { !it.isNaN() }
        val mean = if (validSleep.isNotEmpty()) validSleep.average() else Double.NaN
        var nadirVal = Double.POSITIVE_INFINITY
        var nadirStep = 0
        for (i in sleepSlice.indices) {
            val v = sleepSlice[i]
            if (!v.isNaN() && v < nadirVal) {
                nadirVal = v
                nadirStep = i
            }
        }
        if (nadirVal.isInfinite()) nadirVal = Double.NaN
        val nadirHour = nadirStep * 5.0 / 60.0 // hours since 00:00 (0.0 .. 7.5)
        val hasL1 = hasSustainedHypo(sleepSlice, L1_MGDL, 3)
        val hasL2 = hasSustainedHypo(sleepSlice, L2_MGDL, 3)
        val hasAlarm42 = validSleep.any { it < XDRIP_ALARM_42_MGDL }

        val pureSlice = cgmGridMgdl.copyOfRange(SLEEP_START_STEP, min(cgmGridMgdl.size, PURE_SLEEP_END_STEP + 1))
        val validPure = pureSlice.filter { !it.isNaN() }
        val pureMean = if (validPure.isNotEmpty()) validPure.average() else Double.NaN
        val pureL1 = hasSustainedHypo(pureSlice, L1_MGDL, 3)
        val pureL2 = hasSustainedHypo(pureSlice, L2_MGDL, 3)
        val pureTitr = if (validPure.isNotEmpty()) {
            100.0 * validPure.count { it in L1_MGDL..TITR_HIGH_MGDL } / validPure.size
        } else Double.NaN
        val titrPct = if (validSleep.isNotEmpty()) {
            100.0 * validSleep.count { it in L1_MGDL..TITR_HIGH_MGDL } / validSleep.size
        } else Double.NaN
        val band5to6Pct = if (validSleep.isNotEmpty()) {
            100.0 * validSleep.count { it in BAND_5_MGDL..BAND_6_MGDL } / validSleep.size
        } else Double.NaN
        val cvPct = if (validSleep.size >= 2 && mean > 0.0) {
            val variance = validSleep.sumOf { (it - mean) * (it - mean) } / validSleep.size
            100.0 * kotlin.math.sqrt(variance) / mean
        } else 0.0
        val wakeup = if (WAKEUP_0700_STEP < cgmGridMgdl.size) cgmGridMgdl[WAKEUP_0700_STEP] else Double.NaN

        // 16 half-hourly AGP points: 00:00, 00:30, ..., 07:30 (every 6 steps from 72..162)
        val agp = ArrayList<Double>(16)
        for (k in 0..15) {
            val idx = SLEEP_START_STEP + k * 6
            agp.add(if (idx < cgmGridMgdl.size) cgmGridMgdl[idx] else Double.NaN)
        }

        val actualSleepVals = if (sleepMask != null) {
            val arr = DoubleArray(cgmGridMgdl.size) { i ->
                if (i < sleepMask.size && sleepMask[i]) cgmGridMgdl[i] else Double.NaN
            }
            val validAct = arr.filter { !it.isNaN() }
            val actMean = if (validAct.isNotEmpty()) validAct.average() else Double.NaN
            val actTitr = if (validAct.isNotEmpty()) {
                100.0 * validAct.count { it in L1_MGDL..TITR_HIGH_MGDL } / validAct.size
            } else Double.NaN
            val actL1 = hasSustainedHypo(arr, L1_MGDL, 3)
            val actAl42 = validAct.any { it < XDRIP_ALARM_42_MGDL }
            Triple(actMean, actTitr, actL1 to actAl42)
        } else {
            Triple(Double.NaN, Double.NaN, false to false)
        }

        return NightSummaryMetrics(
            totalInsulinUnits = totalInsulinUnits,
            smbCount = smbCount,
            automationTriggerCount = automationTriggerCount,
            overnightMeanMgdl = mean,
            overnightNadirMgdl = nadirVal,
            overnightNadirHour = nadirHour,
            hasL1Hypo = hasL1,
            hasL2Hypo = hasL2,
            titrPct = titrPct,
            band5to6Pct = band5to6Pct,
            wakeupBgMgdl = wakeup,
            overnightCvPct = cvPct,
            halfHourlyAgpMgdl = agp,
            hasXdripAlarm42 = hasAlarm42,
            pureSleepHasL1Hypo = pureL1,
            pureSleepHasL2Hypo = pureL2,
            pureSleepTitrPct = pureTitr,
            pureSleepMeanMgdl = pureMean,
            actualSleepHasL1Hypo = actualSleepVals.third.first,
            actualSleepHasAlarm42 = actualSleepVals.third.second,
            actualSleepTitrPct = actualSleepVals.second,
            actualSleepMeanMgdl = actualSleepVals.first
        )
    }
}

object NightDatasetBuilder {
    private val json = Json { ignoreUnknownKeys = true }

    fun createFourWeeklyFolds(totalNights: Int): List<CvFold> {
        require(totalNights >= 4) { "Need at least 4 nights for 4-fold CV" }
        val folds = mutableListOf<CvFold>()
        val baseSize = totalNights / 4
        val rem = totalNights % 4
        var cursor = 0
        for (f in 0 until 4) {
            val len = baseSize + if (f < rem) 1 else 0
            val test = (cursor until cursor + len).toList()
            val train = (0 until totalNights).filter { it !in test }
            folds.add(CvFold(f, train, test))
            cursor += len
        }
        return folds
    }

    private fun interpolateCgmGrid(
        sgvs: List<SgvSample>,
        startMs: Long,
        steps: Int = 163,
        maxGapMs: Long = 20 * 60_000L
    ): Pair<DoubleArray, BooleanArray> {
        val grid = DoubleArray(steps) { Double.NaN }
        val valid = BooleanArray(steps) { false }
        if (sgvs.isEmpty()) return grid to valid

        var ptr = 0
        for (s in 0 until steps) {
            val t = startMs + s * 300_000L
            while (ptr < sgvs.size && sgvs[ptr].timestampMs < t) ptr++
            val prev = if (ptr > 0) sgvs[ptr - 1] else null
            val next = if (ptr < sgvs.size) sgvs[ptr] else null
            when {
                next != null && abs(next.timestampMs - t) <= 150_000L -> {
                    grid[s] = next.mgdl; valid[s] = true
                }
                prev != null && abs(t - prev.timestampMs) <= 150_000L -> {
                    grid[s] = prev.mgdl; valid[s] = true
                }
                prev != null && next != null && (next.timestampMs - prev.timestampMs) <= maxGapMs -> {
                    val alpha = (t - prev.timestampMs).toDouble() / (next.timestampMs - prev.timestampMs).toDouble()
                    grid[s] = prev.mgdl + alpha * (next.mgdl - prev.mgdl)
                    valid[s] = true
                }
            }
        }
        return grid to valid
    }

    fun buildSingleNight(
        nightIndex: Int,
        eveningStartMs: Long,
        timezoneId: String,
        allSgvs: List<SgvSample>,
        allBoluses: List<BolusSample>,
        allCarbs: List<CarbSample>,
        allTempBasals: List<RawTempBasalRecord>,
        allTempTargets: List<ManualOverrideTempTarget>,
        allProfileSwitches: List<ManualOverrideProfileSwitch>,
        allSiteChangesMs: List<Long>,
        allSettingsExportsMs: List<Long>,
        profileTimeline: ProfileTimeline?,
        rawCarbRecords: List<Triple<Long, Double, Long>>? = null,
        allBolusWizards: List<BolusWizardRecord> = emptyList(),
        biometrics: BiometricsTimeline? = null
    ): NightRecord {
        val sleepStartMs = eveningStartMs + NightMetricsCalculator.SLEEP_START_STEP * 300_000L
        val endMs = eveningStartMs + NightMetricsCalculator.END_STEP * 300_000L
        val zone = runCatching { ZoneId.of(timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
        val dateStr = Instant.ofEpochMilli(eveningStartMs).atZone(zone).toLocalDate().toString()

        val windowSgvs = allSgvs.filter { it.timestampMs in (eveningStartMs - 1_200_000L)..(endMs + 1_200_000L) }
        val (grid, valid) = interpolateCgmGrid(windowSgvs, eveningStartMs, 163)

        val podFlags = BooleanArray(163) { step ->
            val t = eveningStartMs + step * 300_000L
            allSiteChangesMs.any { sc -> t >= sc && (t - sc) <= 3 * 3_600_000L }
        }

        // Group raw carb records (or fallback to allCarbs) inside [eveningStartMs, endMs]
        val allCarbTimestamps = (rawCarbRecords?.map { it.first } ?: allCarbs.filter { it.grams > 0.0 }.map { it.timestampMs })
        val carbList = (rawCarbRecords ?: allCarbs.map { Triple(it.timestampMs, it.grams, 0L) })
            .filter { it.first in eveningStartMs..endMs && it.second > 0.0 }
            .sortedBy { it.first }

        val windowBoluses = allBoluses.filter { it.timestampMs in eveningStartMs..endMs && it.units > 0.0 }
        val nonSmbBoluses = windowBoluses.filter { !it.isSmb }

        // Any non-SMB bolus within +/-45 min of ANY declared carb (incl. pre-boluses & split meal boluses)
        // belongs to meal insulin rather than standalone bedtime manual corrections!
        val mealBoluses = mutableListOf<BolusSample>()
        val manualCorrBoluses = mutableListOf<BolusSample>()
        for (b in nonSmbBoluses) {
            val nearAnyCarb = allCarbTimestamps.any { ct -> abs(b.timestampMs - ct) <= 45 * 60_000L }
            if (nearAnyCarb) mealBoluses.add(b) else manualCorrBoluses.add(b)
        }

        val usedForEvent = HashSet<Int>()
        val mealEvents = carbList.map { (cTs, grams, durMs) ->
            var bestIdx = -1
            var bestDt = 45 * 60_000L + 1L
            for (i in mealBoluses.indices) {
                if (i in usedForEvent) continue
                val dt = abs(mealBoluses[i].timestampMs - cTs)
                if (dt < bestDt) {
                    bestDt = dt
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                usedForEvent.add(bestIdx)
                val b = mealBoluses[bestIdx]
                MealReplayEvent(cTs, grams, durMs, b.units, b.timestampMs)
            } else {
                MealReplayEvent(cTs, grams, durMs, 0.0, cTs)
            }
        }

        // Pair in-window Bolus Wizard records to mealEvents (for carbErrorSigma & backdated carb logging)
        // and to mealBoluses (so dynamic BolusWizardModel replaces frozen historical wizard boluses cleanly)
        val claimedBolusIdx = HashSet<Int>()
        val claimedMealIdx = HashSet<Int>()
        val pairedWizards = allBolusWizards
            .filter { wiz ->
                wiz.timestampMs in eveningStartMs..endMs &&
                    (wiz.carbsGrams > 0.0 || allCarbTimestamps.any { ct -> abs(wiz.timestampMs - ct) <= 45 * 60_000L })
            }
            .sortedBy { it.timestampMs }
            .map { wiz ->
                var matchedBolusTs: Long? = null
                if (wiz.totalCalculatedUnits > 0.0) {
                    var bestB = -1
                    var bestScore = Double.POSITIVE_INFINITY
                    for (i in mealBoluses.indices) {
                        if (i in claimedBolusIdx) continue
                        val dt = mealBoluses[i].timestampMs - wiz.timestampMs
                        if (dt in -10_000L..180_000L) {
                            val unitDiff = abs(mealBoluses[i].units - wiz.totalCalculatedUnits)
                            if (unitDiff <= 0.15) {
                                val score = unitDiff * 60_000.0 + abs(dt).toDouble()
                                if (score < bestScore) {
                                    bestScore = score
                                    bestB = i
                                }
                            }
                        }
                    }
                    if (bestB >= 0) {
                        claimedBolusIdx.add(bestB)
                        matchedBolusTs = mealBoluses[bestB].timestampMs
                    }
                }
                var matchedMealIdx: Int? = null
                if (wiz.carbsGrams > 0.0) {
                    var bestM = -1
                    var bestDt = 60 * 60_000L + 1L
                    for (m in mealEvents.indices) {
                        if (m in claimedMealIdx) continue
                        val me = mealEvents[m]
                        if (me.durationMs == 0L && abs(me.carbsGrams - wiz.carbsGrams) <= 0.5) {
                            val dt = abs(me.timestampMs - wiz.timestampMs)
                            if (dt < bestDt) {
                                bestDt = dt
                                bestM = m
                            }
                        }
                    }
                    if (bestM >= 0) {
                        claimedMealIdx.add(bestM)
                        matchedMealIdx = bestM
                    }
                }
                wiz.copy(
                    pairedMealIndex = matchedMealIdx,
                    pairedBolusTimestampMs = matchedBolusTs
                )
            }

        val smbCount = windowBoluses.count { it.isSmb }
        val bolusTotalUnits = windowBoluses.sumOf { it.units }

        // Compute total delivered insulin in [eveningStartMs, endMs] using minute-by-minute basal integration
        val basalDeliveredUnits = computeDeliveredBasalUnits(eveningStartMs, endMs, allTempBasals, profileTimeline)
        val totalInsulinUnits = bolusTotalUnits + basalDeliveredUnits

        val ttInWindow = allTempTargets.filter { it.timestampMs in eveningStartMs..endMs }
        val psInWindow = allProfileSwitches.filter { it.timestampMs in eveningStartMs..endMs }
        // Count automation trigger events (both automation TTs and automation timed profile switches)
        val autoTriggerCount = ttInWindow.count { it.isAutomation } + psInWindow.count { it.isAutomation }

        val primarySleep = biometrics?.primarySleepForNight(eveningStartMs, endMs)
        val sleepMask = if (biometrics != null && biometrics.hasSleepDataForWindow(eveningStartMs, endMs + 4 * 3_600_000L)) {
            BooleanArray(163) { step ->
                val t = eveningStartMs + step * 300_000L
                biometrics.isSleepingAt(t) == true
            }
        } else null
        val stepsPer5m = if (biometrics != null && biometrics.hasStepsForWindow(eveningStartMs, endMs)) {
            DoubleArray(163) { step ->
                val t = eveningStartMs + step * 300_000L
                biometrics.stepsInWindow(t, t + 300_000L)
            }
        } else null
        val hrPer5m = if (biometrics != null && biometrics.hasHrForWindow(eveningStartMs, endMs)) {
            DoubleArray(163) { step ->
                val t = eveningStartMs + step * 300_000L
                biometrics.meanHeartRateInWindow(t, t + 300_000L) ?: Double.NaN
            }
        } else null

        val metrics = NightMetricsCalculator.summarizeGrid(
            cgmGridMgdl = grid,
            totalInsulinUnits = totalInsulinUnits,
            smbCount = smbCount,
            automationTriggerCount = autoTriggerCount,
            sleepMask = sleepMask
        )

        return NightRecord(
            nightIndex = nightIndex,
            eveningDate = dateStr,
            startMs = eveningStartMs,
            sleepStartMs = sleepStartMs,
            endMs = endMs,
            cgmGridMgdl = grid,
            cgmValid = valid,
            inPostPodWindow = podFlags,
            mealEvents = mealEvents,
            mealBoluses = mealBoluses,
            manualCorrectionBoluses = manualCorrBoluses,
            tempTargetOverrides = ttInWindow,
            profileSwitchOverrides = psInWindow,
            siteChangesInEveningMs = allSiteChangesMs.filter { it in eveningStartMs..endMs },
            lastPodChangeBeforeStartMs = allSiteChangesMs.lastOrNull { it < eveningStartMs },
            lastSettingsExportBeforeStartMs = allSettingsExportsMs.lastOrNull { it < eveningStartMs },
            observedMetrics = metrics,
            bolusWizardEvents = pairedWizards,
            sleepMask = sleepMask,
            stepsPer5m = stepsPer5m,
            hrPer5m = hrPer5m,
            observedSleepSession = primarySleep
        )
    }

    fun computeDeliveredBasalUnits(
        startMs: Long,
        endMs: Long,
        tempBasals: List<RawTempBasalRecord>,
        profileTimeline: ProfileTimeline?
    ): Double {
        if (profileTimeline == null) return 0.0
        val sortedTbs = tempBasals.filter { it.storedDurationMs >= 5_000L && it.startMs < endMs && it.startMs + it.storedDurationMs > startMs }
        var total = 0.0
        var t = startMs
        var tbPtr = 0
        while (t < endMs) {
            val mid = t + 30_000L
            while (tbPtr < sortedTbs.size && sortedTbs[tbPtr].startMs + sortedTbs[tbPtr].storedDurationMs <= mid) {
                tbPtr++
            }
            var rateUhr: Double? = null
            for (k in tbPtr until sortedTbs.size) {
                val tb = sortedTbs[k]
                if (tb.startMs > mid) break
                val nextStart = if (k + 1 < sortedTbs.size) sortedTbs[k + 1].startMs else Long.MAX_VALUE
                val effEnd = min(tb.startMs + tb.storedDurationMs, nextStart)
                if (mid in tb.startMs until effEnd) {
                    rateUhr = tb.rateUhr
                    break
                }
            }
            val effRate = rateUhr ?: profileTimeline.resolveAt(mid)?.let {
                app.aaps.core.interfaces.aps.RoundUtil.roundTo(it.currentBasalUhr, 0.05)
            } ?: 0.0
            total += effRate / 60.0
            t += 60_000L
        }
        return total
    }

    private fun parseIsoMs(iso: String?): Long? =
        if (iso.isNullOrBlank()) null else runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()

    fun parseBolusWizardRecord(ts: Long, bcrRaw: String): BolusWizardRecord? {
        if (bcrRaw.isBlank()) return null
        val obj = runCatching { json.parseToJsonElement(bcrRaw).jsonObject }.getOrNull() ?: return null
        if (obj["isValid"]?.jsonPrimitive?.booleanOrNull == false) return null
        val wizTs = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: ts
        val carbs = obj["carbs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val cob = obj["cob"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val bolusIob = obj["bolusIOB"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val basalIob = obj["basalIOB"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val bgMgdl = obj["glucoseValue"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val ic = obj["ic"]?.jsonPrimitive?.doubleOrNull ?: 8.0
        val isf = obj["isf"]?.jsonPrimitive?.doubleOrNull ?: 45.0
        val tLow = obj["targetBGLow"]?.jsonPrimitive?.doubleOrNull ?: 99.0
        val tHigh = obj["targetBGHigh"]?.jsonPrimitive?.doubleOrNull ?: tLow
        val pct = obj["percentageCorrection"]?.jsonPrimitive?.intOrNull ?: 100
        val otherCorr = obj["otherCorrection"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val superBolus = obj["superbolusInsulin"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val totCalc = obj["totalInsulin"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val wasGlucose = obj["wasGlucoseUsed"]?.jsonPrimitive?.booleanOrNull ?: true
        val wasTrend = obj["wasTrendUsed"]?.jsonPrimitive?.booleanOrNull ?: true
        val wasCob = obj["wasCOBUsed"]?.jsonPrimitive?.booleanOrNull ?: true
        val wasBolIob = obj["wasBolusIOBUsed"]?.jsonPrimitive?.booleanOrNull ?: true
        val wasBasIob = obj["wasBasalIOBUsed"]?.jsonPrimitive?.booleanOrNull ?: true
        val wasSuper = obj["wasSuperbolusUsed"]?.jsonPrimitive?.booleanOrNull ?: false
        val wasTt = obj["wasTempTargetUsed"]?.jsonPrimitive?.booleanOrNull ?: false

        // Detect AAPS 4.0.0 (#2561: unscaled IOB) vs legacy AAPS 3.3.x (scaled IOB) for zero-drift historical replay
        val gIns = if (wasGlucose) (obj["glucoseInsulin"]?.jsonPrimitive?.doubleOrNull ?: 0.0) else 0.0
        val trIns = if (wasTrend) (obj["trendInsulin"]?.jsonPrimitive?.doubleOrNull ?: 0.0) else 0.0
        val cIns = if (ic > 0.0) carbs / ic else 0.0
        val cobIns = if (wasCob && ic > 0.0) cob / ic else 0.0
        val iobSum = (if (wasBolIob) bolusIob else 0.0) + (if (wasBasIob) basalIob else 0.0)
        val sbIns = if (wasSuper) superBolus else 0.0
        val pctFrac = pct / 100.0
        val c40 = max(0.0, app.aaps.core.interfaces.aps.RoundUtil.roundTo((gIns + trIns + cIns + cobIns) * pctFrac - iobSum + otherCorr + sbIns, 0.05))
        val c33 = max(0.0, app.aaps.core.interfaces.aps.RoundUtil.roundTo((gIns + trIns + cIns + cobIns - iobSum + otherCorr) * pctFrac + sbIns, 0.05))
        val unscaledIob = abs(c40 - totCalc) <= abs(c33 - totCalc) + 1e-6

        return BolusWizardRecord(
            timestampMs = wizTs,
            carbsGrams = carbs,
            historicalCobGrams = cob,
            historicalBolusIob = bolusIob,
            historicalBasalIob = basalIob,
            historicalGlucoseMgdl = bgMgdl,
            historicalIcGramsPerU = ic,
            historicalIsfMgdlPerU = isf,
            targetBgLowMgdl = tLow,
            targetBgHighMgdl = tHigh,
            percentageCorrection = pct,
            otherCorrectionUnits = otherCorr,
            superbolusInsulinUnits = superBolus,
            totalCalculatedUnits = totCalc,
            wasGlucoseUsed = wasGlucose,
            wasTrendUsed = wasTrend,
            wasCobUsed = wasCob,
            wasBolusIobUsed = wasBolIob,
            wasBasalIobUsed = wasBasIob,
            wasSuperbolusUsed = wasSuper,
            wasTempTargetUsed = wasTt,
            unscaledIobMode = unscaledIob
        )
    }

    private fun parseTimeSec(t: String?): Int {
        if (t.isNullOrBlank()) return 0
        val parts = t.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return h * 3600 + m * 60
    }

    private fun parseProfileJson(
        profileJsonStr: String,
        fallbackName: String,
        defaultPeakMin: Int,
        defaultDiaHours: Double
    ): BaseProfileSchedule? {
        val obj = runCatching { json.parseToJsonElement(profileJsonStr).jsonObject }.getOrNull() ?: return null
        val units = obj["units"]?.jsonPrimitive?.content ?: "mmol"
        val isMmol = units.lowercase().contains("mmol")
        val tz = obj["timezone"]?.jsonPrimitive?.content ?: "Europe/London"
        val icfg = obj["iCfg"]?.jsonObject
        val diaH = icfg?.get("insulinEndTime")?.jsonPrimitive?.longOrNull?.let { it / 3_600_000.0 }
            ?: obj["dia"]?.jsonPrimitive?.doubleOrNull
            ?: defaultDiaHours
        val peakM = icfg?.get("insulinPeakTime")?.jsonPrimitive?.longOrNull?.let { (it / 60_000L).toInt() }
            ?: defaultPeakMin

        fun parseBlocks(key: String): List<TimedBlock> {
            val arr = obj[key]?.jsonArray ?: return emptyList()
            return arr.mapNotNull { el ->
                val o = el.jsonObject
                val sec = o["timeAsSeconds"]?.jsonPrimitive?.intOrNull ?: parseTimeSec(o["time"]?.jsonPrimitive?.content)
                val v = o["value"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                TimedBlock(sec, v)
            }.sortedBy { it.timeAsSeconds }
        }

        val lowBlocks = parseBlocks("target_low")
        val highBlocks = parseBlocks("target_high")
        val targetBlocks = lowBlocks.mapIndexed { idx, lb ->
            val hb = highBlocks.getOrNull(idx) ?: lb
            TimedTargetBlock(lb.timeAsSeconds, lb.value, hb.value)
        }
        return BaseProfileSchedule(
            name = fallbackName,
            isMmol = isMmol,
            timezoneId = tz,
            diaHours = diaH,
            peakMinutes = peakM,
            basalBlocks = parseBlocks("basal"),
            isfBlocks = parseBlocks("sens"),
            icBlocks = parseBlocks("carbratio"),
            targetBlocks = targetBlocks
        )
    }

    fun loadFromReplayFile(
        replayPath: String,
        numNights: Int = 28,
        startHourLocal: Int = 18,
        biometricsPath: String? = null
    ): LoadedReplayDataset {
        val root = json.parseToJsonElement(File(replayPath).readText()).jsonObject
        val embeddedBio = root["biometrics"]?.jsonObject?.let { BiometricsLoader.parseJsonObject(it) } ?: BiometricsTimeline()
        val sidecarBio = biometricsPath?.let { BiometricsLoader.loadFromJsonFile(it) } ?: BiometricsTimeline()
        val biometrics = embeddedBio.mergeWith(sidecarBio)
        val cfg = root["controllerConfig"]!!.jsonObject
        val entriesArr = root["entries"]!!.jsonArray
        val treatmentsArr = root["treatments"]!!.jsonArray

        val settings = ControllerSettings(
            insulinPeakMinutes = cfg["insulinPeakMinutes"]?.jsonPrimitive?.intOrNull ?: 75,
            insulinDiaHours = cfg["insulinDiaHours"]?.jsonPrimitive?.doubleOrNull ?: 9.0,
            useDynamicSensitivity = cfg["useDynamicSensitivity"]?.jsonPrimitive?.booleanOrNull ?: true,
            dynIsfAdjustPercent = cfg["dynIsfAdjustPercent"]?.jsonPrimitive?.doubleOrNull ?: 75.0,
            dynIsfAdjustSensitivity = cfg["dynIsfAdjustSensitivity"]?.jsonPrimitive?.booleanOrNull ?: true,
            useSmb = cfg["useSmb"]?.jsonPrimitive?.booleanOrNull ?: true,
            useUam = cfg["useUam"]?.jsonPrimitive?.booleanOrNull ?: true,
            enableSmbAlways = cfg["enableSmbAlways"]?.jsonPrimitive?.booleanOrNull ?: false,
            enableSmbWithCob = cfg["enableSmbWithCob"]?.jsonPrimitive?.booleanOrNull ?: true,
            enableSmbAfterCarbs = cfg["enableSmbAfterCarbs"]?.jsonPrimitive?.booleanOrNull ?: true,
            enableSmbWithTempTarget = cfg["enableSmbWithTempTarget"]?.jsonPrimitive?.booleanOrNull ?: false,
            enableSmbWithHighTempTarget = cfg["enableSmbWithHighTempTarget"]?.jsonPrimitive?.booleanOrNull ?: false,
            sensitivityRaisesTarget = cfg["sensitivityRaisesTarget"]?.jsonPrimitive?.booleanOrNull ?: false,
            maxBasal = cfg["maxBasal"]?.jsonPrimitive?.doubleOrNull ?: 6.0,
            maxIobSmb = cfg["maxIobSmb"]?.jsonPrimitive?.doubleOrNull ?: 15.0,
            maxDailySafetyMultiplier = cfg["maxDailySafetyMultiplier"]?.jsonPrimitive?.doubleOrNull ?: 3.0,
            currentBasalSafetyMultiplier = cfg["currentBasalSafetyMultiplier"]?.jsonPrimitive?.doubleOrNull ?: 4.0,
            min5mCarbImpactSmb = cfg["min5mCarbImpactSmb"]?.jsonPrimitive?.doubleOrNull ?: 8.0,
            absorptionCutoff = cfg["absorptionCutoff"]?.jsonPrimitive?.doubleOrNull ?: 6.0,
            smbIntervalMinutes = cfg["smbIntervalMinutes"]?.jsonPrimitive?.intOrNull ?: 3,
            smbMaxMinutes = cfg["smbMaxMinutes"]?.jsonPrimitive?.intOrNull ?: 30,
            uamSmbMaxMinutes = cfg["uamSmbMaxMinutes"]?.jsonPrimitive?.intOrNull ?: 30,
            carbsReqThreshold = cfg["carbsReqThreshold"]?.jsonPrimitive?.intOrNull ?: 2,
            bolusSnoozeDiaDivisor = cfg["bolusSnoozeDiaDivisor"]?.jsonPrimitive?.doubleOrNull ?: 2.0,
            automationEventsJson = cfg["automationEventsJson"]?.jsonPrimitive?.content ?: "[]"
        )

        val allSgvs = entriesArr.mapNotNull { el ->
            val o = el.jsonObject
            if (o["isValid"]?.jsonPrimitive?.booleanOrNull == false) return@mapNotNull null
            val t = o["date"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val v = o["sgv"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            SgvSample(t, v)
        }.sortedBy { it.timestampMs }

        val profileSwitches = mutableListOf<ProfileSwitchEvent>()
        val psOverrides = mutableListOf<ManualOverrideProfileSwitch>()
        val boluses = mutableListOf<BolusSample>()
        val carbs = mutableListOf<CarbSample>()
        val rawCarbs = mutableListOf<Triple<Long, Double, Long>>()
        val tempBasals = mutableListOf<RawTempBasalRecord>()
        val tempTargets = mutableListOf<TempTargetEvent>()
        val ttOverrides = mutableListOf<ManualOverrideTempTarget>()
        val siteChanges = mutableListOf<Long>()
        val settingsExports = mutableListOf<Long>()
        val bolusWizards = mutableListOf<BolusWizardRecord>()

        for (el in treatmentsArr) {
            val o = el.jsonObject
            if (o["isValid"]?.jsonPrimitive?.booleanOrNull == false) continue
            val type = o["eventType"]?.jsonPrimitive?.content ?: continue
            val ts = o["date"]?.jsonPrimitive?.longOrNull ?: parseIsoMs(o["created_at"]?.jsonPrimitive?.content) ?: continue

            val bcrEl = o["bolusCalculatorResult"]
            if (bcrEl != null) {
                val bcrStr = if (bcrEl is JsonObject) bcrEl.toString() else (runCatching { bcrEl.jsonPrimitive.content }.getOrNull() ?: "")
                parseBolusWizardRecord(ts, bcrStr)?.let { bolusWizards.add(it) }
            }

            val ins = o["insulin"]?.jsonPrimitive?.doubleOrNull
            if (ins != null && ins > 0.0) {
                val isSmb = o["type"]?.jsonPrimitive?.content == "SMB"
                boluses.add(BolusSample(ts, ins, isSmb))
            }
            val cb = o["carbs"]?.jsonPrimitive?.doubleOrNull
            if (cb != null && cb > 0.0) {
                val carbDurMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                    ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                    ?: 0L
                rawCarbs.add(Triple(ts, cb, carbDurMs))
                carbs.addAll(CarbExpander.expand(ts, cb, carbDurMs))
            }

            when (type) {
                "Site Change" -> siteChanges.add(ts)
                "SettingsExport" -> settingsExports.add(ts)
                "Profile Switch" -> {
                    val pj = o["profileJson"]?.jsonPrimitive?.content ?: continue
                    val name = o["originalProfileName"]?.jsonPrimitive?.content
                        ?: o["profile"]?.jsonPrimitive?.content ?: "Profile"
                    val sched = parseProfileJson(pj, name, settings.insulinPeakMinutes, settings.insulinDiaHours) ?: continue
                    val pct = o["percentage"]?.jsonPrimitive?.intOrNull ?: 100
                    val origDurMs = o["originalDuration"]?.jsonPrimitive?.longOrNull
                    val storedDurMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    val causalDurMs = if (origDurMs != null && origDurMs > 0L) origDurMs else storedDurMs
                    val tsHours = o["timeshift"]?.jsonPrimitive?.longOrNull?.let { (it / 3_600_000L).toInt() } ?: 0
                    profileSwitches.add(ProfileSwitchEvent(ts, sched, pct, causalDurMs, tsHours))
                    val notes = (o["notes"]?.jsonPrimitive?.content ?: "").lowercase()
                    val isAuto = causalDurMs > 0L && (notes.contains("automation") || pct in setOf(50, 125, 200) && causalDurMs in setOf(10 * 60_000L, 15 * 60_000L, 120 * 60_000L))
                    psOverrides.add(ManualOverrideProfileSwitch(ts, pct, causalDurMs, tsHours, isAuto))
                }
                "Temp Basal" -> {
                    val rate = o["absolute"]?.jsonPrimitive?.doubleOrNull
                        ?: o["rate"]?.jsonPrimitive?.doubleOrNull
                        ?: continue
                    val durMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    tempBasals.add(RawTempBasalRecord(ts, rate, durMs, null))
                }
                "Temporary Target" -> {
                    val durMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    var top = o["targetTop"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    var bot = o["targetBottom"]?.jsonPrimitive?.doubleOrNull ?: top
                    val units = o["units"]?.jsonPrimitive?.content ?: "mg/dl"
                    if (units.lowercase().contains("mmol") && top in 1.0..29.9) {
                        top *= Constants.MMOLL_TO_MGDL
                        bot *= Constants.MMOLL_TO_MGDL
                    }
                    tempTargets.add(TempTargetEvent(ts, durMs, bot, top))
                    val reason = (o["reason"]?.jsonPrimitive?.content ?: "").lowercase()
                    val isAuto = reason == "automation"
                    ttOverrides.add(ManualOverrideTempTarget(ts, durMs, bot, top, isAuto))
                }
            }
        }

        boluses.sortBy { it.timestampMs }
        carbs.sortBy { it.timestampMs }
        tempBasals.sortBy { it.startMs }
        siteChanges.sort()
        settingsExports.sort()
        bolusWizards.sortBy { it.timestampMs }
        val tz = profileSwitches.lastOrNull()?.baseSchedule?.timezoneId ?: "Europe/London"
        val zone = runCatching { ZoneId.of(tz) }.getOrElse { ZoneId.of("Europe/London") }
        val profileTimeline = ProfileTimeline(profileSwitches, profileRevertCommitLatencyMs = 5_000L)
        val tddEngine = TddCalculatorEngine(
            startMs = allSgvs.first().timestampMs,
            endMs = allSgvs.last().timestampMs + 600_000L,
            boluses = boluses,
            tempBasals = tempBasals,
            carbs = carbs,
            profileTimeline = profileTimeline
        )

        // Find the most recent complete 13.5h window covered by SGVs
        val lastSgvZdt = Instant.ofEpochMilli(allSgvs.last().timestampMs).atZone(zone)
        val nights = if (startHourLocal < 12) {
            val endHourNeeded = startHourLocal + 14
            val lastCompleteDate: LocalDate = if (lastSgvZdt.hour >= endHourNeeded) {
                lastSgvZdt.toLocalDate()
            } else {
                lastSgvZdt.toLocalDate().minusDays(1)
            }
            val firstDate = lastCompleteDate.minusDays((numNights - 1).toLong())
            (0 until numNights).map { idx ->
                val d = firstDate.plusDays(idx.toLong())
                val startMs = d.atTime(startHourLocal, 0).atZone(zone).toInstant().toEpochMilli()
                buildSingleNight(
                    nightIndex = idx,
                    eveningStartMs = startMs,
                    timezoneId = tz,
                    allSgvs = allSgvs,
                    allBoluses = boluses,
                    allCarbs = carbs,
                    allTempBasals = tempBasals,
                    allTempTargets = ttOverrides,
                    allProfileSwitches = psOverrides,
                    allSiteChangesMs = siteChanges,
                    allSettingsExportsMs = settingsExports,
                    profileTimeline = profileTimeline,
                    rawCarbRecords = rawCarbs,
                    allBolusWizards = bolusWizards,
                    biometrics = biometrics.takeUnless { it.isEmpty }
                )
            }
        } else {
            val lastCompleteWakeDate: LocalDate = if (lastSgvZdt.hour > 7 || (lastSgvZdt.hour == 7 && lastSgvZdt.minute >= 30)) {
                lastSgvZdt.toLocalDate()
            } else {
                lastSgvZdt.toLocalDate().minusDays(1)
            }
            val firstEveningDate = lastCompleteWakeDate.minusDays(numNights.toLong())
            (0 until numNights).map { idx ->
                val evDate = firstEveningDate.plusDays(idx.toLong())
                val startMs = evDate.atTime(startHourLocal, 0).atZone(zone).toInstant().toEpochMilli()
                buildSingleNight(
                    nightIndex = idx,
                    eveningStartMs = startMs,
                    timezoneId = tz,
                    allSgvs = allSgvs,
                    allBoluses = boluses,
                    allCarbs = carbs,
                    allTempBasals = tempBasals,
                    allTempTargets = ttOverrides,
                    allProfileSwitches = psOverrides,
                    allSiteChangesMs = siteChanges,
                    allSettingsExportsMs = settingsExports,
                    profileTimeline = profileTimeline,
                    rawCarbRecords = rawCarbs,
                    allBolusWizards = bolusWizards,
                    biometrics = biometrics.takeUnless { it.isEmpty }
                )
            }
        }

        return LoadedReplayDataset(
            settings = settings,
            timezoneId = tz,
            allSgvs = allSgvs,
            allBoluses = boluses,
            allCarbs = carbs,
            allTempBasals = tempBasals,
            allTempTargets = tempTargets,
            allProfileSwitches = profileSwitches,
            allSiteChangesMs = siteChanges,
            allSettingsExportsMs = settingsExports,
            profileTimeline = profileTimeline,
            tddEngine = tddEngine,
            nights = nights,
            allBolusWizards = bolusWizards,
            biometrics = biometrics
        )
    }
}
