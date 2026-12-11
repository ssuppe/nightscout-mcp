package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.RoundUtil
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.Serializable

enum class ManualCorrectionMode(val probMultiplier: Double) {
    FITTED(1.0),
    HALF_FREQ(0.5),
    OFF(0.0)
}

data class ManualCorrectionTrainingRow(
    val bgMgdl: Double,
    val targetMgdl: Double,
    val iobUnits: Double,
    val isBedtimeAwake: Boolean, // 18:00..01:00 or 06:00..07:30 vs deep sleep 01:00..06:00
    val fired: Boolean,
    val doseUnits: Double = 0.0
)

@Serializable
data class ManualCorrectionModel(
    val logitIntercept: Double,
    val logitSlopeExcessBgMmol: Double,
    val logitSlopeIob: Double,
    val logitSlopeAwake: Double,
    val doseIntercept: Double,
    val doseSlopeExcessBgMmol: Double,
    val doseSlopeIob: Double,
    val bgFloorMgdl: Double = 126.0, // ~7.0 mmol/L
    val maxDoseUnits: Double = 12.0,
    val nPositiveEvents: Int = 0
) {
    private fun sigmoid(x: Double): Double = when {
        x >= 30.0 -> 1.0
        x <= -30.0 -> 0.0
        else -> 1.0 / (1.0 + exp(-x))
    }

    fun triggerProbability(
        bgMgdl: Double,
        targetMgdl: Double,
        iobUnits: Double,
        isBedtimeAwake: Boolean
    ): Double {
        if (bgMgdl < bgFloorMgdl || nPositiveEvents == 0) return 0.0
        val excessMmol = max(0.0, bgMgdl - targetMgdl) / Constants.MMOLL_TO_MGDL
        val awake = if (isBedtimeAwake) 1.0 else 0.0
        val z = logitIntercept +
            logitSlopeExcessBgMmol * excessMmol +
            logitSlopeIob * iobUnits +
            logitSlopeAwake * awake
        return sigmoid(z).coerceIn(0.0, 0.75)
    }

    fun predictDoseUnits(bgMgdl: Double, targetMgdl: Double, iobUnits: Double): Double {
        val excessMmol = max(0.0, bgMgdl - targetMgdl) / Constants.MMOLL_TO_MGDL
        val raw = doseIntercept + doseSlopeExcessBgMmol * excessMmol + doseSlopeIob * iobUnits
        return RoundUtil.roundTo(raw.coerceIn(0.5, maxDoseUnits), 0.05)
    }

    fun maybeDrawCorrection(
        bgMgdl: Double,
        targetMgdl: Double,
        iobUnits: Double,
        isBedtimeAwake: Boolean,
        minutesSinceLastManualCorr: Int,
        mode: ManualCorrectionMode,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int,
        stepIdx: Int
    ): Double {
        if (mode == ManualCorrectionMode.OFF || minutesSinceLastManualCorr < 60) return 0.0
        val p = (triggerProbability(bgMgdl, targetMgdl, iobUnits, isBedtimeAwake) * mode.probMultiplier).coerceIn(0.0, 0.95)
        if (p <= 0.0) return 0.0
        val u = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_MANUAL_CORRECTION)
        return if (u < p) predictDoseUnits(bgMgdl, targetMgdl, iobUnits) else 0.0
    }

    companion object {
        const val CH_MANUAL_CORRECTION = 301

        private fun solveSmall(aIn: Array<DoubleArray>, bIn: DoubleArray): DoubleArray {
            val n = bIn.size
            val a = Array(n) { r -> aIn[r].copyOf() }
            val b = bIn.copyOf()
            for (i in 0 until n) {
                var pivot = i
                for (r in i + 1 until n) {
                    if (abs(a[r][i]) > abs(a[pivot][i])) pivot = r
                }
                val tr = a[i]; a[i] = a[pivot]; a[pivot] = tr
                val tb = b[i]; b[i] = b[pivot]; b[pivot] = tb
                val d = a[i][i]
                if (abs(d) < 1e-12) continue
                for (c in i until n) a[i][c] /= d
                b[i] /= d
                for (r in 0 until n) {
                    if (r == i) continue
                    val f = a[r][i]
                    for (c in i until n) a[r][c] -= f * a[i][c]
                    b[r] -= f * b[i]
                }
            }
            return b
        }

        fun fit(rows: List<ManualCorrectionTrainingRow>): ManualCorrectionModel {
            val pos = rows.filter { it.fired && it.doseUnits > 0.0 }
            if (pos.isEmpty() || rows.size < 10) {
                return ManualCorrectionModel(
                    logitIntercept = -10.0,
                    logitSlopeExcessBgMmol = 0.0,
                    logitSlopeIob = 0.0,
                    logitSlopeAwake = 0.0,
                    doseIntercept = 1.0,
                    doseSlopeExcessBgMmol = 0.3,
                    doseSlopeIob = -0.1,
                    nPositiveEvents = 0
                )
            }

            // Regularized logistic regression via IRLS (4 params: intercept, excessBgMmol, iob, awake)
            val eligible = rows.filter { it.bgMgdl >= 115.0 }
            val beta = doubleArrayOf(-4.5, 0.35, -0.15, 0.8)
            val l2 = doubleArrayOf(0.05, 0.25, 0.25, 0.25)

            for (iter in 0 until 15) {
                val h = Array(4) { DoubleArray(4) }
                val g = DoubleArray(4)
                for (r in eligible) {
                    val x = doubleArrayOf(
                        1.0,
                        max(0.0, r.bgMgdl - r.targetMgdl) / Constants.MMOLL_TO_MGDL,
                        r.iobUnits,
                        if (r.isBedtimeAwake) 1.0 else 0.0
                    )
                    var eta = 0.0
                    for (j in 0..3) eta += beta[j] * x[j]
                    val p = 1.0 / (1.0 + exp(-eta.coerceIn(-25.0, 25.0)))
                    val w = max(1e-6, p * (1.0 - p))
                    val y = if (r.fired) 1.0 else 0.0
                    for (i in 0..3) {
                        g[i] += (y - p) * x[i]
                        for (j in 0..3) h[i][j] += w * x[i] * x[j]
                    }
                }
                for (i in 0..3) {
                    h[i][i] += l2[i]
                    g[i] -= l2[i] * beta[i]
                }
                val step = solveSmall(h, g)
                var maxDelta = 0.0
                for (i in 0..3) {
                    beta[i] += step[i].coerceIn(-2.0, 2.0)
                    maxDelta = max(maxDelta, abs(step[i]))
                }
                if (maxDelta < 1e-5) break
            }

            // Ridge OLS for dose (3 params: intercept, excessBgMmol, iob)
            val dA = Array(3) { DoubleArray(3) }
            val dB = DoubleArray(3)
            for (r in pos) {
                val x = doubleArrayOf(
                    1.0,
                    max(0.0, r.bgMgdl - r.targetMgdl) / Constants.MMOLL_TO_MGDL,
                    r.iobUnits
                )
                for (i in 0..2) {
                    dB[i] += x[i] * r.doseUnits
                    for (j in 0..2) dA[i][j] += x[i] * x[j]
                }
            }
            dA[0][0] += 0.2
            dA[1][1] += 1.0
            dA[2][2] += 1.0
            val dTheta = solveSmall(dA, dB)

            val maxObsDose = pos.maxOf { it.doseUnits }.coerceIn(3.0, 15.0)
            return ManualCorrectionModel(
                logitIntercept = beta[0],
                logitSlopeExcessBgMmol = beta[1].coerceAtLeast(0.0),
                logitSlopeIob = beta[2],
                logitSlopeAwake = beta[3],
                doseIntercept = dTheta[0].coerceIn(0.2, 6.0),
                doseSlopeExcessBgMmol = dTheta[1].coerceIn(0.0, 2.5),
                doseSlopeIob = dTheta[2].coerceIn(-1.0, 0.5),
                bgFloorMgdl = 126.0,
                maxDoseUnits = maxObsDose,
                nPositiveEvents = pos.size
            )
        }

        fun extractTrainingRows(
            nights: List<NightRecord>,
            dataset: LoadedReplayDataset
        ): List<ManualCorrectionTrainingRow> {
            val zone = runCatching { ZoneId.of(dataset.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
            val rows = ArrayList<ManualCorrectionTrainingRow>(nights.size * 162)
            for (n in nights) {
                val corrByStep = HashMap<Int, Double>()
                for (b in n.manualCorrectionBoluses) {
                    val s = ((b.timestampMs - n.startMs) / 300_000L).toInt().coerceIn(0, 161)
                    corrByStep[s] = (corrByStep[s] ?: 0.0) + b.units
                }
                var lastCorrStep = -100
                for (s in 0 until 162) {
                    if (!n.cgmValid[s]) continue
                    val tMs = n.startMs + s * 300_000L
                    val z = Instant.ofEpochMilli(tMs).atZone(zone)
                    val hour = z.hour
                    // Ground-truth wearable sleep when available, else bedtime/awake vs deep sleep 01:00..05:59
                    val isAwake = n.sleepMask?.let { !it[s] } ?: (hour >= 18 || hour < 1 || hour >= 6)
                    val dose = corrByStep[s] ?: 0.0
                    val fired = dose > 0.0
                    if (!fired && (s - lastCorrStep) < 12) continue // 60m refractory after a correction
                    val prof = dataset.profileTimeline.resolveAt(tMs)
                    val target = prof?.targetMidMgdl ?: 99.1
                    val iob = IobHistoryMath.calculateIobAt(
                        evalTimeMs = tMs,
                        nowMs = tMs,
                        boluses = dataset.allBoluses,
                        tempBasals = dataset.allTempBasals,
                        profileTimeline = dataset.profileTimeline,
                        sensitivityRatioForBasal = 1.0,
                        includeZeroTempAfterNow = false
                    ).iob
                    rows.add(
                        ManualCorrectionTrainingRow(
                            bgMgdl = n.cgmGridMgdl[s],
                            targetMgdl = target,
                            iobUnits = iob,
                            isBedtimeAwake = isAwake,
                            fired = fired,
                            doseUnits = dose
                        )
                    )
                    if (fired) lastCorrStep = s
                }
            }
            return rows
        }
    }
}

data class ScheduledRescue(
    val triggeredStep: Int,
    val deliveryStep: Int,
    val grams: Double,
    val loggedToController: Boolean,
    val latencyMinutes: Int = (deliveryStep - triggeredStep) * 5
)

interface RescuePolicy {
    fun maybeSchedule(
        simBgMgdl: Double,
        stepIdx: Int,
        lastRescueScheduledStep: Int,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int,
        delta5mMgdl: Double = 0.0,
        netIobUnits: Double = 0.0,
        nowMs: Long = 0L,
        timezoneId: String = "Europe/London",
        isAwakeOverride: Boolean? = null
    ): ScheduledRescue?
}

/**
 * Synthetic nocturnal hypo rescue trigger per Spec v2.2 §3.3:
 * Triggers strictly on simulated CGM < 3.5 mmol/L (63.06 mg/dL) after a wake-up latency
 * (swept 10 / 20 / 30 min), delivering 15g fast-acting carbs (75% unlogged, 25% logged).
 */
data class SyntheticRescuePolicy(
    val thresholdMgdl: Double = 3.5 * Constants.MMOLL_TO_MGDL, // 63.06 mg/dL
    val fixedLatencyMin: Int? = null, // null -> random uniform {10, 20, 30} min via Philox32
    val gramsPerRescue: Double = 15.0,
    val loggedProbability: Double = 0.25,
    val cooldownSteps: Int = 9, // 45 minutes
    val deepLowThresholdMgdl: Double = 3.5 * Constants.MMOLL_TO_MGDL,
    val overtreatProbability: Double = 0.0,
    val deepLowOvertreatProbability: Double = 0.0,
    val overtreatGrams: Double = 30.0
) : RescuePolicy {
    override fun maybeSchedule(
        simBgMgdl: Double,
        stepIdx: Int,
        lastRescueScheduledStep: Int,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int,
        delta5mMgdl: Double,
        netIobUnits: Double,
        nowMs: Long,
        timezoneId: String,
        isAwakeOverride: Boolean?
    ): ScheduledRescue? = maybeSchedule(simBgMgdl, stepIdx, lastRescueScheduledStep, seed, outerIdx, innerIdx, nightSlot)

    fun maybeSchedule(
        simBgMgdl: Double,
        stepIdx: Int,
        lastRescueScheduledStep: Int,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int
    ): ScheduledRescue? {
        if (simBgMgdl >= thresholdMgdl) return null
        if (stepIdx - lastRescueScheduledStep < cooldownSteps) return null
        val latencyMin = fixedLatencyMin ?: run {
            val uLat = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_RESCUE_LATENCY)
            when {
                uLat < 1.0 / 3.0 -> 10
                uLat < 2.0 / 3.0 -> 20
                else -> 30
            }
        }
        val delaySteps = max(1, latencyMin / 5)
        val uLog = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_RESCUE_LOGGED)
        val pOver = if (simBgMgdl < deepLowThresholdMgdl) deepLowOvertreatProbability else overtreatProbability
        val grams = if (pOver > 0.0) {
            val uOver = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_RESCUE_OVERTREAT)
            if (uOver < pOver) overtreatGrams else gramsPerRescue
        } else {
            gramsPerRescue
        }
        return ScheduledRescue(
            triggeredStep = stepIdx,
            deliveryStep = stepIdx + delaySteps,
            grams = grams,
            loggedToController = uLog < loggedProbability
        )
    }

    companion object {
        const val CH_RESCUE_LATENCY = 401
        const val CH_RESCUE_LOGGED = 402
        const val CH_RESCUE_OVERTREAT = 403

        /**
         * Realistic nocturnal xDrip alarm rescue model:
         * - Alarm at 4.2 mmol/L (75.68 mg/dL), wake latency swept {10, 20, 30} min.
         * - 15 g fast carbs normally; 20% starved-overeat (30 g) at 3.5-4.2, 50% when deep low (< 3.5 mmol/L).
         */
        fun xdripRealistic(fixedLatencyMin: Int? = null): SyntheticRescuePolicy = SyntheticRescuePolicy(
            thresholdMgdl = 4.2 * Constants.MMOLL_TO_MGDL,
            fixedLatencyMin = fixedLatencyMin,
            gramsPerRescue = 15.0,
            loggedProbability = 0.25,
            cooldownSteps = 9,
            deepLowThresholdMgdl = 3.5 * Constants.MMOLL_TO_MGDL,
            overtreatProbability = 0.20,
            deepLowOvertreatProbability = 0.50,
            overtreatGrams = 30.0
        )
    }
}

/**
 * Awake trend-aware + nocturnal alarm rescue policy (P0.3):
 * - Awake hours (default 07:00-23:30 Europe/London): triggers preemptive fast-carb rescue (15g, 2-5 min latency)
 *   when BG < 7.5 mmol/L, 5m delta <= -0.9 mmol/L, and net IOB > 4.5 U (capturing real-world 7.33 DoubleDown juice
 *   rescues before crossing < 4.2 mmol/L), plus prompt awake fallback if BG crosses < 4.2 mmol/L.
 * - Sleep hours (23:30-07:00): delegates strictly to nocturnal xDrip < 4.2 mmol/L alarm + 10-30m wake-up latency.
 */
data class AwakeTrendAwareRescuePolicy(
    val awakeStartMinuteLocal: Int = 7 * 60, // 07:00
    val awakeEndMinuteLocal: Int = 23 * 60 + 30, // 23:30
    val awakeTrendBgThresholdMgdl: Double = 7.5 * Constants.MMOLL_TO_MGDL,
    val awakeTrendDelta5mThresholdMgdl: Double = -0.9 * Constants.MMOLL_TO_MGDL,
    val awakeTrendMinNetIobUnits: Double = 4.5,
    val awakeRescueGrams: Double = 15.0,
    val awakeLoggedProbability: Double = 0.75,
    val cooldownSteps: Int = 9,
    val sleepPolicy: SyntheticRescuePolicy = SyntheticRescuePolicy.xdripRealistic()
) : RescuePolicy {
    private fun isAwakeAt(nowMs: Long, stepIdx: Int, timezoneId: String): Boolean {
        val minOfDay = if (nowMs > 0L) {
            val zone = ZoneIdCache.get(timezoneId)
            ZoneIdCache.localSecondsFromMidnight(zone, nowMs) / 60
        } else {
            ((18 * 60 + stepIdx * 5) % 1440 + 1440) % 1440
        }
        return if (awakeStartMinuteLocal <= awakeEndMinuteLocal) {
            minOfDay in awakeStartMinuteLocal until awakeEndMinuteLocal
        } else {
            minOfDay >= awakeStartMinuteLocal || minOfDay < awakeEndMinuteLocal
        }
    }

    override fun maybeSchedule(
        simBgMgdl: Double,
        stepIdx: Int,
        lastRescueScheduledStep: Int,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int,
        delta5mMgdl: Double,
        netIobUnits: Double,
        nowMs: Long,
        timezoneId: String,
        isAwakeOverride: Boolean?
    ): ScheduledRescue? {
        val isAwake = isAwakeOverride ?: isAwakeAt(nowMs, stepIdx, timezoneId)
        if (!isAwake) {
            return sleepPolicy.maybeSchedule(simBgMgdl, stepIdx, lastRescueScheduledStep, seed, outerIdx, innerIdx, nightSlot)
        }
        if (stepIdx - lastRescueScheduledStep < cooldownSteps) return null

        val hitsPreemptivePlunge = simBgMgdl < awakeTrendBgThresholdMgdl &&
            delta5mMgdl <= awakeTrendDelta5mThresholdMgdl &&
            netIobUnits > awakeTrendMinNetIobUnits
        val hitsAwakeLowThreshold = simBgMgdl < sleepPolicy.thresholdMgdl

        if (!hitsPreemptivePlunge && !hitsAwakeLowThreshold) return null

        val uLat = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_AWAKE_RESCUE_LATENCY)
        val latencyMin = 2 + (uLat * 4.0).toInt().coerceIn(0, 3) // 2..5 min awake reaction -> next 5m step
        val uLog = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, CH_AWAKE_RESCUE_LOGGED)
        val grams = if (hitsPreemptivePlunge) {
            awakeRescueGrams
        } else {
            val pOver = if (simBgMgdl < sleepPolicy.deepLowThresholdMgdl) sleepPolicy.deepLowOvertreatProbability else sleepPolicy.overtreatProbability
            if (pOver > 0.0 && Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepIdx, SyntheticRescuePolicy.CH_RESCUE_OVERTREAT) < pOver) {
                sleepPolicy.overtreatGrams
            } else {
                awakeRescueGrams
            }
        }
        return ScheduledRescue(
            triggeredStep = stepIdx,
            deliveryStep = stepIdx + 1,
            grams = grams,
            loggedToController = uLog < awakeLoggedProbability,
            latencyMinutes = latencyMin
        )
    }

    companion object {
        const val CH_AWAKE_RESCUE_LATENCY = 411
        const val CH_AWAKE_RESCUE_LOGGED = 412

        fun default(): AwakeTrendAwareRescuePolicy = AwakeTrendAwareRescuePolicy()
    }
}

/**
 * Exact AndroidAPS 4.0.0 BolusWizard.doCalc simulator (BolusWizard.kt:208-297):
 * Dynamically recomputes wizard boluses under counterfactual active profile %, simulated BG/trend,
 * IsfForCarbs, simulated otherCOB, bolusIOB/basalIOB, and carbErrorSigma-perturbed carbs.
 */
object BolusWizardModel {
    fun computeBolusUnits(
        record: BolusWizardRecord,
        carbsGrams: Double,
        activeIcGramsPerU: Double,
        isfForCarbsMgdlPerU: Double,
        simBgMgdl: Double,
        shortAvgDeltaMgdlPer5m: Double,
        targetLowMgdl: Double,
        targetHighMgdl: Double,
        otherCobGrams: Double,
        bolusIobUnits: Double,
        basalIobUnits: Double,
        superbolusBasal2hUnits: Double = record.superbolusInsulinUnits,
        positiveIobOnly: Boolean = false,
        bolusStep: Double = 0.05,
        maxBolusUnits: Double = 25.0
    ): Double {
        val effIc = activeIcGramsPerU.coerceAtLeast(0.5)
        val effSens = isfForCarbsMgdlPerU.coerceAtLeast(2.0)

        val insulinFromBg = if (record.wasGlucoseUsed && simBgMgdl > 0.0) {
            val bgDiff = when {
                simBgMgdl in targetLowMgdl..targetHighMgdl -> 0.0
                simBgMgdl <= targetLowMgdl -> simBgMgdl - targetLowMgdl
                else -> simBgMgdl - targetHighMgdl
            }
            bgDiff / effSens
        } else 0.0

        val insulinFromTrend = if (record.wasTrendUsed) {
            (shortAvgDeltaMgdlPer5m * 3.0) / effSens
        } else 0.0

        val insulinFromCarbs = if (carbsGrams > 0.0) carbsGrams / effIc else 0.0
        val insulinFromCob = if (record.wasCobUsed && otherCobGrams > 0.0) otherCobGrams / effIc else 0.0

        val usedBolusIob = if (record.wasBolusIobUsed) RoundUtil.roundTo(bolusIobUnits, 0.001) else 0.0
        val usedBasalIob = if (record.wasBasalIobUsed) RoundUtil.roundTo(basalIobUnits, 0.001) else 0.0
        val rawIobSum = usedBolusIob + usedBasalIob
        val iobContribution = if (positiveIobOnly && rawIobSum < 0.0) 0.0 else -rawIobSum

        val superBolus = if (record.wasSuperbolusUsed) superbolusBasal2hUnits else 0.0
        val pct = record.percentageCorrection / 100.0
        val scaledSuggestion = insulinFromBg + insulinFromTrend + insulinFromCarbs + insulinFromCob

        val rawTotal = if (record.unscaledIobMode) {
            scaledSuggestion * pct + iobContribution + record.otherCorrectionUnits + superBolus
        } else {
            (scaledSuggestion + iobContribution + record.otherCorrectionUnits) * pct + superBolus
        }
        if (rawTotal <= 0.0) return 0.0
        return RoundUtil.roundTo(rawTotal.coerceAtMost(maxBolusUnits), bolusStep)
    }
}
