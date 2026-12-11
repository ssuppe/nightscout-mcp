package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.RoundUtil
import app.aaps.core.interfaces.profile.SimProfileUtil
import app.aaps.core.interfaces.utils.fabric.NoopFabricPrivacy
import app.aaps.plugins.aps.openAPSSMB.DetermineBasalSMB
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sqrt

data class SceneScheduleSpec(
    val id: String,
    val startStep: Int, // e.g. 23:30 = step 66
    val durationMin: Int, // e.g. 390 min (23:30 -> 06:00)
    val profilePercent: Int? = null,
    val tempTargetMgdl: Double? = null,
    val disableSmb: Boolean = false
)

data class PolicyConfig(
    val name: String,
    val overrideDynIsfAdjustSensitivity: Boolean? = null,
    val baseBasalMultiplier: Double = 1.0,
    /** Optional per-hour basal overrides (local hour 0..23 -> unscaled U/h). */
    val eveningBasalOverrides: Map<Int, Double> = emptyMap(),
    val overrideAutomationEventsJson: String? = null,
    val activeScene: SceneScheduleSpec? = null,
    val replayManualOverrides: Boolean = true,
    val manualCorrectionMode: ManualCorrectionMode = ManualCorrectionMode.FITTED,
    /** Post-exercise sleep ISF multiplier (1.0 = baseline, 1.15 = +15% more sensitive, 1.30 = +30%). */
    val sleepIsfMultiplier: Double = 1.0,
    /** Optional override of plant insulin peak minutes (sensitivity check 60 / 75 / 90 min). */
    val plantPeakMinutesOverride: Int? = null,
    /** Recompute Bolus Wizard boluses dynamically when profile %, BG, COB, or IOB change counterfactually. */
    val enableDynamicBolusWizard: Boolean = true
)

data class PreparedNightContext(
    val night: NightRecord,
    val settings: ControllerSettings,
    val timezoneId: String,
    val frozenSgvs: List<SgvSample>, // [startMs - 10h, startMs]
    val frozenBoluses: List<BolusSample>, // [startMs - 10h, startMs]
    val frozenTempBasals: List<RawTempBasalRecord>, // [startMs - 10h, startMs]
    val frozenCarbs: List<CarbSample>, // [startMs - 8h, startMs]
    val frozenProfileSwitches: List<ProfileSwitchEvent>, // up to startMs (with base + active timed)
    val frozenTempTargets: List<TempTargetEvent>, // active at startMs
    val frozenTwinSensHistory: List<LoopSensSample>, // 24h before startMs
    // Fast pre-18:00 5-min arrays for plant & dynamic 5-part TDD
    val pre18PlantNorm5m: DoubleArray, // length 108 (9h before 18:00)
    val pre18PlantPod5m: DoubleArray, // length 108 (9h before 18:00)
    val pre18CarbTail5m: DoubleArray, // length 162 (fast absorption tail from carbs eaten before 18:00)
    val pre18SlowCarbTail5m: DoubleArray, // length 162 (slow fat/protein tail from carbs eaten before 18:00)
    val pre18TddInsulin5m: DoubleArray, // length 288 (24h before 18:00)
    val pre18TddCarbs5m: DoubleArray, // length 288 (24h before 18:00)
    val tddEveningBaseline: FivePartTdd, // at 18:00 (for tdd1d & tdd7d before midnight)
    val todayMidnightTo18Insulin: Double, // calendar-day insulin [00:00, 18:00) today (for midnight rollover)
    val todayMidnightTo18Carbs: Double,
    val prior6DayInsulinSum: Double, // sum of completed days d-6..d-1 (so adding today at 00:00 gives new 7d avg)
    val prior6DayCarbsSum: Double,
    val prior6DaysAllHaveCarbs: Boolean,
    val todHours: DoubleArray, // length 162
    /** Pre-warmed frozen pre-18:00 meal-data caches (valid for unscaled base profile). */
    val pre18PastIobCache: Map<Long, IobTotal> = emptyMap(),
    val pre18PastIsfCache: Map<Long, Double> = emptyMap(),
    val pre18PastProfileCache: Map<Long, EffectiveProfileAtTime> = emptyMap()
)

data class EveningRolloutResult(
    val nightIndex: Int,
    val simCgmMgdl: DoubleArray, // length 163
    val metrics: NightSummaryMetrics,
    val syntheticRescueCount: Int,
    val manualCorrectionCount: Int,
    val manualCorrectionUnits: Double,
    val wizardBolusUnits: Double = 0.0
)

object ClosedLoopSimulator {
    private const val CH_CARB_ERROR = 201
    private const val PRE_PLANT_BINS = 108 // 9h / 5m
    private const val PRE_TDD_BINS = 288 // 24h / 5m

    /** Exact SafetyPlugin.applyBasalConstraints (SafetyPlugin.kt:119): floors temp basal rates to pump step (0.05 U/h). */
    fun quantizeTempBasalRate(rateUhr: Double): Double =
        RoundUtil.floorTo(rateUhr.coerceAtLeast(0.0), 0.05)

    private fun buildPlantActivityKernel(peakMin: Int, diaHours: Double): DoubleArray {
        return DoubleArray(PRE_PLANT_BINS) { lag ->
            val minAgo = lag * 5.0 + 2.5
            InsulinCurve.calc(1.0, minAgo, peakMinutes = peakMin, diaHours = diaHours).activity * 5.0
        }
    }

    fun prepareNightContext(
        night: NightRecord,
        dataset: LoadedReplayDataset
    ): PreparedNightContext {
        val startMs = night.startMs
        val tenH = 10 * 3_600_000L
        val eightH = 8 * 3_600_000L
        val twentyFourH = 24 * 3_600_000L
        val zone = runCatching { ZoneId.of(dataset.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }

        val frozenSgvs = dataset.allSgvs.filter { it.timestampMs in (startMs - tenH)..startMs }
        val frozenBoluses = dataset.allBoluses.filter { it.timestampMs in (startMs - tenH)..startMs }
        val frozenTbs = dataset.allTempBasals
            .filter { it.startMs < startMs && it.startMs + max(it.storedDurationMs, 30 * 60_000L) >= startMs - tenH }
            .map { tb ->
                // Truncate any future hindsight beyond startMs!
                if (tb.startMs + tb.storedDurationMs > startMs) {
                    tb.copy(
                        storedDurationMs = (startMs - tb.startMs).coerceAtLeast(0L),
                        enactedDurationMinAtStart = null
                    )
                } else tb
            }
        val frozenCarbs = dataset.allCarbs.filter { it.timestampMs in (startMs - eightH)..startMs }

        // Keep switches up to startMs (at least the latest permanent switch + any timed switch covering [startMs-10h, startMs])
        val switchesUpToStart = dataset.allProfileSwitches.filter { it.timestampMs <= startMs }
        val lastPermIdx = switchesUpToStart.indexOfLast { it.causalDurationMs == 0L && it.timestampMs <= startMs - tenH }
        val frozenPs = if (lastPermIdx >= 0) switchesUpToStart.subList(lastPermIdx, switchesUpToStart.size) else switchesUpToStart

        val frozenTts = dataset.allTempTargets.filter {
            it.timestampMs <= startMs && (it.durationMs == 0L || it.timestampMs + it.durationMs > startMs)
        }

        // Seed 24h causal twinSensHistory before startMs
        val sensHist = mutableListOf<LoopSensSample>()
        for (sgv in dataset.allSgvs) {
            if (sgv.timestampMs < startMs - twentyFourH) continue
            if (sgv.timestampMs > startMs) break
            val p = dataset.profileTimeline.resolveAt(sgv.timestampMs) ?: continue
            val t5 = dataset.tddEngine.computeFivePartAt(sgv.timestampMs) ?: continue
            val wTdd = DynIsfMath.weightedTdd(
                t5.tddLast4h, t5.tddLast8to4h, t5.tdd1d, t5.tdd7d,
                dataset.settings.dynIsfAdjustPercent, p.percentage
            )
            if (wTdd > 0.0 && sgv.mgdl > 39.0) {
                sensHist.add(LoopSensSample(sgv.timestampMs, DynIsfMath.variableIsfRoundedMgdl(wTdd, sgv.mgdl, p.peakMinutes)))
            }
        }

        // Precompute 24h pre-18:00 insulin & carbs in 5-min bins (288 bins, last 108 = 9h for plant!)
        val pre24Start = startMs - PRE_TDD_BINS * 300_000L
        val preTddIns = DoubleArray(PRE_TDD_BINS)
        val preTddCarbs = DoubleArray(PRE_TDD_BINS)
        val prePlantNorm = DoubleArray(PRE_PLANT_BINS)
        val prePlantPod = DoubleArray(PRE_PLANT_BINS)

        val sortedTbs24 = dataset.allTempBasals.filter {
            it.storedDurationMs >= 5_000L && it.startMs < startMs && it.startMs + it.storedDurationMs > pre24Start
        }
        var tbPtr = 0
        for (b in 0 until PRE_TDD_BINS) {
            val bStart = pre24Start + b * 300_000L
            val bMid = bStart + 150_000L
            while (tbPtr < sortedTbs24.size && sortedTbs24[tbPtr].startMs + sortedTbs24[tbPtr].storedDurationMs <= bMid) {
                tbPtr++
            }
            var rateUhr: Double? = null
            for (k in tbPtr until sortedTbs24.size) {
                val tb = sortedTbs24[k]
                if (tb.startMs > bMid) break
                val nextStart = if (k + 1 < sortedTbs24.size) sortedTbs24[k + 1].startMs else Long.MAX_VALUE
                val effEnd = min(tb.startMs + tb.storedDurationMs, nextStart)
                if (bMid in tb.startMs until effEnd) {
                    rateUhr = tb.rateUhr
                    break
                }
            }
            val effRate = rateUhr ?: dataset.profileTimeline.resolveAt(bMid)?.let {
                RoundUtil.roundTo(it.currentBasalUhr, 0.05)
            } ?: 0.0
            val u = effRate * (5.0 / 60.0)
            preTddIns[b] += u
            val pIdx = b - (PRE_TDD_BINS - PRE_PLANT_BINS)
            if (pIdx >= 0) {
                val isPod = dataset.allSiteChangesMs.any { sc -> bMid >= sc && (bMid - sc) <= 3 * 3_600_000L }
                if (isPod) prePlantPod[pIdx] += u else prePlantNorm[pIdx] += u
            }
        }
        for (bol in dataset.allBoluses) {
            if (bol.timestampMs < pre24Start || bol.timestampMs >= startMs || bol.units <= 0.0) continue
            val b = ((bol.timestampMs - pre24Start) / 300_000L).toInt().coerceIn(0, PRE_TDD_BINS - 1)
            preTddIns[b] += bol.units
            val pIdx = b - (PRE_TDD_BINS - PRE_PLANT_BINS)
            if (pIdx >= 0) {
                val isPod = dataset.allSiteChangesMs.any { sc -> bol.timestampMs >= sc && (bol.timestampMs - sc) <= 3 * 3_600_000L }
                if (isPod) prePlantPod[pIdx] += bol.units else prePlantNorm[pIdx] += bol.units
            }
        }
        for (c in dataset.allCarbs) {
            if (c.timestampMs < pre24Start || c.timestampMs >= startMs || c.grams <= 0.0) continue
            val b = ((c.timestampMs - pre24Start) / 300_000L).toInt().coerceIn(0, PRE_TDD_BINS - 1)
            preTddCarbs[b] += c.grams
        }

        // Precompute fast (4h) & slow fat/protein (8h) carb tails from carbs eaten [startMs - 8h, startMs)
        val preCarbTail = DoubleArray(162)
        val preSlowCarbTail = DoubleArray(162)
        val preMealCarbs = dataset.allCarbs.filter { it.timestampMs in (startMs - 8 * 3_600_000L) until startMs && it.grams > 0.0 }
        for (s in 0 until 162) {
            val tStepMid = startMs + s * 300_000L + 150_000L
            var cSum = 0.0
            var cSlowSum = 0.0
            for (c in preMealCarbs) {
                val elapsed = (tStepMid - c.timestampMs) / 60_000.0
                if (elapsed > 0.0 && elapsed <= 240.0) cSum += c.grams * PlantKernels.mealCarbStepFraction(elapsed)
                if (elapsed > 0.0 && elapsed <= 480.0) cSlowSum += c.grams * PlantKernels.slowMealCarbStepFraction(elapsed)
            }
            preCarbTail[s] = cSum
            preSlowCarbTail[s] = cSlowSum
        }

        val tddAt18 = dataset.tddEngine.computeFivePartAt(startMs) ?: FivePartTdd(
            tddLast4h = 8.0, tddLast8to4h = 8.0, tdd1d = 48.0, tdd7d = 48.0,
            tddLast24h = 48.0, tddLast24hCarbs = 180.0, tdd7dAvgCarbs = 180.0, tdd7dAllDaysHaveCarbs = true
        )
        // Compute today [00:00, 18:00) totals (216 bins = 18h)
        val todayIns = (PRE_TDD_BINS - 216 until PRE_TDD_BINS).sumOf { preTddIns[it] }
        val todayCarbs = (PRE_TDD_BINS - 216 until PRE_TDD_BINS).sumOf { preTddCarbs[it] }
        // Approximate prior 6 completed days from tdd7d (exact rollover keeps 7d mean smooth across midnight)
        val prior6Ins = tddAt18.tdd7d * 6.0
        val prior6Carbs = tddAt18.tdd7dAvgCarbs * 6.0

        val todHours = DoubleArray(162) { s ->
            val z = Instant.ofEpochMilli(startMs + s * 300_000L + 150_000L).atZone(zone)
            z.hour + z.minute / 60.0 + z.second / 3600.0
        }

        // Pre-warm immutable pre-18:00 meal-data caches ONCE per night (eliminates ~90 calculateIobAt calls per rollout!)
        val preIobCache = HashMap<Long, IobTotal>(128)
        val preIsfCache = HashMap<Long, Double>(128)
        val preProfCache = HashMap<Long, EffectiveProfileAtTime>(128)
        if (frozenSgvs.size >= 4) {
            val ptPre = ProfileTimeline(frozenPs, profileRevertCommitLatencyMs = 0L)
            val revPre = frozenSgvs.asReversed()
            Oref1CobReconstructor.computeMealData(
                nowMs = startMs,
                sgvsNewestFirst = revPre,
                boluses = frozenBoluses,
                tempBasals = frozenTbs,
                carbs = frozenCarbs,
                profileTimeline = ptPre,
                isfForCarbs = IsfForCarbsLookup(sensHist, liveSortedList = true),
                min5mCarbImpact = dataset.settings.min5mCarbImpactSmb,
                absorptionCutoffHours = dataset.settings.absorptionCutoff,
                pastIobCache = preIobCache,
                autosensCalcTimeMs = startMs + 1L,
                pastIsfCache = preIsfCache,
                pastProfileCache = preProfCache
            )
            // Remove exact startMs entry so step 0 computes cleanly if any bolus/meal happens at startMs
            val startRounded = IobHistoryMath.roundUpToMinute(startMs)
            preIobCache.remove(startRounded)
            preIsfCache.remove(startMs)
            preProfCache.remove(startRounded)
        }

        return PreparedNightContext(
            night = night,
            settings = dataset.settings,
            timezoneId = dataset.timezoneId,
            frozenSgvs = frozenSgvs,
            frozenBoluses = frozenBoluses,
            frozenTempBasals = frozenTbs,
            frozenCarbs = frozenCarbs,
            frozenProfileSwitches = frozenPs,
            frozenTempTargets = frozenTts,
            frozenTwinSensHistory = sensHist,
            pre18PlantNorm5m = prePlantNorm,
            pre18PlantPod5m = prePlantPod,
            pre18CarbTail5m = preCarbTail,
            pre18SlowCarbTail5m = preSlowCarbTail,
            pre18TddInsulin5m = preTddIns,
            pre18TddCarbs5m = preTddCarbs,
            tddEveningBaseline = tddAt18,
            todayMidnightTo18Insulin = todayIns,
            todayMidnightTo18Carbs = todayCarbs,
            prior6DayInsulinSum = prior6Ins,
            prior6DayCarbsSum = prior6Carbs,
            prior6DaysAllHaveCarbs = tddAt18.tdd7dAllDaysHaveCarbs,
            todHours = todHours,
            pre18PastIobCache = preIobCache,
            pre18PastIsfCache = preIsfCache,
            pre18PastProfileCache = preProfCache
        )
    }

    private fun applyPolicyToSchedule(base: BaseProfileSchedule, policy: PolicyConfig): BaseProfileSchedule {
        if (abs(policy.baseBasalMultiplier - 1.0) < 1e-9 && policy.eveningBasalOverrides.isEmpty()) return base
        // Expand into hourly blocks so per-hour evening overrides apply cleanly without losing base blocks
        val newBlocks = (0..23).map { hour ->
            val sec = hour * 3600
            val orig = base.basalBlocks.lastOrNull { it.timeAsSeconds <= sec }?.value
                ?: base.basalBlocks.firstOrNull()?.value ?: 1.0
            val overridden = policy.eveningBasalOverrides[hour] ?: (orig * policy.baseBasalMultiplier)
            TimedBlock(sec, overridden)
        }
        return base.copy(basalBlocks = newBlocks)
    }

    fun simulateEvening(
        ctx: PreparedNightContext,
        bodyParams: BodyModelParams,
        residualTrajectory: DoubleArray,
        manualCorrModel: ManualCorrectionModel,
        rescuePolicy: RescuePolicy,
        policy: PolicyConfig,
        seed: Long,
        outerIdx: Int,
        innerIdx: Int,
        nightSlot: Int,
        carbErrorSigma: Double = 0.0
    ): EveningRolloutResult {
        val night = ctx.night
        val settings = ctx.settings
        val startMs = night.startMs
        val dynIsfAdjustSens = policy.overrideDynIsfAdjustSensitivity ?: settings.dynIsfAdjustSensitivity
        val plantPeak = policy.plantPeakMinutesOverride ?: settings.insulinPeakMinutes
        val plantKernel = buildPlantActivityKernel(plantPeak, settings.insulinDiaHours)

        val determineBasal = DetermineBasalSMB(SimProfileUtil(useMmol = true), NoopFabricPrivacy)
        val autoJson = policy.overrideAutomationEventsJson ?: settings.automationEventsJson
        val autoSim = AutomationSimulator.fromAapsJson(autoJson)

        // Mutable simulated state cloned from frozen pre-18:00 history
        val simSgvs = ArrayList<SgvSample>(ctx.frozenSgvs.size + 170).apply { addAll(ctx.frozenSgvs) }
        val simBoluses = ArrayList<BolusSample>(ctx.frozenBoluses.size + 64).apply { addAll(ctx.frozenBoluses) }
        val simTempBasals = ArrayList<RawTempBasalRecord>(ctx.frozenTempBasals.size + 180).apply { addAll(ctx.frozenTempBasals) }
        val simCarbs = ArrayList<CarbSample>(ctx.frozenCarbs.size + 32).apply { addAll(ctx.frozenCarbs) }
        val simTempTargets = ArrayList<TempTargetEvent>(ctx.frozenTempTargets.size + 16).apply { addAll(ctx.frozenTempTargets) }
        val simProfileSwitches = ArrayList<ProfileSwitchEvent>(ctx.frozenProfileSwitches.size + 16).apply {
            for (ps in ctx.frozenProfileSwitches) {
                add(ps.copy(baseSchedule = applyPolicyToSchedule(ps.baseSchedule, policy)))
            }
        }
        val simSensHistory = ArrayList<LoopSensSample>(ctx.frozenTwinSensHistory.size + 180).apply {
            addAll(ctx.frozenTwinSensHistory)
        }
        val usesDefaultBaseSchedule = abs(policy.baseBasalMultiplier - 1.0) < 1e-9 && policy.eveningBasalOverrides.isEmpty()
        val pastIobCache = HashMap<Long, IobTotal>(512).apply {
            if (usesDefaultBaseSchedule && ctx.pre18PastIobCache.isNotEmpty()) putAll(ctx.pre18PastIobCache)
        }
        val pastIsfCache = HashMap<Long, Double>(512).apply {
            if (ctx.pre18PastIsfCache.isNotEmpty()) putAll(ctx.pre18PastIsfCache)
        }
        val pastProfileCache = HashMap<Long, EffectiveProfileAtTime>(512).apply {
            if (usesDefaultBaseSchedule && ctx.pre18PastProfileCache.isNotEmpty()) putAll(ctx.pre18PastProfileCache)
        }
        val liveIsfLookup = IsfForCarbsLookup(simSensHistory, liveSortedList = true)

        // Plant delivered insulin & carbs arrays (pre-18 + evening steps)
        val totalPlantBins = PRE_PLANT_BINS + 162
        val plantNormBins = DoubleArray(totalPlantBins).also {
            ctx.pre18PlantNorm5m.copyInto(it, 0, 0, PRE_PLANT_BINS)
        }
        val plantPodBins = DoubleArray(totalPlantBins).also {
            ctx.pre18PlantPod5m.copyInto(it, 0, 0, PRE_PLANT_BINS)
        }
        val tddInsBins = DoubleArray(PRE_TDD_BINS + 162).also {
            ctx.pre18TddInsulin5m.copyInto(it, 0, 0, PRE_TDD_BINS)
        }
        val tddCarbBins = DoubleArray(PRE_TDD_BINS + 162).also {
            ctx.pre18TddCarbs5m.copyInto(it, 0, 0, PRE_TDD_BINS)
        }

        // Track true evening meals & delivered synthetic rescues for plant carb activity
        val plantEveningMeals = mutableListOf<Pair<Long, Double>>()
        val plantRescues = mutableListOf<Pair<Long, Double>>()
        val pendingRescues = mutableListOf<ScheduledRescue>()

        val simCgm = DoubleArray(163)
        val initialBg = when {
            night.cgmValid[0] -> night.cgmGridMgdl[0]
            ctx.frozenSgvs.isNotEmpty() -> ctx.frozenSgvs.last().mgdl
            else -> 110.0
        }
        simCgm[0] = initialBg
        if (simSgvs.isEmpty() || simSgvs.last().timestampMs < startMs - 60_000L) {
            simSgvs.add(SgvSample(startMs, initialBg))
        }

        var useSmbActive = settings.useSmb
        var lastPodChangeMs = night.lastPodChangeBeforeStartMs
        var lastSettingsExportMs = night.lastSettingsExportBeforeStartMs
        var lastManualCorrStep = -100
        var lastRescueStep = -100

        var totalInsulinDelivered = 0.0
        var smbCount = 0
        var automationTriggerCount = 0
        var syntheticRescueCount = 0
        var manualCorrCount = 0
        var manualCorrUnits = 0.0
        var wizardBolusUnits = 0.0

        // Index historical evening events by step [0..161]
        val indexedMeals = night.mealEvents.mapIndexed { idx, meal -> idx to meal }
        val mealsByStep = indexedMeals.groupBy { ((it.second.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161) }
        // Pre-draw deterministic Philox32 carbErrorSigma multipliers up front (zero CRN desync even with pre-bolus/backdated wizards)
        val mealErrMult = DoubleArray(night.mealEvents.size) { 1.0 }
        if (carbErrorSigma > 0.0) {
            for ((stepKey, stepMeals) in mealsByStep) {
                stepMeals.forEachIndexed { mIdx, (origIdx, _) ->
                    val u1 = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepKey * 4 + mIdx * 2, CH_CARB_ERROR).coerceIn(1e-9, 1.0 - 1e-9)
                    val u2 = Philox32.uniform01(seed, outerIdx, innerIdx, nightSlot, stepKey * 4 + mIdx * 2 + 1, CH_CARB_ERROR)
                    val z = sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
                    mealErrMult[origIdx] = (1.0 + z * carbErrorSigma).coerceIn(0.5, 1.5)
                }
            }
        }
        val activeWizards = if (policy.enableDynamicBolusWizard) night.bolusWizardEvents else emptyList()
        val wizardsByStep = activeWizards.groupBy { ((it.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161) }
        val wizardCoveredBolusTimestamps = activeWizards.mapNotNull { it.pairedBolusTimestampMs }.toHashSet()
        // Backdated wizard meals (meal timestamp >1 min earlier than wizard submission): controller only learns of carbs when wizard runs!
        val backdatedMealToWizardStep = HashMap<Int, Int>()
        for (wiz in activeWizards) {
            val mIdx = wiz.pairedMealIndex ?: continue
            val meal = night.mealEvents.getOrNull(mIdx) ?: continue
            val mStep = ((meal.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161)
            val wStep = ((wiz.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161)
            if (mStep < wStep) {
                backdatedMealToWizardStep[mIdx] = wStep
            }
        }
        val mealBolusesByStep = night.mealBoluses.groupBy { ((it.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161) }
        val manualTtsByStep = if (policy.replayManualOverrides) {
            night.tempTargetOverrides.filter { !it.isAutomation }
                .groupBy { ((it.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161) }
        } else emptyMap()
        val manualPsByStep = if (policy.replayManualOverrides) {
            night.profileSwitchOverrides.filter { !it.isAutomation }
                .groupBy { ((it.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161) }
        } else emptyMap()
        val siteChangesByStep = night.siteChangesInEveningMs
            .groupBy { ((it - startMs) / 300_000L).toInt().coerceIn(0, 161) }

        val crossesMidnightAt72 = ctx.todHours.firstOrNull()?.let { it >= 12.0 } ?: true
        fun currentFivePartTdd(step: Int): FivePartTdd {
            val curBin = PRE_TDD_BINS + step
            var t4h = 0.0
            for (k in max(0, curBin - 48) until curBin) t4h += tddInsBins[k]
            var t8to4h = 0.0
            for (k in max(0, curBin - 96) until max(0, curBin - 48)) t8to4h += tddInsBins[k]
            var t24h = 0.0
            var c24h = 0.0
            for (k in max(0, curBin - 288) until curBin) {
                t24h += tddInsBins[k]
                c24h += tddCarbBins[k]
            }
            return if (!crossesMidnightAt72 || step < NightMetricsCalculator.SLEEP_START_STEP) {
                FivePartTdd(
                    tddLast4h = t4h,
                    tddLast8to4h = t8to4h,
                    tdd1d = ctx.tddEveningBaseline.tdd1d,
                    tdd7d = ctx.tddEveningBaseline.tdd7d,
                    tddLast24h = t24h,
                    tddLast24hCarbs = c24h,
                    tdd7dAvgCarbs = ctx.tddEveningBaseline.tdd7dAvgCarbs,
                    tdd7dAllDaysHaveCarbs = ctx.tddEveningBaseline.tdd7dAllDaysHaveCarbs
                )
            } else {
                // Past midnight: calendar day rolled over using today's pre-18 + simulated 18:00..00:00!
                var eve18to24Ins = 0.0
                var eve18to24Carbs = 0.0
                for (k in PRE_TDD_BINS until PRE_TDD_BINS + NightMetricsCalculator.SLEEP_START_STEP) {
                    eve18to24Ins += tddInsBins[k]
                    eve18to24Carbs += tddCarbBins[k]
                }
                val newTdd1d = ctx.todayMidnightTo18Insulin + eve18to24Ins
                val newCarbs1d = ctx.todayMidnightTo18Carbs + eve18to24Carbs
                FivePartTdd(
                    tddLast4h = t4h,
                    tddLast8to4h = t8to4h,
                    tdd1d = newTdd1d,
                    tdd7d = (ctx.prior6DayInsulinSum + newTdd1d) / 7.0,
                    tddLast24h = t24h,
                    tddLast24hCarbs = c24h,
                    tdd7dAvgCarbs = (ctx.prior6DayCarbsSum + newCarbs1d) / 7.0,
                    tdd7dAllDaysHaveCarbs = ctx.prior6DaysAllHaveCarbs && newCarbs1d > 0.0
                )
            }
        }

        fun enactTempBasal(nowMs: Long, rateUhr: Double, durationMin: Int) {
            val roundedRate = quantizeTempBasalRate(rateUhr)
            // Truncate any currently running TB in simTempBasals cleanly at nowMs
            val lastIdx = simTempBasals.lastIndex
            if (lastIdx >= 0) {
                val prev = simTempBasals[lastIdx]
                if (prev.startMs < nowMs && prev.startMs + prev.storedDurationMs > nowMs) {
                    simTempBasals[lastIdx] = prev.copy(
                        storedDurationMs = nowMs - prev.startMs,
                        enactedDurationMinAtStart = null
                    )
                }
            }
            if (durationMin > 0) {
                simTempBasals.add(
                    RawTempBasalRecord(
                        startMs = nowMs,
                        rateUhr = roundedRate,
                        storedDurationMs = durationMin * 60_000L,
                        enactedDurationMinAtStart = durationMin
                    )
                )
            }
        }

        data class ControllerTickOut(
            val iob0: Double,
            val cob0: Double,
            val gs: app.aaps.core.interfaces.aps.GlucoseStatusSMB,
            val smbDelivered: Double,
            val targetMgdl: Double
        )

        var cachedProfileTimeline = ProfileTimeline(simProfileSwitches, profileRevertCommitLatencyMs = 0L)
        var cachedProfileSwitchCount = simProfileSwitches.size
        fun getProfileTimeline(): ProfileTimeline {
            if (simProfileSwitches.size != cachedProfileSwitchCount) {
                cachedProfileTimeline = ProfileTimeline(simProfileSwitches, profileRevertCommitLatencyMs = 0L)
                cachedProfileSwitchCount = simProfileSwitches.size
            }
            return cachedProfileTimeline
        }

        var cachedTtTimeline = TempTargetTimeline(simTempTargets)
        var cachedTtCount = simTempTargets.size
        fun getTtTimeline(): TempTargetTimeline {
            if (simTempTargets.size != cachedTtCount) {
                cachedTtTimeline = TempTargetTimeline(simTempTargets)
                cachedTtCount = simTempTargets.size
            }
            return cachedTtTimeline
        }

        fun runControllerAt(nowMs: Long, step: Int, smbAllowedOverride: Boolean): ControllerTickOut? {
            val profileTimeline = getProfileTimeline()
            val ttTimeline = getTtTimeline()
            val profile = profileTimeline.resolveAt(nowMs) ?: return null
            val pumpBaseBasal = RoundUtil.roundTo(profile.currentBasalUhr, 0.05)
            val pumpMaxDailyBasal = RoundUtil.roundTo(profile.maxDailyBasalUhr, 0.05)
            val activeTt = ttTimeline.resolveAt(nowMs)
            val isTempTarget = activeTt != null
            val minBg = if (activeTt != null) activeTt.lowMgdl else RoundUtil.roundTo(profile.targetLowMgdl, 0.1)
            val maxBg = if (activeTt != null) activeTt.highMgdl else RoundUtil.roundTo(profile.targetHighMgdl, 0.1)
            val targetBg = if (activeTt != null) activeTt.midMgdl else profile.targetMidMgdl

            // Slice recent 10h SGVs newest-first
            val cutoff10h = nowMs - 10 * 3_600_000L
            val recentSgvsNewestFirst = ArrayList<SgvSample>(130)
            for (k in simSgvs.size - 1 downTo 0) {
                val s = simSgvs[k]
                if (s.timestampMs > nowMs) continue
                if (s.timestampMs < cutoff10h) break
                recentSgvsNewestFirst.add(s)
            }
            if (recentSgvsNewestFirst.size < 2) return null

            val buckets = Oref1CobReconstructor.buildBucketsNewestFirst(recentSgvsNewestFirst, maxHoursBack = 10.0)
            val gs = Oref1CobReconstructor.computeGlucoseStatus(buckets) ?: return null

            val tbSnap = CausalTempBasalResolver.resolveAt(simTempBasals, pumpBaseBasal, nowMs)
            val currentTemp = CurrentTemp(
                duration = if (tbSnap.isActive) round(tbSnap.remainingMinutes).toInt().coerceAtLeast(0) else 0,
                rate = if (tbSnap.isActive) tbSnap.rateUhr else 0.0,
                minutesrunning = if (tbSnap.isActive) tbSnap.runningMinutes else null
            )

            val tdd5 = currentFivePartTdd(step)
            val weightedTdd = DynIsfMath.weightedTdd(
                tdd5.tddLast4h, tdd5.tddLast8to4h, tdd5.tdd1d, tdd5.tdd7d,
                settings.dynIsfAdjustPercent, profile.percentage
            )
            val varSens = if (settings.useDynamicSensitivity && weightedTdd > 0.0 && gs.glucose > 0.0) {
                DynIsfMath.variableIsfRoundedMgdl(weightedTdd, gs.glucose, profile.peakMinutes)
            } else 0.0
            val effectiveDynIsf = settings.useDynamicSensitivity && weightedTdd > 0.0 && varSens > 0.0

            val autosens = if (effectiveDynIsf) {
                DynIsfSensitivityRatio.computeRatio(
                    adjustSensitivity = dynIsfAdjustSens,
                    tddLast24h = tdd5.tddLast24h,
                    tdd7d = tdd5.tdd7d,
                    tddLast24hCarbs = tdd5.tddLast24hCarbs,
                    tdd7dCarbs = tdd5.tdd7dAvgCarbs,
                    all7DaysHaveCarbs = tdd5.tdd7dAllDaysHaveCarbs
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

            val smbAllowed = smbAllowedOverride && useSmbActive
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

            // Enact rate + SMB
            val cmdRate = rt.rate
            val cmdDur = rt.duration
            if (cmdRate != null && cmdDur != null) {
                enactTempBasal(nowMs, cmdRate.coerceIn(0.0, effMaxBasal), cmdDur)
            }
            var smbDelivered = 0.0
            val cmdSmb = rt.units ?: 0.0
            if (cmdSmb >= 0.05) {
                smbDelivered = RoundUtil.roundTo(cmdSmb, 0.05)
                simBoluses.add(BolusSample(nowMs, smbDelivered, isSmb = true))
                smbCount++
            }
            return ControllerTickOut(iobArr[0].iob, mealData.mealCOB, gs, smbDelivered, targetBg)
        }

        val zone = ZoneIdCache.get(ctx.timezoneId)

        // Main 162-step evening rollout loop (18:00 -> 07:30)
        for (s in 0 until 162) {
            val nowMs = startMs + s * 300_000L
            var stepBolusUnits = 0.0
            var stepControllerCarbs = 0.0

            // 1. Apply active Scene schedule (e.g. P2 Run-Night Sleep) at its start step
            policy.activeScene?.let { sc ->
                if (s == sc.startStep) {
                    sc.tempTargetMgdl?.let { tt ->
                        simTempTargets.add(TempTargetEvent(nowMs, sc.durationMin * 60_000L, tt, tt))
                    }
                    sc.profilePercent?.let { pct ->
                        val baseSched = simProfileSwitches.lastOrNull()?.baseSchedule
                        if (baseSched != null) {
                            simProfileSwitches.add(ProfileSwitchEvent(nowMs, baseSched, pct, sc.durationMin * 60_000L, 0))
                        }
                    }
                }
            }
            val sceneSmbDisabled = policy.activeScene?.let { sc ->
                sc.disableSmb && s >= sc.startStep && (s - sc.startStep) * 5 < sc.durationMin
            } ?: false

            // 2. Apply historical Site Changes, Manual TT/PS overrides, and Meal events for step s
            siteChangesByStep[s]?.forEach { scMs -> lastPodChangeMs = scMs }
            manualTtsByStep[s]?.forEach { tt ->
                simTempTargets.add(TempTargetEvent(nowMs, tt.durationMs, tt.lowMgdl, tt.highMgdl))
            }
            manualPsByStep[s]?.forEach { psOv ->
                val baseSched = simProfileSwitches.lastOrNull()?.baseSchedule
                if (baseSched != null) {
                    simProfileSwitches.add(ProfileSwitchEvent(nowMs, baseSched, psOv.percentage, psOv.causalDurationMs, psOv.timeshiftHours))
                }
            }
            // 2b. Plant receives exact true historical carbs expanded across eCarbs duration (P0.2)
            mealsByStep[s]?.forEach { (_, meal) ->
                for (chunk in CarbExpander.expand(nowMs, meal.carbsGrams, meal.durationMs)) {
                    plantEveningMeals.add(chunk.timestampMs to chunk.grams)
                }
            }

            // 2c. Evaluate dynamic Bolus Wizard events BEFORE adding simultaneous step-s controller carbs (so otherCOB excludes current wizard carbs!)
            wizardsByStep[s]?.forEach { wiz ->
                val pTimelineWiz = getProfileTimeline()
                val ttTimelineWiz = getTtTimeline()
                val profWiz = pTimelineWiz.resolveAt(nowMs)
                if (profWiz != null) {
                    val activeTtWiz = ttTimelineWiz.resolveAt(nowMs)
                    val sensWiz = liveIsfLookup.isfMgdl(profWiz, nowMs)
                    val tLowWiz = if (wiz.wasTempTargetUsed && activeTtWiz != null) activeTtWiz.lowMgdl else profWiz.targetLowMgdl
                    val tHighWiz = if (wiz.wasTempTargetUsed && activeTtWiz != null) activeTtWiz.highMgdl else profWiz.targetHighMgdl

                    val cutoff10h = nowMs - 10 * 3_600_000L
                    val recentSgvsNewestFirst = ArrayList<SgvSample>(130)
                    for (k in simSgvs.size - 1 downTo 0) {
                        val sgv = simSgvs[k]
                        if (sgv.timestampMs > nowMs) continue
                        if (sgv.timestampMs < cutoff10h) break
                        recentSgvsNewestFirst.add(sgv)
                    }
                    val bucketsWiz = if (recentSgvsNewestFirst.size >= 2) {
                        Oref1CobReconstructor.buildBucketsNewestFirst(recentSgvsNewestFirst, maxHoursBack = 10.0)
                    } else emptyList()
                    val gsWiz = if (bucketsWiz.isNotEmpty()) Oref1CobReconstructor.computeGlucoseStatus(bucketsWiz) else null
                    val otherCob = if (wiz.wasCobUsed && recentSgvsNewestFirst.size >= 2) {
                        Oref1CobReconstructor.computeMealData(
                            nowMs = nowMs,
                            sgvsNewestFirst = recentSgvsNewestFirst,
                            boluses = simBoluses,
                            tempBasals = simTempBasals,
                            carbs = simCarbs,
                            profileTimeline = pTimelineWiz,
                            isfForCarbs = liveIsfLookup,
                            min5mCarbImpact = settings.min5mCarbImpactSmb,
                            absorptionCutoffHours = settings.absorptionCutoff,
                            pastIobCache = pastIobCache,
                            autosensCalcTimeMs = nowMs + 1L,
                            pastIsfCache = pastIsfCache,
                            precomputedBucketsNewestFirst = bucketsWiz,
                            pastProfileCache = pastProfileCache
                        ).mealCOB
                    } else 0.0

                    val iobWiz = IobHistoryMath.calculateIobAt(
                        evalTimeMs = nowMs,
                        nowMs = nowMs,
                        boluses = simBoluses,
                        tempBasals = simTempBasals,
                        profileTimeline = pTimelineWiz,
                        sensitivityRatioForBasal = 1.0,
                        includeZeroTempAfterNow = false
                    )
                    val bolusIobWiz = iobWiz.iob - iobWiz.basaliob
                    val basalIobWiz = iobWiz.basaliob
                    val wizCarbs = when {
                        wiz.pairedMealIndex != null && wiz.carbsGrams > 0.0 ->
                            max(1.0, wiz.carbsGrams * mealErrMult[wiz.pairedMealIndex])
                        else -> wiz.carbsGrams
                    }
                    val superBolus2h = if (wiz.wasSuperbolusUsed) {
                        val prof1h = pTimelineWiz.resolveAt(nowMs + 3_600_000L) ?: profWiz
                        profWiz.currentBasalUhr + prof1h.currentBasalUhr
                    } else 0.0

                    val wizUnits = BolusWizardModel.computeBolusUnits(
                        record = wiz,
                        carbsGrams = wizCarbs,
                        activeIcGramsPerU = profWiz.icGramsPerU,
                        isfForCarbsMgdlPerU = sensWiz,
                        simBgMgdl = simCgm[s],
                        shortAvgDeltaMgdlPer5m = gsWiz?.shortAvgDelta ?: 0.0,
                        targetLowMgdl = tLowWiz,
                        targetHighMgdl = tHighWiz,
                        otherCobGrams = otherCob,
                        bolusIobUnits = bolusIobWiz,
                        basalIobUnits = basalIobWiz,
                        superbolusBasal2hUnits = superBolus2h
                    )
                    if (wizUnits >= 0.05) {
                        simBoluses.add(BolusSample(nowMs, wizUnits, isSmb = false))
                        stepBolusUnits += wizUnits
                        wizardBolusUnits += wizUnits
                    }
                    // If this wizard logged a backdated meal (mealStep < s), insert those controller carbs causally now!
                    val backIdx = wiz.pairedMealIndex
                    if (backIdx != null && backdatedMealToWizardStep[backIdx] == s) {
                        val bMeal = night.mealEvents[backIdx]
                        val bMealStep = ((bMeal.timestampMs - startMs) / 300_000L).toInt().coerceIn(0, 161)
                        val bMealMs = startMs + bMealStep * 300_000L
                        val ctrlCarbs = max(1.0, bMeal.carbsGrams * mealErrMult[backIdx])
                        val expanded = CarbExpander.expand(bMealMs, ctrlCarbs, bMeal.durationMs)
                        simCarbs.addAll(expanded)
                        simCarbs.sortBy { it.timestampMs }
                        for (chunk in expanded) {
                            val cStep = ((chunk.timestampMs - startMs) / 300_000L).toInt()
                            if (cStep in 0 until 162) tddCarbBins[PRE_TDD_BINS + cStep] += chunk.grams
                        }
                    }
                }
            }

            // 2d. Log controller carbs for non-backdated meals at step s & replay non-wizard meal boluses
            mealsByStep[s]?.forEach { (origIdx, meal) ->
                if (origIdx !in backdatedMealToWizardStep) {
                    val controllerCarbs = max(1.0, meal.carbsGrams * mealErrMult[origIdx])
                    val expanded = CarbExpander.expand(nowMs, controllerCarbs, meal.durationMs)
                    simCarbs.addAll(expanded)
                    for (chunk in expanded) {
                        val cStep = ((chunk.timestampMs - startMs) / 300_000L).toInt()
                        if (cStep in 0 until 162) tddCarbBins[PRE_TDD_BINS + cStep] += chunk.grams
                    }
                }
            }
            mealBolusesByStep[s]?.forEach { mb ->
                if (mb.timestampMs !in wizardCoveredBolusTimestamps) {
                    simBoluses.add(BolusSample(nowMs, mb.units, isSmb = false))
                    stepBolusUnits += mb.units
                }
            }

            // 3. Deliver any pending synthetic hypo rescues scheduled for step s
            val rescueIter = pendingRescues.iterator()
            while (rescueIter.hasNext()) {
                val r = rescueIter.next()
                if (r.deliveryStep <= s) {
                    plantRescues.add(nowMs to r.grams)
                    syntheticRescueCount++
                    if (r.loggedToController) {
                        simCarbs.add(CarbSample(nowMs, r.grams))
                        stepControllerCarbs += r.grams
                    }
                    rescueIter.remove()
                }
            }

            // 4. Run Controller tick
            val tickOut = runControllerAt(nowMs, s, smbAllowedOverride = !sceneSmbDisabled)
            if (tickOut != null) {
                stepBolusUnits += tickOut.smbDelivered

                // 5. Run Automation tick at nowMs + 10s (per V1: EventAutosensCalculationFinished)
                val autoTimeMs = nowMs + 10_000L
                val pTimelineNow = getProfileTimeline()
                val ttTimelineNow = getTtTimeline()
                val curProf = pTimelineNow.resolveAt(autoTimeMs)
                val lastNormalBolus = simBoluses.lastOrNull { !it.isSmb && it.timestampMs <= autoTimeMs }
                val autoState = AutomationEvalState(
                    nowMs = autoTimeMs,
                    timezoneId = ctx.timezoneId,
                    bgMgdl = tickOut.gs.glucose,
                    deltaMgdl = tickOut.gs.delta,
                    shortAvgDeltaMgdl = tickOut.gs.shortAvgDelta,
                    longAvgDeltaMgdl = tickOut.gs.longAvgDelta,
                    iobUnits = tickOut.iob0,
                    cobGrams = tickOut.cob0,
                    hasActiveTempTarget = ttTimelineNow.resolveAt(autoTimeMs) != null,
                    activeProfilePercent = curProf?.percentage,
                    cannulaAgeHours = lastPodChangeMs?.let { (autoTimeMs - it) / 3_600_000.0 },
                    lastNormalBolusAgoMin = lastNormalBolus?.let { ((autoTimeMs - it.timestampMs) / 60_000L).toInt() },
                    lastPodChangeMs = lastPodChangeMs,
                    lastSettingsExportMs = lastSettingsExportMs
                )
                val fx = autoSim.evaluateTick(autoState)
                var ttChanged = false
                for (effect in fx) {
                    when (effect) {
                        is AutomationEffect.StartTempTarget -> {
                            simTempTargets.add(TempTargetEvent(autoTimeMs, effect.durationMin * 60_000L, effect.targetMgdl, effect.targetMgdl))
                            automationTriggerCount++
                            ttChanged = true
                        }
                        is AutomationEffect.ProfileSwitchPercent -> {
                            val baseSched = simProfileSwitches.lastOrNull()?.baseSchedule
                            if (baseSched != null) {
                                simProfileSwitches.add(ProfileSwitchEvent(autoTimeMs, baseSched, effect.percentage, effect.durationMin * 60_000L, 0))
                                automationTriggerCount++
                            }
                        }
                        is AutomationEffect.SetSmbEnabled -> {
                            useSmbActive = effect.enabled
                            automationTriggerCount++
                        }
                        is AutomationEffect.SettingsExport -> {
                            lastSettingsExportMs = autoTimeMs
                        }
                    }
                }
                // Per V4 (LoopPlugin.kt:209-221): TempTargetChange triggers +10s off-tick loop re-run!
                if (ttChanged) {
                    val offTick = runControllerAt(autoTimeMs + 10_000L, s, smbAllowedOverride = !sceneSmbDisabled)
                    if (offTick != null) stepBolusUnits += offTick.smbDelivered
                }

                // 6. Bedtime / Evening Manual Correction Rule (Spec v2.2 §3.5)
                val hour = ZoneIdCache.localSecondsFromMidnight(zone, nowMs) / 3600
                val isAwake = night.sleepMask?.let { !it[s] } ?: (hour >= 18 || hour < 1 || hour >= 6)
                val corrDose = manualCorrModel.maybeDrawCorrection(
                    bgMgdl = simCgm[s],
                    targetMgdl = tickOut.targetMgdl,
                    iobUnits = tickOut.iob0,
                    isBedtimeAwake = isAwake,
                    minutesSinceLastManualCorr = (s - lastManualCorrStep) * 5,
                    mode = policy.manualCorrectionMode,
                    seed = seed,
                    outerIdx = outerIdx,
                    innerIdx = innerIdx,
                    nightSlot = nightSlot,
                    stepIdx = s
                )
                if (corrDose >= 0.05) {
                    simBoluses.add(BolusSample(nowMs + 30_000L, corrDose, isSmb = false))
                    stepBolusUnits += corrDose
                    manualCorrCount++
                    manualCorrUnits += corrDose
                    lastManualCorrStep = s
                }
            }

            // 7. Hypo Rescue Trigger (wearable sleep-aware or clock 07:00-23:30 preemptive rescue + nocturnal <4.2 alarm)
            val curDelta5m = tickOut?.gs?.delta ?: (if (s > 0) simCgm[s] - simCgm[s - 1] else 0.0)
            val curNetIob = tickOut?.iob0 ?: 0.0
            val schedRescue = rescuePolicy.maybeSchedule(
                simBgMgdl = simCgm[s],
                stepIdx = s,
                lastRescueScheduledStep = lastRescueStep,
                seed = seed,
                outerIdx = outerIdx,
                innerIdx = innerIdx,
                nightSlot = nightSlot,
                delta5mMgdl = curDelta5m,
                netIobUnits = curNetIob,
                nowMs = nowMs,
                timezoneId = ctx.timezoneId,
                isAwakeOverride = night.sleepMask?.let { !it[s] }
            )
            if (schedRescue != null) {
                pendingRescues.add(schedRescue)
                lastRescueStep = s
            }

            // 8. Compute actual delivered basal during [nowMs, nowMs + 5m) and update plant + TDD bins
            val pTimelineStep = getProfileTimeline()
            val midMs = nowMs + 150_000L
            val schedBasalUhr = pTimelineStep.resolveAt(midMs)?.let { RoundUtil.roundTo(it.currentBasalUhr, 0.05) } ?: 0.0
            val activeTbMid = CausalTempBasalResolver.resolveAt(simTempBasals, schedBasalUhr, midMs)
            val effBasalUhr = if (activeTbMid.isActive) activeTbMid.rateUhr else schedBasalUhr
            val stepBasalUnits = effBasalUhr * (5.0 / 60.0)
            val stepTotalIns = stepBasalUnits + stepBolusUnits
            totalInsulinDelivered += stepTotalIns

            val isPodNow = lastPodChangeMs?.let { midMs >= it && (midMs - it) <= 3 * 3_600_000L } ?: false
            val pBin = PRE_PLANT_BINS + s
            if (isPodNow) plantPodBins[pBin] = stepTotalIns else plantNormBins[pBin] = stepTotalIns
            tddInsBins[PRE_TDD_BINS + s] = stepTotalIns
            tddCarbBins[PRE_TDD_BINS + s] += stepControllerCarbs

            // 9. Advance Physiological Plant 1 step (s -> s + 1)
            var insNorm5m = 0.0
            var insPod5m = 0.0
            for (lag in 0 until PRE_PLANT_BINS) {
                val idx = pBin - lag
                if (idx < 0) break
                val k = plantKernel[lag]
                insNorm5m += plantNormBins[idx] * k
                insPod5m += plantPodBins[idx] * k
            }
            var mealCarb5m = ctx.pre18CarbTail5m[s]
            var slowMealCarb5m = ctx.pre18SlowCarbTail5m[s]
            for ((mTs, mGrams) in plantEveningMeals) {
                val elapsed = (midMs - mTs) / 60_000.0
                if (elapsed > 0.0 && elapsed <= 240.0) {
                    mealCarb5m += mGrams * PlantKernels.mealCarbStepFraction(elapsed)
                }
                if (elapsed > 0.0 && elapsed <= 480.0) {
                    slowMealCarb5m += mGrams * PlantKernels.slowMealCarbStepFraction(elapsed)
                }
            }
            var rescueCarb5m = 0.0
            for ((rTs, rGrams) in plantRescues) {
                val elapsed = (midMs - rTs) / 60_000.0
                if (elapsed > 0.0 && elapsed <= 60.0) {
                    rescueCarb5m += rGrams * PlantKernels.fastRescueStepFraction(elapsed)
                }
            }

            val isfMult = if (s >= NightMetricsCalculator.SLEEP_START_STEP) policy.sleepIsfMultiplier else 1.0
            val rescueCsfPerG = (bodyParams.csfTrueMgdlPerG + bodyParams.csfSlowMgdlPerG).coerceAtLeast(2.0)
            val physDelta = bodyParams.predictDelta5m(
                currentBgMgdl = simCgm[s],
                insNormUnits5m = insNorm5m,
                insPodUnits5m = insPod5m,
                carbGrams5m = mealCarb5m,
                todHour = ctx.todHours[s],
                isfMultiplier = isfMult,
                slowCarbGrams5m = slowMealCarb5m
            ) + rescueCsfPerG * rescueCarb5m + residualTrajectory[s]

            val nextBg = (simCgm[s] + physDelta).coerceIn(39.0, 400.0)
            simCgm[s + 1] = nextBg
            simSgvs.add(SgvSample(nowMs + 300_000L, nextBg))
        }

        val metrics = NightMetricsCalculator.summarizeGrid(
            cgmGridMgdl = simCgm,
            totalInsulinUnits = totalInsulinDelivered,
            smbCount = smbCount,
            automationTriggerCount = automationTriggerCount,
            sleepMask = night.sleepMask
        )
        return EveningRolloutResult(
            nightIndex = night.nightIndex,
            simCgmMgdl = simCgm,
            metrics = metrics,
            syntheticRescueCount = syntheticRescueCount,
            manualCorrectionCount = manualCorrCount,
            manualCorrectionUnits = manualCorrUnits,
            wizardBolusUnits = wizardBolusUnits
        )
    }
}
