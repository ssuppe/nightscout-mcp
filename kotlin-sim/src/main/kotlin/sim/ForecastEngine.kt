package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.RoundUtil
import app.aaps.core.interfaces.profile.SimProfileUtil
import app.aaps.core.interfaces.utils.fabric.NoopFabricPrivacy
import app.aaps.plugins.aps.openAPSSMB.DetermineBasalSMB
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

// ---------------------------------------------------------------------------
// Serializable JSON contracts (100% generic — no personal data in this engine)
// ---------------------------------------------------------------------------

@Serializable
data class ForecastSgv(val timestampMs: Long, val mgdl: Double)

@Serializable
data class ForecastBolus(val timestampMs: Long, val units: Double, val isSmb: Boolean = false)

@Serializable
data class ForecastTempBasal(val timestampMs: Long, val rateUhr: Double, val durationMin: Int)

@Serializable
data class ForecastCarb(
    val timestampMs: Long,
    val grams: Double,
    val durationMin: Int = 0,
    val speed: String = "mixed"
)

@Serializable
data class ForecastProfileSwitch(
    val timestampMs: Long,
    val percentage: Int,
    val durationMin: Int = 0
)

@Serializable
data class ForecastTempTarget(
    val timestampMs: Long,
    val lowMgdl: Double,
    val highMgdl: Double,
    val durationMin: Int
)

@Serializable
data class ForecastProfileSpec(
    /** 1 constant value or 24 hourly values (0..23 local time). */
    val basalUhr: List<Double>,
    val icGramsPerU: List<Double>,
    val isfMgdlPerU: List<Double>,
    val targetLowMgdl: Double = 99.0,
    val targetHighMgdl: Double = 99.0,
    val diaHours: Double = 9.0,
    val peakMinutes: Int = 75,
    val percentage: Int = 100,
    val timeshiftHours: Int = 0
)

@Serializable
data class ForecastControllerSpec(
    val useDynamicSensitivity: Boolean = true,
    val dynIsfAdjustPercent: Double = 75.0,
    val dynIsfAdjustSensitivity: Boolean = false,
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
    val basalMultiplier: Double = 1.0,
    val profilePercentOverride: Int? = null,
    val automationEventsJson: String = "[]"
)

@Serializable
data class ForecastBodySpec(
    val isfTrueMgdlPerU: Double = 0.0,
    val csfTrueMgdlPerG: Double = 0.0,
    val useNonlinearDynIsf: Boolean = false,
    val sgPerMin: Double = 0.0,
    val driftMgdlPer5m: Double = 0.0,
    val driftFourierCoeffs: List<Double> = emptyList(),
    val residualSdMgdlPer5m: Double = 3.2,
    val residualLag1: Double = 0.35,
    val defaultCarbPeakMin: Double = 45.0,
    val defaultSlowCarbPeakMin: Double = 150.0,
    val defaultSlowCarbShare: Double = 0.35,
    val podWarmupHours: Double = 2.5,
    val podWarmupEfficiency: Double = 0.55,
    val podWarmupDelayMin: Double = 45.0
)

@Serializable
data class ForecastHistorySpec(
    val sgvs: List<ForecastSgv> = emptyList(),
    val boluses: List<ForecastBolus> = emptyList(),
    val tempBasals: List<ForecastTempBasal> = emptyList(),
    val carbs: List<ForecastCarb> = emptyList(),
    val profileSwitches: List<ForecastProfileSwitch> = emptyList(),
    val tempTargets: List<ForecastTempTarget> = emptyList(),
    val tdd24h: Double = 45.0,
    val tdd7d: Double = 45.0,
    val tdd4h: Double = 7.5,
    val tdd8to4h: Double = 7.5,
    val lastPodChangeMs: Long? = null
)

@Serializable
data class PlannedMeal(
    val offsetMin: Int,
    val grams: Double,
    val speed: String = "mixed",
    val durationMin: Int = 0,
    val announced: Boolean = true,
    val slowShareOverride: Double? = null
)

@Serializable
data class PlannedBolus(
    val offsetMin: Int,
    val units: Double,
    val isSmb: Boolean = false
)

@Serializable
data class PlannedActivity(
    val offsetMin: Int,
    val durationMin: Int,
    val kind: String = "walk",
    val isfMultiplier: Double = 2.2,
    val bgDropMgdlPer5m: Double = 0.0,
    val delayedHours: Double = 0.0,
    val delayedIsfMultiplier: Double = 1.0
)

@Serializable
data class PlannedPodChange(
    val offsetMin: Int,
    val profilePercent: Int? = null,
    val durationMin: Int = 0
)

@Serializable
data class PlannedTempTarget(
    val offsetMin: Int,
    val lowMgdl: Double,
    val highMgdl: Double,
    val durationMin: Int
)

@Serializable
data class PlannedProfileSwitch(
    val offsetMin: Int,
    val percentage: Int,
    val durationMin: Int
)

@Serializable
data class PlannedDisableSmb(
    val offsetMin: Int,
    val durationMin: Int
)

@Serializable
data class ForecastScenarioSpec(
    val meals: List<PlannedMeal> = emptyList(),
    val boluses: List<PlannedBolus> = emptyList(),
    val activities: List<PlannedActivity> = emptyList(),
    val podChanges: List<PlannedPodChange> = emptyList(),
    val tempTargets: List<PlannedTempTarget> = emptyList(),
    val profileSwitches: List<PlannedProfileSwitch> = emptyList(),
    val disableSmbWindows: List<PlannedDisableSmb> = emptyList()
)

@Serializable
data class ForecastRequest(
    val startMs: Long,
    val horizonMinutes: Int,
    val timezoneId: String = "Europe/London",
    val nDraws: Int = 100,
    val seed: Long = 20261211L,
    val label: String = "",
    val profile: ForecastProfileSpec,
    val controller: ForecastControllerSpec = ForecastControllerSpec(),
    val body: ForecastBodySpec = ForecastBodySpec(),
    val history: ForecastHistorySpec = ForecastHistorySpec(),
    val scenario: ForecastScenarioSpec = ForecastScenarioSpec(),
    val returnSampleTrajectories: Int = 0
)

@Serializable
data class ForecastStepStats(
    val offsetMin: Int,
    val timestampMs: Long,
    val bgP10Mmol: Double,
    val bgP25Mmol: Double,
    val bgP50Mmol: Double,
    val bgP75Mmol: Double,
    val bgP90Mmol: Double,
    val bgP50Mgdl: Double,
    val iobP50U: Double,
    val cobP50G: Double,
    val basalRateP50Uhr: Double,
    val smbCumulativeP50U: Double
)

@Serializable
data class ForecastSummary(
    val pBelow39Pct: Double,
    val pBelow42Pct: Double,
    val pBelow30Pct: Double,
    val pAbove78Pct: Double,
    val pAbove100Pct: Double,
    val titrP50Pct: Double,
    val tirP50Pct: Double,
    val nadirP10Mmol: Double,
    val nadirP50Mmol: Double,
    val peakP50Mmol: Double,
    val peakP90Mmol: Double,
    val endBgP10Mmol: Double,
    val endBgP50Mmol: Double,
    val endBgP90Mmol: Double,
    val totalInsulinP50U: Double,
    val totalSmbP50U: Double
)

@Serializable
data class ForecastResult(
    val label: String,
    val startMs: Long,
    val horizonMinutes: Int,
    val stepMinutes: Int = 5,
    val nDraws: Int,
    val seed: Long,
    val steps: List<ForecastStepStats>,
    val summary: ForecastSummary,
    val sampleTrajectoriesMmol: List<List<Double>> = emptyList()
)

// ---------------------------------------------------------------------------
// Engine implementation — real AAPS 4.0 DetermineBasalSMB over any horizon
// ---------------------------------------------------------------------------

object ForecastEngine {
    private const val STEP_MS = 300_000L
    private const val STEP_MIN = 5
    private const val MGDL_PER_MMOL = Constants.MMOLL_TO_MGDL // 18.01559
    private const val MIN_BG_MGDL = 39.0
    private const val MAX_BG_MGDL = 400.0

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun runJson(requestJson: String): String {
        val req = json.decodeFromString<ForecastRequest>(requestJson)
        return json.encodeToString(run(req))
    }

    fun runBatchJson(batchJson: String): String {
        val reqs = json.decodeFromString<List<ForecastRequest>>(batchJson)
        val results = runBatch(reqs)
        return json.encodeToString(results)
    }

    fun runBatch(requests: List<ForecastRequest>): List<ForecastResult> {
        if (requests.size <= 1) return requests.map { run(it) }
        return requests.parallelStream().map { run(it) }.toList()
    }

    fun run(req: ForecastRequest): ForecastRequestResultAlias {
        require(req.horizonMinutes > 0) { "horizonMinutes must be > 0" }
        require(req.nDraws > 0) { "nDraws must be > 0" }

        val nSteps = ceil(req.horizonMinutes / STEP_MIN.toDouble()).toInt()
        val nPoints = nSteps + 1
        val baseSchedule = buildBaseSchedule(req.profile, req.controller.basalMultiplier, req.timezoneId)
        val settings = toControllerSettings(req.controller, req.profile)
        val effectiveBody = resolveBody(req.body, req.profile)
        val zone = ZoneIdCache.get(req.timezoneId)

        // Precompute historical carb absorption into the forecast window [0..nSteps)
        val histCarbGramsPerStep = DoubleArray(nSteps)
        for (c in req.history.carbs) {
            addCarbAbsorptionToGrid(
                grid = histCarbGramsPerStep,
                startMs = req.startMs,
                carbMs = c.timestampMs,
                grams = c.grams,
                durationMin = c.durationMin,
                speed = c.speed,
                body = effectiveBody,
                slowShareOverride = null
            )
        }
        // Add planned meals into the plant carb grid
        val plantCarbGramsPerStep = histCarbGramsPerStep.copyOf()
        for (m in req.scenario.meals) {
            addCarbAbsorptionToGrid(
                grid = plantCarbGramsPerStep,
                startMs = req.startMs,
                carbMs = req.startMs + m.offsetMin * 60_000L,
                grams = m.grams,
                durationMin = m.durationMin,
                speed = m.speed,
                body = effectiveBody,
                slowShareOverride = m.slowShareOverride
            )
        }

        // Precompute pod-change timestamps (history + planned)
        val plannedPodMs = req.scenario.podChanges.map { req.startMs + it.offsetMin * 60_000L }.sorted()

        val allBg = Array(req.nDraws) { DoubleArray(nPoints) }
        val allIob = Array(req.nDraws) { DoubleArray(nPoints) }
        val allCob = Array(req.nDraws) { DoubleArray(nPoints) }
        val allBasal = Array(req.nDraws) { DoubleArray(nPoints) }
        val allSmbCum = Array(req.nDraws) { DoubleArray(nPoints) }
        val totalInsulin = DoubleArray(req.nDraws)
        val totalSmb = DoubleArray(req.nDraws)
        val nadirMmol = DoubleArray(req.nDraws)
        val peakMmol = DoubleArray(req.nDraws)
        val titrPct = DoubleArray(req.nDraws)
        val tirPct = DoubleArray(req.nDraws)
        var countBelow39 = 0
        var countBelow42 = 0
        var countBelow30 = 0
        var countAbove78 = 0
        var countAbove100 = 0

        val drawIndices = (0 until req.nDraws).toList()
        val drawResults = if (req.nDraws >= 16) {
            drawIndices.parallelStream().map { drawIdx ->
                runSingleDraw(
                    req = req,
                    drawIdx = drawIdx,
                    nSteps = nSteps,
                    baseSchedule = baseSchedule,
                    settings = settings,
                    body = effectiveBody,
                    zone = zone,
                    plantCarbGramsPerStep = plantCarbGramsPerStep,
                    plannedPodMs = plannedPodMs
                )
            }.toList()
        } else {
            drawIndices.map { drawIdx ->
                runSingleDraw(
                    req = req,
                    drawIdx = drawIdx,
                    nSteps = nSteps,
                    baseSchedule = baseSchedule,
                    settings = settings,
                    body = effectiveBody,
                    zone = zone,
                    plantCarbGramsPerStep = plantCarbGramsPerStep,
                    plannedPodMs = plannedPodMs
                )
            }
        }

        for (d in 0 until req.nDraws) {
            val res = drawResults[d]
            allBg[d] = res.bgMgdl
            allIob[d] = res.iobU
            allCob[d] = res.cobG
            allBasal[d] = res.basalUhr
            allSmbCum[d] = res.smbCumU
            totalInsulin[d] = res.totalInsulinU
            totalSmb[d] = res.totalSmbU

            var minMg = Double.POSITIVE_INFINITY
            var maxMg = Double.NEGATIVE_INFINITY
            var inTitr = 0
            var inTir = 0
            for (s in 1 until nPoints) {
                val v = res.bgMgdl[s]
                if (v < minMg) minMg = v
                if (v > maxMg) maxMg = v
                if (v in (3.9 * MGDL_PER_MMOL)..(7.8 * MGDL_PER_MMOL)) inTitr++
                if (v in (3.9 * MGDL_PER_MMOL)..(10.0 * MGDL_PER_MMOL)) inTir++
            }
            nadirMmol[d] = minMg / MGDL_PER_MMOL
            peakMmol[d] = maxMg / MGDL_PER_MMOL
            titrPct[d] = 100.0 * inTitr / nSteps
            tirPct[d] = 100.0 * inTir / nSteps
            if (minMg < 3.9 * MGDL_PER_MMOL) countBelow39++
            if (minMg < 4.2 * MGDL_PER_MMOL) countBelow42++
            if (minMg < 3.0 * MGDL_PER_MMOL) countBelow30++
            if (maxMg > 7.8 * MGDL_PER_MMOL) countAbove78++
            if (maxMg > 10.0 * MGDL_PER_MMOL) countAbove100++
        }

        val col = DoubleArray(req.nDraws)
        val steps = (0 until nPoints).map { s ->
            for (d in 0 until req.nDraws) col[d] = allBg[d][s] / MGDL_PER_MMOL
            val p10 = percentile(col, 0.10)
            val p25 = percentile(col, 0.25)
            val p50 = percentile(col, 0.50)
            val p75 = percentile(col, 0.75)
            val p90 = percentile(col, 0.90)

            for (d in 0 until req.nDraws) col[d] = allIob[d][s]
            val iob50 = percentile(col, 0.50)
            for (d in 0 until req.nDraws) col[d] = allCob[d][s]
            val cob50 = percentile(col, 0.50)
            for (d in 0 until req.nDraws) col[d] = allBasal[d][s]
            val basal50 = percentile(col, 0.50)
            for (d in 0 until req.nDraws) col[d] = allSmbCum[d][s]
            val smb50 = percentile(col, 0.50)

            ForecastStepStats(
                offsetMin = s * STEP_MIN,
                timestampMs = req.startMs + s * STEP_MS,
                bgP10Mmol = round2(p10),
                bgP25Mmol = round2(p25),
                bgP50Mmol = round2(p50),
                bgP75Mmol = round2(p75),
                bgP90Mmol = round2(p90),
                bgP50Mgdl = round2(p50 * MGDL_PER_MMOL),
                iobP50U = round2(iob50),
                cobP50G = round2(cob50),
                basalRateP50Uhr = round2(basal50),
                smbCumulativeP50U = round2(smb50)
            )
        }

        val endBgMmol = DoubleArray(req.nDraws) { d -> allBg[d][nSteps] / MGDL_PER_MMOL }
        val summary = ForecastSummary(
            pBelow39Pct = round1(100.0 * countBelow39 / req.nDraws),
            pBelow42Pct = round1(100.0 * countBelow42 / req.nDraws),
            pBelow30Pct = round1(100.0 * countBelow30 / req.nDraws),
            pAbove78Pct = round1(100.0 * countAbove78 / req.nDraws),
            pAbove100Pct = round1(100.0 * countAbove100 / req.nDraws),
            titrP50Pct = round1(percentile(titrPct, 0.50)),
            tirP50Pct = round1(percentile(tirPct, 0.50)),
            nadirP10Mmol = round2(percentile(nadirMmol, 0.10)),
            nadirP50Mmol = round2(percentile(nadirMmol, 0.50)),
            peakP50Mmol = round2(percentile(peakMmol, 0.50)),
            peakP90Mmol = round2(percentile(peakMmol, 0.90)),
            endBgP10Mmol = round2(percentile(endBgMmol, 0.10)),
            endBgP50Mmol = round2(percentile(endBgMmol, 0.50)),
            endBgP90Mmol = round2(percentile(endBgMmol, 0.90)),
            totalInsulinP50U = round2(percentile(totalInsulin, 0.50)),
            totalSmbP50U = round2(percentile(totalSmb, 0.50))
        )

        val sampleCount = req.returnSampleTrajectories.coerceIn(0, req.nDraws)
        val samples = (0 until sampleCount).map { d ->
            allBg[d].map { round2(it / MGDL_PER_MMOL) }
        }

        return ForecastResult(
            label = req.label,
            startMs = req.startMs,
            horizonMinutes = nSteps * STEP_MIN,
            stepMinutes = STEP_MIN,
            nDraws = req.nDraws,
            seed = req.seed,
            steps = steps,
            summary = summary,
            sampleTrajectoriesMmol = samples
        )
    }

    private data class SingleDrawResult(
        val bgMgdl: DoubleArray,
        val iobU: DoubleArray,
        val cobG: DoubleArray,
        val basalUhr: DoubleArray,
        val smbCumU: DoubleArray,
        val totalInsulinU: Double,
        val totalSmbU: Double
    )

    private data class PlantInsulinEvent(val deliveryMs: Long, val netUnits: Double)

    private fun runSingleDraw(
        req: ForecastRequest,
        drawIdx: Int,
        nSteps: Int,
        baseSchedule: BaseProfileSchedule,
        settings: ControllerSettings,
        body: ForecastBodySpec,
        zone: java.time.ZoneId,
        plantCarbGramsPerStep: DoubleArray,
        plannedPodMs: List<Long>
    ): SingleDrawResult {
        val determineBasal = DetermineBasalSMB(SimProfileUtil(useMmol = true), NoopFabricPrivacy)
        val startMs = req.startMs
        val nPoints = nSteps + 1

        // Seed mutable timelines from history (up to startMs)
        val simSgvs = req.history.sgvs
            .filter { it.timestampMs <= startMs && it.mgdl > 0.0 }
            .sortedBy { it.timestampMs }
            .map { SgvSample(it.timestampMs, it.mgdl) }
            .toMutableList()
        if (simSgvs.isEmpty()) {
            simSgvs.add(SgvSample(startMs - STEP_MS, 108.0))
            simSgvs.add(SgvSample(startMs, 108.0))
        } else {
            val latest = simSgvs.last()
            if (startMs - latest.timestampMs > 9 * 3_600_000L) {
                simSgvs.add(SgvSample(startMs - STEP_MS, latest.mgdl))
                simSgvs.add(SgvSample(startMs, latest.mgdl))
            } else if (simSgvs.size == 1) {
                simSgvs.add(0, SgvSample(latest.timestampMs - STEP_MS, latest.mgdl))
            }
        }
        val bg0 = simSgvs.last().mgdl

        val simBoluses = req.history.boluses
            .filter { it.timestampMs <= startMs && it.units > 0.0 }
            .sortedBy { it.timestampMs }
            .map { BolusSample(it.timestampMs, it.units, it.isSmb) }
            .toMutableList()

        val simTempBasals = req.history.tempBasals
            .filter { it.timestampMs <= startMs }
            .sortedBy { it.timestampMs }
            .map { RawTempBasalRecord(it.timestampMs, it.rateUhr, it.durationMin * 60_000L, it.durationMin) }
            .toMutableList()

        val simCarbs = ArrayList<CarbSample>()
        for (c in req.history.carbs.filter { it.timestampMs <= startMs && it.grams > 0.0 }) {
            appendControllerCarbs(simCarbs, c.timestampMs, c.grams, c.durationMin)
        }
        simCarbs.sortBy { it.timestampMs }

        val simProfileSwitches = ArrayList<ProfileSwitchEvent>()
        val basePct = req.controller.profilePercentOverride ?: req.profile.percentage
        simProfileSwitches.add(
            ProfileSwitchEvent(
                timestampMs = startMs - 48 * 3_600_000L,
                baseSchedule = baseSchedule,
                percentage = basePct,
                causalDurationMs = 0L,
                timeshiftHours = req.profile.timeshiftHours
            )
        )
        for (ps in req.history.profileSwitches.filter { it.timestampMs <= startMs }.sortedBy { it.timestampMs }) {
            simProfileSwitches.add(
                ProfileSwitchEvent(
                    timestampMs = ps.timestampMs,
                    baseSchedule = baseSchedule,
                    percentage = ps.percentage,
                    causalDurationMs = ps.durationMin * 60_000L,
                    timeshiftHours = req.profile.timeshiftHours
                )
            )
        }

        val simTempTargets = req.history.tempTargets
            .filter { it.timestampMs <= startMs }
            .sortedBy { it.timestampMs }
            .map { TempTargetEvent(it.timestampMs, it.durationMin * 60_000L, it.lowMgdl, it.highMgdl) }
            .toMutableList()

        // Plant net-insulin events (boluses + temp-basal delta vs scheduled basal)
        val plantInsulin = ArrayList<PlantInsulinEvent>(256)
        val initialProfileTimeline = ProfileTimeline(simProfileSwitches)
        val diaMs = (req.profile.diaHours * 3_600_000.0).toLong()
        for (b in simBoluses) {
            if (b.timestampMs >= startMs - diaMs) {
                addPodAwarePlantInsulin(
                    plantInsulin, b.timestampMs, b.units, req.history.lastPodChangeMs, plannedPodMs, body
                )
            }
        }
        // Historical net basal increments over last DIA (relative to unscaled equilibrium basal)
        val histStartMs = startMs - diaMs
        var tbCursor = histStartMs
        while (tbCursor < startMs) {
            val prof = initialProfileTimeline.resolveAt(tbCursor)
            val scaledBase = prof?.currentBasalUhr ?: req.profile.basalUhr.first()
            val tbSnap = CausalTempBasalResolver.resolveAt(simTempBasals, scaledBase, tbCursor)
            val actualRate = if (tbSnap.isActive) tbSnap.rateUhr else scaledBase
            val unscaledHistBasal = baseSchedule.basalBlocks.let { blocks ->
                val sec = ZoneIdCache.localSecondsFromMidnight(zone, tbCursor)
                var chosen = blocks.first().value
                for (b in blocks) if (b.timeAsSeconds <= sec) chosen = b.value else break
                chosen
            }
            val netUnits = (actualRate - unscaledHistBasal) * (STEP_MIN / 60.0)
            if (kotlin.math.abs(netUnits) > 1e-5) {
                addPodAwarePlantInsulin(
                    plantInsulin, tbCursor, netUnits, req.history.lastPodChangeMs, plannedPodMs, body
                )
            }
            tbCursor += STEP_MS
        }

        val bgArr = DoubleArray(nPoints)
        val iobArrOut = DoubleArray(nPoints)
        val cobArrOut = DoubleArray(nPoints)
        val basalArrOut = DoubleArray(nPoints)
        val smbCumOut = DoubleArray(nPoints)
        bgArr[0] = bg0

        var totalIns = 0.0
        var totalSmb = 0.0
        var prevNoise = 0.0
        val lag1 = body.residualLag1.coerceIn(0.0, 0.95)
        val innovSd = body.residualSdMgdlPer5m * kotlin.math.sqrt(max(0.0, 1.0 - lag1 * lag1))

        val pastIobCache = HashMap<Long, app.aaps.core.interfaces.aps.IobTotal>()
        val pastIsfCache = HashMap<Long, Double>()
        val pastProfileCache = HashMap<Long, EffectiveProfileAtTime>()
        val simSensHistory = ArrayList<LoopSensSample>(nSteps + 4)
        val liveIsfLookup = IsfForCarbsLookup(simSensHistory, liveSortedList = true)

        fun enactTempBasal(nowMs: Long, rateUhr: Double, durationMin: Int) {
            val qRate = ClosedLoopSimulator.quantizeTempBasalRate(rateUhr)
            if (simTempBasals.isNotEmpty()) {
                val last = simTempBasals.last()
                if (last.startMs < nowMs && last.startMs + last.storedDurationMs > nowMs) {
                    simTempBasals[simTempBasals.lastIndex] = last.copy(storedDurationMs = nowMs - last.startMs)
                }
            }
            if (durationMin > 0) {
                simTempBasals.add(RawTempBasalRecord(nowMs, qRate, durationMin * 60_000L, durationMin))
            }
        }

        for (s in 0 until nSteps) {
            val nowMs = startMs + s * STEP_MS
            val offsetMin = s * STEP_MIN

            // 1. Apply planned events at this 5-min step
            for (pc in req.scenario.podChanges) {
                if (pc.offsetMin in offsetMin until (offsetMin + STEP_MIN)) {
                    if (pc.profilePercent != null && pc.durationMin > 0) {
                        simProfileSwitches.add(
                            ProfileSwitchEvent(
                                timestampMs = nowMs,
                                baseSchedule = baseSchedule,
                                percentage = pc.profilePercent,
                                causalDurationMs = pc.durationMin * 60_000L,
                                timeshiftHours = req.profile.timeshiftHours
                            )
                        )
                    }
                }
            }
            for (ps in req.scenario.profileSwitches) {
                if (ps.offsetMin in offsetMin until (offsetMin + STEP_MIN)) {
                    simProfileSwitches.add(
                        ProfileSwitchEvent(
                            timestampMs = nowMs,
                            baseSchedule = baseSchedule,
                            percentage = ps.percentage,
                            causalDurationMs = ps.durationMin * 60_000L,
                            timeshiftHours = req.profile.timeshiftHours
                        )
                    )
                }
            }
            for (tt in req.scenario.tempTargets) {
                if (tt.offsetMin in offsetMin until (offsetMin + STEP_MIN)) {
                    simTempTargets.add(
                        TempTargetEvent(nowMs, tt.durationMin * 60_000L, tt.lowMgdl, tt.highMgdl)
                    )
                }
            }
            for (m in req.scenario.meals) {
                if (m.announced && m.offsetMin in offsetMin until (offsetMin + STEP_MIN)) {
                    appendControllerCarbs(simCarbs, nowMs, m.grams, m.durationMin)
                }
            }
            for (b in req.scenario.boluses) {
                if (b.offsetMin in offsetMin until (offsetMin + STEP_MIN) && b.units > 0.0) {
                    simBoluses.add(BolusSample(nowMs, b.units, b.isSmb))
                    addPodAwarePlantInsulin(
                        plantInsulin, nowMs, b.units, req.history.lastPodChangeMs, plannedPodMs, body
                    )
                    totalIns += b.units
                }
            }

            // 2. Run real AAPS 4.0 DetermineBasalSMB
            val profileTimeline = ProfileTimeline(simProfileSwitches)
            val ttTimeline = TempTargetTimeline(simTempTargets)
            val profile = profileTimeline.resolveAt(nowMs)!!
            val pumpBaseBasal = RoundUtil.roundTo(profile.currentBasalUhr, 0.05)
            val pumpMaxDailyBasal = RoundUtil.roundTo(profile.maxDailyBasalUhr, 0.05)
            val activeTt = ttTimeline.resolveAt(nowMs)
            val isTempTarget = activeTt != null
            val minBg = activeTt?.lowMgdl ?: RoundUtil.roundTo(profile.targetLowMgdl, 0.1)
            val maxBg = activeTt?.highMgdl ?: RoundUtil.roundTo(profile.targetHighMgdl, 0.1)
            val targetBg = activeTt?.midMgdl ?: profile.targetMidMgdl

            val cutoff10h = nowMs - 10 * 3_600_000L
            val recentSgvsNewestFirst = ArrayList<SgvSample>(130)
            for (k in simSgvs.size - 1 downTo 0) {
                val sgv = simSgvs[k]
                if (sgv.timestampMs > nowMs) continue
                if (sgv.timestampMs < cutoff10h) break
                recentSgvsNewestFirst.add(sgv)
            }
            val buckets = Oref1CobReconstructor.buildBucketsNewestFirst(recentSgvsNewestFirst, maxHoursBack = 10.0)
            val gs = Oref1CobReconstructor.computeGlucoseStatus(buckets)!!

            val tbSnapBefore = CausalTempBasalResolver.resolveAt(simTempBasals, pumpBaseBasal, nowMs)
            val currentTemp = CurrentTemp(
                duration = if (tbSnapBefore.isActive) round(tbSnapBefore.remainingMinutes).toInt().coerceAtLeast(0) else 0,
                rate = if (tbSnapBefore.isActive) tbSnapBefore.rateUhr else 0.0,
                minutesrunning = if (tbSnapBefore.isActive) tbSnapBefore.runningMinutes else null
            )

            val weightedTdd = DynIsfMath.weightedTdd(
                req.history.tdd4h,
                req.history.tdd8to4h,
                req.history.tdd24h,
                req.history.tdd7d,
                settings.dynIsfAdjustPercent,
                profile.percentage
            )
            val varSens = if (settings.useDynamicSensitivity && weightedTdd > 0.0 && gs.glucose > 0.0) {
                DynIsfMath.variableIsfRoundedMgdl(weightedTdd, gs.glucose, profile.peakMinutes)
            } else 0.0
            val effectiveDynIsf = settings.useDynamicSensitivity && weightedTdd > 0.0 && varSens > 0.0

            val autosens = if (effectiveDynIsf) {
                DynIsfSensitivityRatio.computeRatio(
                    adjustSensitivity = settings.dynIsfAdjustSensitivity,
                    tddLast24h = req.history.tdd24h,
                    tdd7d = req.history.tdd7d,
                    tddLast24hCarbs = 150.0,
                    tdd7dCarbs = 150.0,
                    all7DaysHaveCarbs = true
                )
            } else AutosensResult(ratio = 1.0)

            val effMaxBasal = SafetyBasalConstraint.maxBasalAllowed(
                maxBasalPref = settings.maxBasal,
                pumpCurrentBasalUhr = pumpBaseBasal,
                pumpMaxDailyBasalUhr = pumpMaxDailyBasal,
                currentBasalMultiplier = settings.currentBasalSafetyMultiplier,
                maxDailyMultiplier = settings.maxDailySafetyMultiplier,
                pumpTempAbsoluteStep = 0.05
            )

            val mealData = Oref1CobReconstructor.computeMealData(
                nowMs = nowMs,
                sgvsNewestFirst = recentSgvsNewestFirst,
                boluses = simBoluses,
                tempBasals = simTempBasals,
                carbs = simCarbs,
                profileTimeline = profileTimeline,
                isfForCarbs = liveIsfLookup,
                min5mCarbImpact = settings.min5mCarbImpactSmb,
                absorptionCutoffHours = settings.absorptionCutoff,
                pastIobCache = pastIobCache,
                autosensCalcTimeMs = nowMs + 1L,
                pastIsfCache = pastIsfCache,
                precomputedBucketsNewestFirst = buckets,
                pastProfileCache = pastProfileCache
            )

            val iobArr = IobHistoryMath.calculateSmbIobArray(
                nowMs = nowMs,
                boluses = simBoluses,
                tempBasals = simTempBasals,
                profileTimeline = profileTimeline,
                sensitivityRatio = autosens.ratio,
                exerciseMode = false,
                halfBasalExerciseTarget = 160,
                isTempTarget = isTempTarget,
                effectiveTargetMgdl = targetBg,
                bolusSnoozeDivisor = settings.bolusSnoozeDiaDivisor
            )

            val smbBlockedByWindow = req.scenario.disableSmbWindows.any {
                offsetMin >= it.offsetMin && offsetMin < it.offsetMin + it.durationMin
            }
            val smbAllowed = settings.useSmb && !smbBlockedByWindow
            val oapsProfile = OapsProfile(
                max_iob = settings.maxIobSmb,
                max_daily_basal = pumpMaxDailyBasal,
                max_basal = effMaxBasal,
                min_bg = minBg,
                max_bg = maxBg,
                target_bg = targetBg,
                carb_ratio = profile.icGramsPerU,
                sens = profile.isfMgdl,
                max_daily_safety_multiplier = settings.maxDailySafetyMultiplier,
                current_basal_safety_multiplier = settings.currentBasalSafetyMultiplier,
                sensitivity_raises_target = settings.sensitivityRaisesTarget,
                skip_neutral_temps = false,
                enableUAM = settings.useUam,
                SMBInterval = settings.smbIntervalMinutes,
                enableSMB_with_COB = smbAllowed && settings.enableSmbWithCob,
                enableSMB_with_temptarget = smbAllowed && settings.enableSmbWithTempTarget,
                allowSMB_with_high_temptarget = smbAllowed && settings.enableSmbWithHighTempTarget,
                enableSMB_always = smbAllowed && settings.enableSmbAlways,
                enableSMB_after_carbs = smbAllowed && settings.enableSmbAfterCarbs,
                maxSMBBasalMinutes = settings.smbMaxMinutes,
                maxUAMSMBBasalMinutes = settings.uamSmbMaxMinutes,
                bolus_increment = 0.05,
                carbsReqThreshold = settings.carbsReqThreshold,
                current_basal = pumpBaseBasal,
                temptargetSet = isTempTarget,
                out_units = "mmol/L",
                lgsThreshold = 67,
                variable_sens = varSens,
                insulinDivisor = DynIsfMath.insulinDivisor(profile.peakMinutes),
                TDD = weightedTdd
            )

            val rt = determineBasal.determine_basal(
                glucose_status = gs,
                currenttemp = currentTemp,
                iob_data_array = iobArr,
                profile = oapsProfile,
                autosens_data = autosens,
                meal_data = mealData,
                microBolusAllowed = smbAllowed,
                currentTime = nowMs,
                flatBGsDetected = false,
                dynIsfMode = effectiveDynIsf
            )

            if (varSens > 0.0 && rt.eventualBG != null) {
                simSensHistory.add(LoopSensSample(nowMs, varSens))
            }

            val cmdRate = rt.rate
            val cmdDur = rt.duration
            if (cmdRate != null && cmdDur != null) {
                enactTempBasal(nowMs, cmdRate.coerceIn(0.0, effMaxBasal), cmdDur)
            }
            val cmdSmb = rt.units ?: 0.0
            if (smbAllowed && cmdSmb >= 0.05) {
                val smbU = RoundUtil.roundTo(cmdSmb, 0.05)
                simBoluses.add(BolusSample(nowMs, smbU, isSmb = true))
                addPodAwarePlantInsulin(
                    plantInsulin, nowMs, smbU, req.history.lastPodChangeMs, plannedPodMs, body
                )
                totalSmb += smbU
                totalIns += smbU
            }

            // Enact basal delivery for this 5m step
            val tbSnapAfter = CausalTempBasalResolver.resolveAt(simTempBasals, pumpBaseBasal, nowMs)
            val actualBasalUhr = if (tbSnapAfter.isActive) tbSnapAfter.rateUhr else pumpBaseBasal
            val stepBasalU = actualBasalUhr * (STEP_MIN / 60.0)
            totalIns += stepBasalU
            val unscaledBaseBasal = baseSchedule.basalBlocks.let { blocks ->
                val sec = ZoneIdCache.localSecondsFromMidnight(zone, nowMs)
                var chosen = blocks.first().value
                for (b in blocks) if (b.timeAsSeconds <= sec) chosen = b.value else break
                chosen
            }
            val netBasalU = (actualBasalUhr - unscaledBaseBasal) * (STEP_MIN / 60.0)
            if (kotlin.math.abs(netBasalU) > 1e-5) {
                addPodAwarePlantInsulin(
                    plantInsulin, nowMs, netBasalU, req.history.lastPodChangeMs, plannedPodMs, body
                )
            }

            iobArrOut[s] = iobArr[0].iob
            cobArrOut[s] = mealData.mealCOB
            basalArrOut[s] = actualBasalUhr
            smbCumOut[s] = totalSmb

            // 3. Advance physiological plant by 5 minutes
            val nextMs = nowMs + STEP_MS
            var netInsAbsorbed5m = 0.0
            for (ev in plantInsulin) {
                val ageEndMin = (nextMs - ev.deliveryMs) / 60_000.0
                if (ageEndMin <= 0.0 || ageEndMin > req.profile.diaHours * 60.0 + STEP_MIN) continue
                val ageStartMin = max(0.0, ageEndMin - STEP_MIN)
                val iobStart = if (ageStartMin == 0.0) ev.netUnits else InsulinCurve.calc(
                    ev.netUnits, ageStartMin, req.profile.peakMinutes, req.profile.diaHours
                ).iob
                val iobEnd = InsulinCurve.calc(
                    ev.netUnits, ageEndMin, req.profile.peakMinutes, req.profile.diaHours
                ).iob
                netInsAbsorbed5m += (iobStart - iobEnd)
            }

            val curBg = bgArr[s]
            var effIsf = body.isfTrueMgdlPerU
            if (body.useNonlinearDynIsf) {
                val lnRef = ln(110.0 / 55.0 + 1.0)
                effIsf *= lnRef / ln(max(50.0, curBg) / 55.0 + 1.0)
            }

            // Exercise multiplier + direct glucose pull
            var actIsfMult = 1.0
            var actDirectDrop = 0.0
            for (act in req.scenario.activities) {
                if (offsetMin >= act.offsetMin && offsetMin < act.offsetMin + act.durationMin) {
                    actIsfMult *= act.isfMultiplier
                    actDirectDrop += act.bgDropMgdlPer5m
                } else if (
                    act.delayedHours > 0.0 &&
                    offsetMin >= act.offsetMin + act.durationMin &&
                    offsetMin < act.offsetMin + act.durationMin + (act.delayedHours * 60.0).toInt()
                ) {
                    actIsfMult *= act.delayedIsfMultiplier
                }
            }

            val todHour = ZoneIdCache.localSecondsFromMidnight(zone, nowMs) / 3600.0
            val drift = drift5m(body, todHour)
            val z = Philox32.standardNormal(req.seed, 0, drawIdx, 0, s, 17)
            val noise = lag1 * prevNoise + innovSd * z
            prevNoise = noise

            val deltaMgdl =
                -body.sgPerMin * (curBg - 108.0) * STEP_MIN -
                    (effIsf * actIsfMult) * netInsAbsorbed5m +
                    body.csfTrueMgdlPerG * plantCarbGramsPerStep[s] -
                    actDirectDrop +
                    drift +
                    noise

            val nextBg = (curBg + deltaMgdl).coerceIn(MIN_BG_MGDL, MAX_BG_MGDL)
            bgArr[s + 1] = nextBg
            simSgvs.add(SgvSample(nextMs, nextBg))
        }

        // Fill final-point telemetry
        iobArrOut[nSteps] = iobArrOut[nSteps - 1]
        cobArrOut[nSteps] = cobArrOut[nSteps - 1]
        basalArrOut[nSteps] = basalArrOut[nSteps - 1]
        smbCumOut[nSteps] = totalSmb

        return SingleDrawResult(
            bgMgdl = bgArr,
            iobU = iobArrOut,
            cobG = cobArrOut,
            basalUhr = basalArrOut,
            smbCumU = smbCumOut,
            totalInsulinU = totalIns,
            totalSmbU = totalSmb
        )
    }

    // -----------------------------------------------------------------------
    // Helpers: pod depot, carb kernels, profile builders, percentiles
    // -----------------------------------------------------------------------

    private fun addPodAwarePlantInsulin(
        events: MutableList<PlantInsulinEvent>,
        deliveryMs: Long,
        netUnits: Double,
        histPodChangeMs: Long?,
        plannedPodMs: List<Long>,
        body: ForecastBodySpec
    ) {
        if (netUnits <= 0.0 || body.podWarmupHours <= 0.0 || body.podWarmupEfficiency >= 0.999) {
            events.add(PlantInsulinEvent(deliveryMs, netUnits))
            return
        }
        var latestPodMs: Long? = if (histPodChangeMs != null && histPodChangeMs <= deliveryMs) histPodChangeMs else null
        for (pMs in plannedPodMs) {
            if (pMs <= deliveryMs && (latestPodMs == null || pMs > latestPodMs)) {
                latestPodMs = pMs
            }
        }
        if (latestPodMs == null) {
            events.add(PlantInsulinEvent(deliveryMs, netUnits))
            return
        }
        val podAgeHours = (deliveryMs - latestPodMs) / 3_600_000.0
        if (podAgeHours >= body.podWarmupHours) {
            events.add(PlantInsulinEvent(deliveryMs, netUnits))
            return
        }
        val frac = (podAgeHours / body.podWarmupHours).coerceIn(0.0, 1.0)
        val eff = body.podWarmupEfficiency + (1.0 - body.podWarmupEfficiency) * frac
        // Mass-conserving 2-compartment cannula depot: delayed portion washes out later
        events.add(PlantInsulinEvent(deliveryMs, netUnits * eff))
        val delayed = netUnits * (1.0 - eff)
        if (delayed > 1e-5) {
            val delayMs = (body.podWarmupDelayMin * 60_000.0).toLong()
            events.add(PlantInsulinEvent(deliveryMs + delayMs, delayed))
        }
    }

    private fun addCarbAbsorptionToGrid(
        grid: DoubleArray,
        startMs: Long,
        carbMs: Long,
        grams: Double,
        durationMin: Int,
        speed: String,
        body: ForecastBodySpec,
        slowShareOverride: Double?
    ) {
        if (grams <= 0.0) return
        val chunks = if (durationMin >= STEP_MIN) (durationMin / STEP_MIN).coerceAtLeast(1) else 1
        val chunkGrams = grams / chunks
        for (c in 0 until chunks) {
            val t0Ms = carbMs + c * STEP_MS
            addSingleCarbPacket(grid, startMs, t0Ms, chunkGrams, speed, body, slowShareOverride)
        }
    }

    private fun addSingleCarbPacket(
        grid: DoubleArray,
        startMs: Long,
        packetMs: Long,
        grams: Double,
        speed: String,
        body: ForecastBodySpec,
        slowShareOverride: Double?
    ) {
        val slowShare = (slowShareOverride ?: body.defaultSlowCarbShare).coerceIn(0.0, 1.0)
        // Each component: (weight, delayMin, peakMin)
        val components: List<Triple<Double, Double, Double>> = when (speed.lowercase()) {
            "fast" -> listOf(Triple(1.0, 0.0, body.defaultCarbPeakMin))
            "slow" -> listOf(
                Triple(0.20, 0.0, body.defaultCarbPeakMin * 1.4),
                Triple(0.80, 15.0, body.defaultSlowCarbPeakMin * 1.15)
            )
            "two_wave", "two-wave", "bimodal" -> listOf(
                Triple(0.45, 0.0, 50.0),
                Triple(0.55, 105.0, 65.0)
            )
            else -> listOf( // "mixed"
                Triple(1.0 - slowShare, 0.0, body.defaultCarbPeakMin),
                Triple(slowShare, 10.0, body.defaultSlowCarbPeakMin)
            )
        }
        for ((weight, delayMin, peakMin) in components) {
            if (weight <= 0.0) continue
            val tau = max(10.0, peakMin)
            // Analytic CDF of Gamma(k=2, scale=tau): F(t) = 1 - (1 + t/tau)*exp(-t/tau)
            for (s in grid.indices) {
                val tStart = (startMs + s * STEP_MS - packetMs) / 60_000.0 - delayMin
                val tEnd = tStart + STEP_MIN
                if (tEnd <= 0.0 || tStart > 720.0) continue
                val a = max(0.0, tStart)
                val b = max(0.0, tEnd)
                val fa = 1.0 - (1.0 + a / tau) * exp(-a / tau)
                val fb = 1.0 - (1.0 + b / tau) * exp(-b / tau)
                grid[s] += grams * weight * max(0.0, fb - fa)
            }
        }
    }

    private fun appendControllerCarbs(
        simCarbs: MutableList<CarbSample>,
        timestampMs: Long,
        grams: Double,
        durationMin: Int
    ) {
        if (durationMin >= STEP_MIN) {
            val chunks = (durationMin / STEP_MIN).coerceAtLeast(1)
            val perChunk = grams / chunks
            for (i in 0 until chunks) {
                simCarbs.add(CarbSample(timestampMs + i * STEP_MS, perChunk))
            }
        } else {
            simCarbs.add(CarbSample(timestampMs, grams))
        }
    }

    private fun buildBaseSchedule(
        spec: ForecastProfileSpec,
        basalMultiplier: Double,
        timezoneId: String
    ): BaseProfileSchedule {
        fun toBlocks(values: List<Double>, mult: Double = 1.0): List<TimedBlock> {
            require(values.isNotEmpty()) { "Profile array must not be empty" }
            if (values.size == 1) return listOf(TimedBlock(0, values[0] * mult))
            return values.mapIndexed { h, v -> TimedBlock(h * 3600, v * mult) }
        }
        return BaseProfileSchedule(
            name = "ForecastProfile",
            isMmol = false,
            timezoneId = timezoneId,
            diaHours = spec.diaHours,
            peakMinutes = spec.peakMinutes,
            basalBlocks = toBlocks(spec.basalUhr, basalMultiplier),
            isfBlocks = toBlocks(spec.isfMgdlPerU),
            icBlocks = toBlocks(spec.icGramsPerU),
            targetBlocks = listOf(TimedTargetBlock(0, spec.targetLowMgdl, spec.targetHighMgdl))
        )
    }

    private fun toControllerSettings(
        ctrl: ForecastControllerSpec,
        profile: ForecastProfileSpec
    ): ControllerSettings = ControllerSettings(
        insulinPeakMinutes = profile.peakMinutes,
        insulinDiaHours = profile.diaHours,
        useDynamicSensitivity = ctrl.useDynamicSensitivity,
        dynIsfAdjustPercent = ctrl.dynIsfAdjustPercent,
        dynIsfAdjustSensitivity = ctrl.dynIsfAdjustSensitivity,
        useSmb = ctrl.useSmb,
        useUam = ctrl.useUam,
        enableSmbAlways = ctrl.enableSmbAlways,
        enableSmbWithCob = ctrl.enableSmbWithCob,
        enableSmbAfterCarbs = ctrl.enableSmbAfterCarbs,
        enableSmbWithTempTarget = ctrl.enableSmbWithTempTarget,
        enableSmbWithHighTempTarget = ctrl.enableSmbWithHighTempTarget,
        sensitivityRaisesTarget = ctrl.sensitivityRaisesTarget,
        maxBasal = ctrl.maxBasal,
        maxIobSmb = ctrl.maxIobSmb,
        maxDailySafetyMultiplier = ctrl.maxDailySafetyMultiplier,
        currentBasalSafetyMultiplier = ctrl.currentBasalSafetyMultiplier,
        min5mCarbImpactSmb = ctrl.min5mCarbImpactSmb,
        absorptionCutoff = ctrl.absorptionCutoff,
        smbIntervalMinutes = ctrl.smbIntervalMinutes,
        smbMaxMinutes = ctrl.smbMaxMinutes,
        uamSmbMaxMinutes = ctrl.uamSmbMaxMinutes,
        carbsReqThreshold = ctrl.carbsReqThreshold,
        bolusSnoozeDiaDivisor = ctrl.bolusSnoozeDiaDivisor,
        automationEventsJson = ctrl.automationEventsJson
    )

    private fun resolveBody(body: ForecastBodySpec, profile: ForecastProfileSpec): ForecastBodySpec {
        val isf = if (body.isfTrueMgdlPerU > 0.0) body.isfTrueMgdlPerU else profile.isfMgdlPerU.first()
        val ic = profile.icGramsPerU.first().coerceAtLeast(1.0)
        val csf = if (body.csfTrueMgdlPerG > 0.0) body.csfTrueMgdlPerG else isf / ic
        return body.copy(isfTrueMgdlPerU = isf, csfTrueMgdlPerG = csf)
    }

    private fun drift5m(body: ForecastBodySpec, todHour: Double): Double {
        val c = body.driftFourierCoeffs
        if (c.size >= 7) {
            val w = 2.0 * PI * (todHour / 24.0)
            return body.driftMgdlPer5m +
                c[0] +
                c[1] * cos(w) + c[2] * sin(w) +
                c[3] * cos(2.0 * w) + c[4] * sin(2.0 * w) +
                c[5] * cos(3.0 * w) + c[6] * sin(3.0 * w)
        }
        return body.driftMgdlPer5m
    }

    private fun percentile(values: DoubleArray, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.copyOf()
        sorted.sort()
        val pos = q.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = min(sorted.size - 1, lo + 1)
        val frac = pos - lo
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
    }

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0
    private fun round2(v: Double): Double = round(v * 100.0) / 100.0
}

typealias ForecastRequestResultAlias = ForecastResult
