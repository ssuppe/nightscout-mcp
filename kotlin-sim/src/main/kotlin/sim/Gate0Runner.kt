package sim

import app.aaps.core.data.configuration.Constants
import java.io.File
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class FoldMetricCheck(
    val foldIndex: Int,
    val observed: Double,
    val simP10: Double,
    val simP50: Double,
    val simP90: Double
) {
    fun isInside(): Boolean = observed >= simP10 - 1e-6 && observed <= simP90 + 1e-6
}

@Serializable
data class MetricGate0Summary(
    val metric: String,
    val foldsInside10to90: Int,
    val totalFolds: Int,
    val passed: Boolean,
    val missDirection: String,
    val pooledObservedMean: Double,
    val pooledSimP50Mean: Double,
    val folds: List<FoldMetricCheck>
)

@Serializable
data class AgpSlotComparison(
    val timeLabel: String,
    val obsP25Mmol: Double,
    val obsP50Mmol: Double,
    val obsP75Mmol: Double,
    val simP10Mmol: Double,
    val simP50Mmol: Double,
    val simP90Mmol: Double,
    val simIqrP25Mmol: Double,
    val simIqrP75Mmol: Double
)

@Serializable
data class NightLevelCoverage(
    val totalNights: Int,
    val overnightMeanCoveragePct: Double,
    val totalInsulinCoveragePct: Double,
    val smbCountCoveragePct: Double
)

@Serializable
data class CenterAccuracyReport(
    val insulinBiasPct: Double,
    val insulinBiasOk: Boolean,
    val meanBgBiasMmol: Double,
    val meanBgBiasOk: Boolean,
    val maxAgpMedianErrMmol: Double,
    val maxAgpMedianErrOk: Boolean,
    val l1BiasPp: Double,
    val l1BiasOk: Boolean,
    val isfOffClampOk: Boolean,
    val allPassed: Boolean
)

@Serializable
data class Gate0Report(
    val numNights: Int,
    val replicatesPerFold: Int,
    val replayManualOverrides: Boolean,
    val overallPassed: Boolean,
    val centerAccuracy: CenterAccuracyReport,
    val pem6hRmseMgdl: Double,
    val fullBodyParams: BodyModelParams,
    val identifiability: List<ParamIdentifiability>,
    val excisedRescuesCount: Int,
    val excisedRescues: List<ExcisedRescueEvent>,
    val residualSdMgdlPer5m: Double,
    val residualLag1Autocorr: Double,
    val manualCorrectionModel: ManualCorrectionModel,
    val metricSummaries: List<MetricGate0Summary>,
    val nightLevelCoverage: NightLevelCoverage,
    val halfHourlyAgp: List<AgpSlotComparison>,
    val circadianDriftHourlyMgdlPerHr: Map<String, Double>
)

object Gate0Scorer {
    fun quantile(values: List<Double>, q: Double): Double {
        val clean = values.filter { !it.isNaN() }.sorted()
        if (clean.isEmpty()) return Double.NaN
        if (clean.size == 1) return clean[0]
        val pos = q.coerceIn(0.0, 1.0) * (clean.size - 1)
        val lo = floor(pos).toInt()
        val hi = (lo + 1).coerceAtMost(clean.size - 1)
        val frac = pos - lo
        return clean[lo] + frac * (clean[hi] - clean[lo])
    }

    fun r2(v: Double): Double = if (v.isNaN()) Double.NaN else round(v * 100.0) / 100.0
    fun r3(v: Double): Double = if (v.isNaN()) Double.NaN else round(v * 1000.0) / 1000.0

    fun evaluateCenterAccuracy(
        obsInsulinU: Double,
        simInsulinP50U: Double,
        obsMeanMmol: Double,
        simMeanP50Mmol: Double,
        maxAgpMedianErrMmol: Double,
        obsL1Pct: Double,
        simL1P50Pct: Double,
        isfRefMgdl: Double,
        isfLowerBoundMgdl: Double = 16.0
    ): CenterAccuracyReport {
        val insBiasPct = if (obsInsulinU > 0.0) 100.0 * (simInsulinP50U - obsInsulinU) / obsInsulinU else 0.0
        val meanBias = simMeanP50Mmol - obsMeanMmol
        val l1Bias = simL1P50Pct - obsL1Pct
        val insOk = abs(insBiasPct) <= 6.0
        val meanOk = abs(meanBias) <= 0.35
        val agpOk = maxAgpMedianErrMmol <= 0.65
        val l1Ok = abs(l1Bias) <= 8.0
        val isfOk = isfRefMgdl > isfLowerBoundMgdl + 0.25
        return CenterAccuracyReport(
            insulinBiasPct = r2(insBiasPct),
            insulinBiasOk = insOk,
            meanBgBiasMmol = r2(meanBias),
            meanBgBiasOk = meanOk,
            maxAgpMedianErrMmol = r2(maxAgpMedianErrMmol),
            maxAgpMedianErrOk = agpOk,
            l1BiasPp = r2(l1Bias),
            l1BiasOk = l1Ok,
            isfOffClampOk = isfOk,
            allPassed = insOk && meanOk && agpOk && l1Ok && isfOk
        )
    }

    fun scoreMetric(name: String, folds: List<FoldMetricCheck>): MetricGate0Summary {
        val inside = folds.count { it.isInside() }
        val highMisses = folds.count { it.observed > it.simP90 + 1e-6 }
        val lowMisses = folds.count { it.observed < it.simP10 - 1e-6 }
        val dir = when {
            inside >= 3 -> "BALANCED"
            highMisses > lowMisses -> "SIM_UNDER_PREDICTS"
            lowMisses > highMisses -> "SIM_OVER_PREDICTS"
            else -> "MIXED_DISPERSION"
        }
        return MetricGate0Summary(
            metric = name,
            foldsInside10to90 = inside,
            totalFolds = folds.size,
            passed = inside >= 3,
            missDirection = dir,
            pooledObservedMean = r2(folds.map { it.observed }.average()),
            pooledSimP50Mean = r2(folds.map { it.simP50 }.average()),
            folds = folds.map {
                it.copy(
                    observed = r2(it.observed),
                    simP10 = r2(it.simP10),
                    simP50 = r2(it.simP50),
                    simP90 = r2(it.simP90)
                )
            }
        )
    }
}

object Gate0Runner {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private const val CH_RESIDUAL_NIGHT_PICK = 501

    fun runFromFile(
        replayPath: String,
        outPath: String?,
        numNights: Int = 28,
        replicatesPerFold: Int = 40,
        seed: Long = 20261206L,
        replayManualOverrides: Boolean = true,
        biometricsPath: String? = null
    ): Gate0Report {
        val dataset = NightDatasetBuilder.loadFromReplayFile(
            replayPath,
            numNights = numNights,
            biometricsPath = biometricsPath
        )
        val nights = dataset.nights

        // Precompute plant features & frozen evening contexts once for all 28 nights (parallelized)
        val allFeatures = IntStream.range(0, nights.size).parallel().mapToObj { idx ->
            PlantKernels.buildNightFeatures(nights[idx], dataset)
        }.toList().sortedBy { it.nightIndex }

        val allContexts = IntStream.range(0, nights.size).parallel().mapToObj { idx ->
            ClosedLoopSimulator.prepareNightContext(nights[idx], dataset)
        }.toList().sortedBy { it.night.nightIndex }

        // Compute DynISF-consistent nominal ISF & CSF for weakly informative priors
        // (Under DynISF, static profile.sens is unused; 1800 / TDD_7d is the physiological scale!)
        val sampleProf = dataset.profileTimeline.resolveAt(nights.last().sleepStartMs)
        val tdd7dList = nights.mapNotNull { dataset.tddEngine.computeFivePartAt(it.sleepStartMs)?.tdd7d }.filter { it > 10.0 }
        val medianTdd = if (tdd7dList.isNotEmpty()) Gate0Scorer.quantile(tdd7dList, 0.50) else 50.0
        val nomIsf = if (dataset.settings.useDynamicSensitivity) {
            (1800.0 / medianTdd).coerceIn(18.0, 90.0)
        } else {
            sampleProf?.isfMgdl ?: 45.0
        }
        val nomCsf = if (sampleProf != null && sampleProf.icGramsPerU > 0.0) {
            (nomIsf / sampleProf.icGramsPerU).coerceIn(2.5, 12.0)
        } else 5.5

        // Full 28-night 6h Trajectory PEM fit (nonlinear DynISF(G) + fast/slow meal + AAPS UAM + rescue excision)
        val fullBodyFit = BodyIdentifier.fitPem(allFeatures, nominalIsfMgdl = nomIsf, nominalCsfMgdlPerG = nomCsf)
        val fullCorrRows = ManualCorrectionModel.extractTrainingRows(nights, dataset)
        val fullCorrModel = ManualCorrectionModel.fit(fullCorrRows)

        // Evening carb load helper for meal-stratified residual resampling in Gate 0
        fun eveningCarbsForNight(n: NightRecord): Double =
            n.mealEvents.filter { it.timestampMs < n.sleepStartMs }.sumOf { it.carbsGrams }
        val medianEveCarbs = Gate0Scorer.quantile(nights.map { eveningCarbsForNight(it) }, 0.50)

        // 4-Fold Leave-One-Week-Out Cross-Validation (ZERO leakage from held-out week!)
        val folds = NightDatasetBuilder.createFourWeeklyFolds(nights.size)
        val policyP0 = PolicyConfig(
            name = "P0",
            replayManualOverrides = replayManualOverrides,
            manualCorrectionMode = ManualCorrectionMode.FITTED
        )
        val rescuePolicy = SyntheticRescuePolicy(fixedLatencyMin = null, gramsPerRescue = 15.0, loggedProbability = 0.25)

        val insulinFolds = mutableListOf<FoldMetricCheck>()
        val smbFolds = mutableListOf<FoldMetricCheck>()
        val autoFolds = mutableListOf<FoldMetricCheck>()
        val meanBgFolds = mutableListOf<FoldMetricCheck>()
        val nadirHrFolds = mutableListOf<FoldMetricCheck>()
        val l1RateFolds = mutableListOf<FoldMetricCheck>()
        val agpMedianFolds = mutableListOf<FoldMetricCheck>()

        // Pooled night-level coverage tracking across all 28 held-out nights
        var nightMeanCovered = 0
        var nightInsCovered = 0
        var nightSmbCovered = 0
        val pooledObsAgp = Array(16) { mutableListOf<Double>() }
        val pooledSimAgp = Array(16) { mutableListOf<Double>() }

        for (fold in folds) {
            val trainFeatures = fold.trainIndices.map { allFeatures[it] }
            val trainNights = fold.trainIndices.map { nights[it] }
            val testNights = fold.testIndices.map { nights[it] }
            val testContexts = fold.testIndices.map { allContexts[it] }

            // Strictly fit 6h PEM body model & manual correction rule on the 21 training nights ONLY!
            val foldBodyFit = BodyIdentifier.fitPem(trainFeatures, nominalIsfMgdl = nomIsf, nominalCsfMgdlPerG = nomCsf)
            val foldCorrModel = ManualCorrectionModel.fit(
                ManualCorrectionModel.extractTrainingRows(trainNights, dataset)
            )
            // Meal-stratified training residual pools (heavy vs light/medium evening dinner)
            val allTrainRes = fold.trainIndices.map { foldBodyFit.cleanedResidualsByNight[it]!! }
            val heavyTrainRes = fold.trainIndices.filter { eveningCarbsForNight(nights[it]) > medianEveCarbs }
                .map { foldBodyFit.cleanedResidualsByNight[it]!! }.ifEmpty { allTrainRes }
            val lightTrainRes = fold.trainIndices.filter { eveningCarbsForNight(nights[it]) <= medianEveCarbs }
                .map { foldBodyFit.cleanedResidualsByNight[it]!! }.ifEmpty { allTrainRes }

            // Simulate M = replicatesPerFold held-out weeks in parallel
            data class ReplicateWeekOut(
                val repIdx: Int,
                val rollouts: List<EveningRolloutResult>
            )

            val repResults = IntStream.range(0, replicatesPerFold).parallel().mapToObj { r ->
                val outerIdx = fold.foldIndex * 1000 + r
                val bodyDraw = foldBodyFit.samplePosterior(seed, outerIdx)
                val rollouts = testContexts.mapIndexed { slotIdx, ctx ->
                    val pool = if (eveningCarbsForNight(ctx.night) > medianEveCarbs) heavyTrainRes else lightTrainRes
                    val uPick = Philox32.uniform01(seed, outerIdx, r, slotIdx, 0, CH_RESIDUAL_NIGHT_PICK)
                    val pickIdx = (uPick * pool.size).toInt().coerceIn(0, pool.size - 1)
                    val resTraj = pool[pickIdx]
                    ClosedLoopSimulator.simulateEvening(
                        ctx = ctx,
                        bodyParams = bodyDraw,
                        residualTrajectory = resTraj,
                        manualCorrModel = foldCorrModel,
                        rescuePolicy = rescuePolicy,
                        policy = policyP0,
                        seed = seed,
                        outerIdx = outerIdx,
                        innerIdx = r,
                        nightSlot = slotIdx,
                        carbErrorSigma = 0.15
                    )
                }
                ReplicateWeekOut(r, rollouts)
            }.toList().sortedBy { it.repIdx }

            // Observed weekly metrics for the 7 held-out nights
            val obsIns = testNights.map { it.observedMetrics.totalInsulinUnits }.average()
            val obsSmb = testNights.map { it.observedMetrics.smbCount.toDouble() }.average()
            val obsAuto = testNights.map { it.observedMetrics.automationTriggerCount.toDouble() }.average()
            val obsMeanMmol = testNights.map { it.observedMetrics.overnightMeanMgdl / Constants.MMOLL_TO_MGDL }.filter { !it.isNaN() }.average()
            val obsNadirHr = testNights.map { it.observedMetrics.overnightNadirHour }.filter { !it.isNaN() }.average()
            val obsL1Pct = 100.0 * testNights.count { it.observedMetrics.hasL1Hypo } / testNights.size
            val obsAgpMed = testNights.flatMap { it.observedMetrics.halfHourlyAgpMgdl }.filter { !it.isNaN() }
                .let { Gate0Scorer.quantile(it, 0.50) / Constants.MMOLL_TO_MGDL }

            // Simulated weekly distributions across replicates
            val simInsList = repResults.map { rep -> rep.rollouts.map { it.metrics.totalInsulinUnits }.average() }
            val simSmbList = repResults.map { rep -> rep.rollouts.map { it.metrics.smbCount.toDouble() }.average() }
            val simAutoList = repResults.map { rep -> rep.rollouts.map { it.metrics.automationTriggerCount.toDouble() }.average() }
            val simMeanList = repResults.map { rep -> rep.rollouts.map { it.metrics.overnightMeanMgdl / Constants.MMOLL_TO_MGDL }.average() }
            val simNadirList = repResults.map { rep -> rep.rollouts.map { it.metrics.overnightNadirHour }.average() }
            val simL1List = repResults.map { rep -> 100.0 * rep.rollouts.count { it.metrics.hasL1Hypo } / rep.rollouts.size }
            val simAgpMedList = repResults.map { rep ->
                val allPts = rep.rollouts.flatMap { it.metrics.halfHourlyAgpMgdl }.filter { !it.isNaN() }
                Gate0Scorer.quantile(allPts, 0.50) / Constants.MMOLL_TO_MGDL
            }

            fun makeCheck(obs: Double, sim: List<Double>) = FoldMetricCheck(
                foldIndex = fold.foldIndex,
                observed = obs,
                simP10 = Gate0Scorer.quantile(sim, 0.10),
                simP50 = Gate0Scorer.quantile(sim, 0.50),
                simP90 = Gate0Scorer.quantile(sim, 0.90)
            )

            insulinFolds.add(makeCheck(obsIns, simInsList))
            smbFolds.add(makeCheck(obsSmb, simSmbList))
            autoFolds.add(makeCheck(obsAuto, simAutoList))
            meanBgFolds.add(makeCheck(obsMeanMmol, simMeanList))
            nadirHrFolds.add(makeCheck(obsNadirHr, simNadirList))
            l1RateFolds.add(makeCheck(obsL1Pct, simL1List))
            agpMedianFolds.add(makeCheck(obsAgpMed, simAgpMedList))

            // Night-level coverage & half-hourly AGP pooling
            for (slotIdx in testNights.indices) {
                val obsN = testNights[slotIdx].observedMetrics
                val simForNight = repResults.map { it.rollouts[slotIdx].metrics }
                val nMeanP10 = Gate0Scorer.quantile(simForNight.map { it.overnightMeanMgdl }, 0.10)
                val nMeanP90 = Gate0Scorer.quantile(simForNight.map { it.overnightMeanMgdl }, 0.90)
                if (!obsN.overnightMeanMgdl.isNaN() && obsN.overnightMeanMgdl in (nMeanP10 - 1e-6)..(nMeanP90 + 1e-6)) {
                    nightMeanCovered++
                }
                val nInsP10 = Gate0Scorer.quantile(simForNight.map { it.totalInsulinUnits }, 0.10)
                val nInsP90 = Gate0Scorer.quantile(simForNight.map { it.totalInsulinUnits }, 0.90)
                if (obsN.totalInsulinUnits in (nInsP10 - 1e-6)..(nInsP90 + 1e-6)) {
                    nightInsCovered++
                }
                val nSmbP10 = Gate0Scorer.quantile(simForNight.map { it.smbCount.toDouble() }, 0.10)
                val nSmbP90 = Gate0Scorer.quantile(simForNight.map { it.smbCount.toDouble() }, 0.90)
                if (obsN.smbCount.toDouble() in (nSmbP10 - 1e-6)..(nSmbP90 + 1e-6)) {
                    nightSmbCovered++
                }
                for (k in 0..15) {
                    val vObs = obsN.halfHourlyAgpMgdl[k]
                    if (!vObs.isNaN()) pooledObsAgp[k].add(vObs / Constants.MMOLL_TO_MGDL)
                    for (m in simForNight) {
                        val vSim = m.halfHourlyAgpMgdl[k]
                        if (!vSim.isNaN()) pooledSimAgp[k].add(vSim / Constants.MMOLL_TO_MGDL)
                    }
                }
            }
        }

        val summaries = listOf(
            Gate0Scorer.scoreMetric("total_insulin_1800_0730_U", insulinFolds),
            Gate0Scorer.scoreMetric("smb_count_1800_0730", smbFolds),
            Gate0Scorer.scoreMetric("automation_triggers_1800_0730", autoFolds),
            Gate0Scorer.scoreMetric("overnight_mean_cgm_mmol", meanBgFolds),
            Gate0Scorer.scoreMetric("overnight_agp_median_mmol", agpMedianFolds),
            Gate0Scorer.scoreMetric("overnight_nadir_hour", nadirHrFolds),
            Gate0Scorer.scoreMetric("overnight_l1_night_rate_pct", l1RateFolds)
        )

        val agpSlots = (0..15).map { k ->
            val totalMin = k * 30
            val label = "%02d:%02d".format(totalMin / 60, totalMin % 60)
            AgpSlotComparison(
                timeLabel = label,
                obsP25Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledObsAgp[k], 0.25)),
                obsP50Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledObsAgp[k], 0.50)),
                obsP75Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledObsAgp[k], 0.75)),
                simP10Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledSimAgp[k], 0.10)),
                simP50Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledSimAgp[k], 0.50)),
                simP90Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledSimAgp[k], 0.90)),
                simIqrP25Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledSimAgp[k], 0.25)),
                simIqrP75Mmol = Gate0Scorer.r2(Gate0Scorer.quantile(pooledSimAgp[k], 0.75))
            )
        }

        val driftHourly = linkedMapOf<String, Double>()
        for (h in listOf(18, 19, 20, 21, 22, 23, 0, 1, 2, 3, 4, 5, 6, 7)) {
            driftHourly["%02d:00".format(h)] = Gate0Scorer.r2(fullBodyFit.params.drift5mAtHour(h.toDouble()) * 12.0)
        }

        val maxAgpErr = agpSlots.maxOfOrNull { abs(it.simP50Mmol - it.obsP50Mmol) } ?: 0.0
        val insSum = summaries.first { it.metric == "total_insulin_1800_0730_U" }
        val meanSum = summaries.first { it.metric == "overnight_mean_cgm_mmol" }
        val l1Sum = summaries.first { it.metric == "overnight_l1_night_rate_pct" }
        val centerAcc = Gate0Scorer.evaluateCenterAccuracy(
            obsInsulinU = insSum.pooledObservedMean,
            simInsulinP50U = insSum.pooledSimP50Mean,
            obsMeanMmol = meanSum.pooledObservedMean,
            simMeanP50Mmol = meanSum.pooledSimP50Mean,
            maxAgpMedianErrMmol = maxAgpErr,
            obsL1Pct = l1Sum.pooledObservedMean,
            simL1P50Pct = l1Sum.pooledSimP50Mean,
            isfRefMgdl = fullBodyFit.params.isfTrueMgdlPerU,
            isfLowerBoundMgdl = 16.0
        )

        val report = Gate0Report(
            numNights = nights.size,
            replicatesPerFold = replicatesPerFold,
            replayManualOverrides = replayManualOverrides,
            overallPassed = summaries.all { it.passed } && centerAcc.allPassed,
            centerAccuracy = centerAcc,
            pem6hRmseMgdl = Gate0Scorer.r2(fullBodyFit.pem6hRmseMgdl),
            fullBodyParams = fullBodyFit.params,
            identifiability = fullBodyFit.identifiability,
            excisedRescuesCount = fullBodyFit.excisedRescues.size,
            excisedRescues = fullBodyFit.excisedRescues,
            residualSdMgdlPer5m = Gate0Scorer.r2(fullBodyFit.residualSdMgdlPer5m),
            residualLag1Autocorr = Gate0Scorer.r3(fullBodyFit.residualLag1Autocorr),
            manualCorrectionModel = fullCorrModel,
            metricSummaries = summaries,
            nightLevelCoverage = NightLevelCoverage(
                totalNights = nights.size,
                overnightMeanCoveragePct = Gate0Scorer.r2(100.0 * nightMeanCovered / nights.size),
                totalInsulinCoveragePct = Gate0Scorer.r2(100.0 * nightInsCovered / nights.size),
                smbCountCoveragePct = Gate0Scorer.r2(100.0 * nightSmbCovered / nights.size)
            ),
            halfHourlyAgp = agpSlots,
            circadianDriftHourlyMgdlPerHr = driftHourly
        )
        if (!outPath.isNullOrBlank()) {
            File(outPath).writeText(json.encodeToString(report))
        }
        return report
    }
}
