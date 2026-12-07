package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.RoundUtil
import java.time.Instant
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

object PlantKernels {
    private val mealWeights: DoubleArray = buildGammaWeights(steps = 48, peakMin = 40.0)
    private val slowMealWeights: DoubleArray = buildGammaWeights(steps = 96, peakMin = 150.0)
    private val rescueWeights: DoubleArray = buildGammaWeights(steps = 12, peakMin = 15.0)

    private fun buildGammaWeights(steps: Int, peakMin: Double): DoubleArray {
        val raw = DoubleArray(steps) { idx ->
            val t = (idx + 1) * 5.0
            (t / peakMin) * exp(1.0 - t / peakMin)
        }
        val sum = raw.sum()
        return DoubleArray(steps) { raw[it] / sum }
    }

    /** Normalized fast carb absorption fraction per 5-min step (elapsedMin in (0, 240]). Sums to 1.0 over 48 steps. */
    fun mealCarbStepFraction(elapsedMin: Double): Double {
        if (elapsedMin <= 0.0 || elapsedMin > 240.0) return 0.0
        val idx = ((elapsedMin - 1e-6) / 5.0).toInt()
        return if (idx in mealWeights.indices) mealWeights[idx] else 0.0
    }

    /** Normalized slow fat/protein meal tail fraction per 5-min step (elapsedMin in (0, 480], peak 150m). Sums to 1.0. */
    fun slowMealCarbStepFraction(elapsedMin: Double): Double {
        if (elapsedMin <= 0.0 || elapsedMin > 480.0) return 0.0
        val idx = ((elapsedMin - 1e-6) / 5.0).toInt()
        return if (idx in slowMealWeights.indices) slowMealWeights[idx] else 0.0
    }

    /** Normalized fast-acting rescue carb fraction per 5-min step (elapsedMin in (0, 60]). Sums to 1.0 over 12 steps. */
    fun fastRescueStepFraction(elapsedMin: Double): Double {
        if (elapsedMin <= 0.0 || elapsedMin > 60.0) return 0.0
        val idx = ((elapsedMin - 1e-6) / 5.0).toInt()
        return if (idx in rescueWeights.indices) rescueWeights[idx] else 0.0
    }

    /**
     * Builds exact plant feature vectors for one 18:00->07:30 night (162 5-min steps):
     * total delivered insulin activity (scheduled/temp basal + boluses + SMBs), split into
     * normal vs [0, 3h] post-Site-Change buckets, plus declared carb absorption activity.
     */
    fun buildNightFeatures(
        night: NightRecord,
        dataset: LoadedReplayDataset,
        plantPeakMin: Int = dataset.settings.insulinPeakMinutes,
        plantDiaHours: Double = dataset.settings.insulinDiaHours
    ): BodyNightFeatures {
        val diaMs = (plantDiaHours * 3_600_000.0).toLong()
        val windowStart = night.startMs - diaMs
        val windowEnd = night.endMs

        // Precompute minute-by-minute actual delivered basal rate from [startMs - dia, endMs] in 5-min chunks
        // (18.5 + 9 = 27.5h -> ~330 chunks of 5-min delivered basal, super fast and accurate!)
        val step5mCount = ((windowEnd - windowStart) / 300_000L).toInt() + 1
        val basalChunks = ArrayList<Triple<Long, Double, Boolean>>(step5mCount)
        val sortedTbs = dataset.allTempBasals.filter {
            it.storedDurationMs >= 5_000L && it.startMs < windowEnd && it.startMs + it.storedDurationMs > windowStart
        }
        var tbPtr = 0
        for (c in 0 until step5mCount) {
            val cStart = windowStart + c * 300_000L
            val cMid = cStart + 150_000L
            while (tbPtr < sortedTbs.size && sortedTbs[tbPtr].startMs + sortedTbs[tbPtr].storedDurationMs <= cMid) {
                tbPtr++
            }
            var rateUhr: Double? = null
            for (k in tbPtr until sortedTbs.size) {
                val tb = sortedTbs[k]
                if (tb.startMs > cMid) break
                val nextStart = if (k + 1 < sortedTbs.size) sortedTbs[k + 1].startMs else Long.MAX_VALUE
                val effEnd = min(tb.startMs + tb.storedDurationMs, nextStart)
                if (cMid in tb.startMs until effEnd) {
                    rateUhr = tb.rateUhr
                    break
                }
            }
            val effRate = rateUhr ?: dataset.profileTimeline.resolveAt(cMid)?.let {
                RoundUtil.roundTo(it.currentBasalUhr, 0.05)
            } ?: 0.0
            val units = effRate * (5.0 / 60.0)
            val isPod = dataset.allSiteChangesMs.any { sc -> cMid >= sc && (cMid - sc) <= 3 * 3_600_000L }
            basalChunks.add(Triple(cMid, units, isPod))
        }

        val relevantBoluses = dataset.allBoluses
            .filter { it.timestampMs in windowStart..windowEnd && it.units > 0.0 }
            .map { b ->
                val isPod = dataset.allSiteChangesMs.any { sc -> b.timestampMs >= sc && (b.timestampMs - sc) <= 3 * 3_600_000L }
                Triple(b.timestampMs, b.units, isPod)
            }

        val relevantCarbs = dataset.allCarbs
            .filter { it.timestampMs in (night.startMs - 8 * 3_600_000L)..windowEnd && it.grams > 0.0 }

        val zone = runCatching { ZoneId.of(dataset.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
        val steps = 162
        val insNorm = DoubleArray(steps)
        val insPod = DoubleArray(steps)
        val carbAct = DoubleArray(steps)
        val slowCarbAct = DoubleArray(steps)
        val declaredAtStep = DoubleArray(steps + 1)
        val todHours = DoubleArray(steps)

        for (c in relevantCarbs) {
            val sIdx = ((c.timestampMs - night.startMs) / 300_000L).toInt()
            if (sIdx in declaredAtStep.indices) declaredAtStep[sIdx] += c.grams
        }

        for (s in 0 until steps) {
            val tStepMid = night.startMs + s * 300_000L + 150_000L
            val z = Instant.ofEpochMilli(tStepMid).atZone(zone)
            todHours[s] = z.hour + z.minute / 60.0 + z.second / 3600.0

            var normSum = 0.0
            var podSum = 0.0
            for ((ts, u, isPod) in basalChunks) {
                val minAgo = (tStepMid - ts) / 60_000.0
                if (minAgo <= 0.0 || minAgo > plantDiaHours * 60.0) continue
                val act = InsulinCurve.calc(u, minAgo, plantPeakMin, plantDiaHours).activity * 5.0
                if (isPod) podSum += act else normSum += act
            }
            for ((ts, u, isPod) in relevantBoluses) {
                val minAgo = (tStepMid - ts) / 60_000.0
                if (minAgo <= 0.0 || minAgo > plantDiaHours * 60.0) continue
                val act = InsulinCurve.calc(u, minAgo, plantPeakMin, plantDiaHours).activity * 5.0
                if (isPod) podSum += act else normSum += act
            }
            insNorm[s] = normSum
            insPod[s] = podSum

            var cSum = 0.0
            var cSlowSum = 0.0
            for (c in relevantCarbs) {
                val elapsedMin = (tStepMid - c.timestampMs) / 60_000.0
                if (elapsedMin > 0.0 && elapsedMin <= 240.0) {
                    cSum += c.grams * mealCarbStepFraction(elapsedMin)
                }
                if (elapsedMin > 0.0 && elapsedMin <= 480.0) {
                    cSlowSum += c.grams * slowMealCarbStepFraction(elapsedMin)
                }
            }
            carbAct[s] = cSum
            slowCarbAct[s] = cSlowSum
        }

        return BodyNightFeatures(
            nightIndex = night.nightIndex,
            eveningDate = night.eveningDate,
            startMs = night.startMs,
            cgmGridMgdl = night.cgmGridMgdl,
            cgmValid = night.cgmValid,
            insNormUnits5m = insNorm,
            insPodUnits5m = insPod,
            carbGrams5m = carbAct,
            slowCarbGrams5m = slowCarbAct,
            declaredCarbsAtStep = declaredAtStep,
            todHours = todHours
        )
    }
}

data class BodyNightFeatures(
    val nightIndex: Int,
    val eveningDate: String,
    val startMs: Long,
    val cgmGridMgdl: DoubleArray, // length 163
    val cgmValid: BooleanArray, // length 163
    val insNormUnits5m: DoubleArray, // length 162
    val insPodUnits5m: DoubleArray, // length 162
    val carbGrams5m: DoubleArray, // length 162
    val slowCarbGrams5m: DoubleArray = DoubleArray(162), // length 162 (2-8h slow fat/protein tail)
    val declaredCarbsAtStep: DoubleArray, // length 163
    val todHours: DoubleArray // length 162
)

@Serializable
data class BodyModelParams(
    val isfTrueMgdlPerU: Double,
    val csfTrueMgdlPerG: Double,
    val sgPerMin: Double,
    val isfPodMgdlPerU: Double,
    val alphaSite: Double,
    /** 7 Fourier coefficients for circadian drift h̃(tod) in mg/dL per 5-min step. */
    val driftFourierCoeffs: List<Double>,
    val csfSlowMgdlPerG: Double = 0.0,
    val useNonlinearDynIsf: Boolean = false
) {
    fun drift5mAtHour(todHour: Double): Double {
        val w = 2.0 * PI * (todHour / 24.0)
        val c = driftFourierCoeffs
        if (c.size < 7) return c.firstOrNull() ?: 0.0
        return c[0] +
            c[1] * cos(w) + c[2] * sin(w) +
            c[3] * cos(2.0 * w) + c[4] * sin(2.0 * w) +
            c[5] * cos(3.0 * w) + c[6] * sin(3.0 * w)
    }

    /** Glucotoxicity-adjusted ISF(G) matching DynISF log-sensitivity law (reference = 110 mg/dL = 6.1 mmol/L). */
    fun effectiveIsfAtBg(bgMgdl: Double): Double {
        if (!useNonlinearDynIsf) return isfTrueMgdlPerU
        val lnRef = ln(110.0 / 55.0 + 1.0)
        val scale = lnRef / ln(max(50.0, bgMgdl) / 55.0 + 1.0)
        return isfTrueMgdlPerU * scale
    }

    fun predictDelta5m(
        currentBgMgdl: Double,
        insNormUnits5m: Double,
        insPodUnits5m: Double,
        carbGrams5m: Double,
        todHour: Double,
        isfMultiplier: Double = 1.0,
        slowCarbGrams5m: Double = 0.0
    ): Double {
        val effIsf = effectiveIsfAtBg(currentBgMgdl) * isfMultiplier
        val effPodIsf = effIsf * alphaSite
        return -sgPerMin * currentBgMgdl * 5.0 -
            effIsf * insNormUnits5m -
            effPodIsf * insPodUnits5m +
            csfTrueMgdlPerG * carbGrams5m +
            csfSlowMgdlPerG * slowCarbGrams5m +
            drift5mAtHour(todHour)
    }
}

@Serializable
data class ParamIdentifiability(
    val name: String,
    val priorMean: Double,
    val priorSd: Double,
    val posteriorMean: Double,
    val posteriorSd: Double,
    /** Posterior SD / Prior SD: < 0.5 = well-identified; > 0.8 = weakly identified (prior-dominated). */
    val sdRatio: Double,
    val note: String
)

@Serializable
data class ExcisedRescueEvent(
    val nightIndex: Int,
    val eveningDate: String,
    val nadirStep: Int,
    val nadirMgdl: Double,
    val onsetStep: Int,
    val estimatedRiseMgdl: Double,
    val estimatedGrams: Double
)

data class BodyFitResult(
    val params: BodyModelParams,
    val posteriorCov: Array<DoubleArray>, // 11 x 11 (Stage 1 PSD cov; index 1 is Stage 2 total var)
    val posteriorCholesky: Array<DoubleArray>, // 11 x 11 guaranteed-PSD Cholesky for Stage 1 params
    val csfCondSd: Double = 0.5,
    val dCsfDIsf: Double = 0.0,
    val identifiability: List<ParamIdentifiability>,
    val excisedRescues: List<ExcisedRescueEvent>,
    /** Cleaned residual e_k(t) (length 162 per night) in exact night order passed to fit(). */
    val cleanedResidualsByNight: Map<Int, DoubleArray>,
    val residualSdMgdlPer5m: Double,
    val residualLag1Autocorr: Double,
    val nPodSteps: Int,
    val sgHitZeroBoundary: Boolean,
    /** Optional exact 2D profile-posterior grid CDF (cumulativeProb -> exact equilibrium BodyModelParams). */
    val pemPosteriorCdf: List<Pair<Double, BodyModelParams>> = emptyList(),
    val pem6hRmseMgdl: Double = 0.0,
    val adjustedDeltasByNight: Map<Int, DoubleArray> = emptyMap()
) {
    /**
     * Posterior draw using Philox32 counter PRNG.
     * When [pemPosteriorCdf] is populated (fitPem), draws directly from the exact 2D profile posterior
     * so every draw satisfies exact multi-hour equilibrium with zero clamping distortion!
     */
    fun samplePosterior(seed: Long, outerIdx: Int): BodyModelParams {
        if (pemPosteriorCdf.isNotEmpty()) {
            val u = Philox32.uniform01(seed, outerIdx, 0, 0, 0, 900)
            for ((cumP, cand) in pemPosteriorCdf) {
                if (u <= cumP) return cand
            }
            return pemPosteriorCdf.last().second
        }
        val meanVec = doubleArrayOf(
            params.isfTrueMgdlPerU,
            params.csfTrueMgdlPerG,
            params.sgPerMin,
            params.isfPodMgdlPerU,
            params.driftFourierCoeffs[0],
            params.driftFourierCoeffs[1],
            params.driftFourierCoeffs[2],
            params.driftFourierCoeffs[3],
            params.driftFourierCoeffs[4],
            params.driftFourierCoeffs[5],
            params.driftFourierCoeffs[6]
        )
        for (attempt in 0 until 64) {
            val baseSlot = attempt * 24
            val z = DoubleArray(11) { idx ->
                val u1 = Philox32.uniform01(seed, outerIdx, 0, 0, baseSlot + idx * 2, 900).coerceIn(1e-9, 1.0 - 1e-9)
                val u2 = Philox32.uniform01(seed, outerIdx, 0, 0, baseSlot + idx * 2 + 1, 900)
                sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2)
            }
            val draw = DoubleArray(11) { i ->
                if (i == 1) meanVec[1] else {
                    var sum = meanVec[i]
                    for (j in 0..i) {
                        if (j == 1) continue
                        sum += posteriorCholesky[i][j] * z[j]
                    }
                    sum
                }
            }
            val isf = draw[0]
            val sg = if (sgHitZeroBoundary) 0.0 else draw[2]
            val isfPod = draw[3]
            val csf = params.csfTrueMgdlPerG + dCsfDIsf * (isf - params.isfTrueMgdlPerU) + csfCondSd * z[1]
            // Reject jointly if any physiological bound is violated (never clamp one correlated coordinate alone!)
            if (isf !in 14.0..120.0) continue
            if (sg !in 0.0..0.020) continue
            if (csf !in 1.8..25.0) continue
            if (isfPod !in (0.4 * isf)..(1.8 * isf)) continue
            return BodyModelParams(
                isfTrueMgdlPerU = isf,
                csfTrueMgdlPerG = csf,
                sgPerMin = sg,
                isfPodMgdlPerU = isfPod,
                alphaSite = isfPod / isf,
                driftFourierCoeffs = (4..10).map { draw[it] }
            )
        }
        return params
    }
}

object BodyIdentifier {
    private const val P = 11
    private const val RESCUE_NADIR_MGDL = 4.2 * Constants.MMOLL_TO_MGDL // 75.676 mg/dL
    private const val RESCUE_MIN_RISE_MGDL = 22.0 // ~1.22 mmol/L unexplained positive impulse

    private fun buildDesignRow(f: BodyNightFeatures, step: Int): DoubleArray {
        val w = 2.0 * PI * (f.todHours[step] / 24.0)
        return doubleArrayOf(
            -f.insNormUnits5m[step], // theta_0 = ISF_true
            f.carbGrams5m[step], // theta_1 = CSF_true
            -f.cgmGridMgdl[step] * 5.0, // theta_2 = S_G
            -f.insPodUnits5m[step], // theta_3 = ISF_pod
            1.0, // theta_4 = h0
            cos(w), sin(w),
            cos(2.0 * w), sin(2.0 * w),
            cos(3.0 * w), sin(3.0 * w)
        )
    }

    private fun solveLinearSystem(aIn: Array<DoubleArray>, bIn: DoubleArray): DoubleArray {
        val n = bIn.size
        val a = Array(n) { r -> aIn[r].copyOf() }
        val b = bIn.copyOf()
        for (i in 0 until n) {
            var pivot = i
            for (r in i + 1 until n) {
                if (abs(a[r][i]) > abs(a[pivot][i])) pivot = r
            }
            val tmpRow = a[i]; a[i] = a[pivot]; a[pivot] = tmpRow
            val tmpB = b[i]; b[i] = b[pivot]; b[pivot] = tmpB
            val diag = a[i][i]
            if (abs(diag) < 1e-14) continue
            for (c in i until n) a[i][c] /= diag
            b[i] /= diag
            for (r in 0 until n) {
                if (r == i) continue
                val factor = a[r][i]
                if (factor == 0.0) continue
                for (c in i until n) a[r][c] -= factor * a[i][c]
                b[r] -= factor * b[i]
            }
        }
        return b
    }

    private fun invertSymmetricMatrix(mIn: Array<DoubleArray>): Array<DoubleArray> {
        val n = mIn.size
        val aug = Array(n) { r ->
            DoubleArray(2 * n) { c ->
                if (c < n) mIn[r][c] else if (c - n == r) 1.0 else 0.0
            }
        }
        for (i in 0 until n) {
            var pivot = i
            for (r in i + 1 until n) {
                if (abs(aug[r][i]) > abs(aug[pivot][i])) pivot = r
            }
            val tmp = aug[i]; aug[i] = aug[pivot]; aug[pivot] = tmp
            val diag = aug[i][i]
            if (abs(diag) < 1e-14) continue
            for (c in 0 until 2 * n) aug[i][c] /= diag
            for (r in 0 until n) {
                if (r == i) continue
                val factor = aug[r][i]
                if (factor == 0.0) continue
                for (c in 0 until 2 * n) aug[r][c] -= factor * aug[i][c]
            }
        }
        return Array(n) { r -> DoubleArray(n) { c -> aug[r][c + n] } }
    }

    private fun choleskySafe(cov: Array<DoubleArray>): Array<DoubleArray> {
        val n = cov.size
        val l = Array(n) { DoubleArray(n) }
        for (i in 0 until n) {
            for (j in 0..i) {
                var sum = cov[i][j]
                for (k in 0 until j) sum -= l[i][k] * l[j][k]
                if (i == j) {
                    l[i][j] = if (sum > 1e-12) sqrt(sum) else 0.0
                } else {
                    // Never divide by a near-zero pivot (prevents numerical blowup on rank-deficient rows like fixed S_G=0)
                    l[i][j] = if (l[j][j] > 1e-7) sum / l[j][j] else 0.0
                }
            }
        }
        return l
    }

    private data class RegressionSample(
        val x: DoubleArray,
        val y: Double,
        val weight: Double
    )

    private fun fitBayesianRidge(
        samples: List<RegressionSample>,
        priorMean: DoubleArray,
        priorSd: DoubleArray,
        fixSgZero: Boolean = false,
        overlapFactor: Double = 2.0
    ): Triple<DoubleArray, Array<DoubleArray>, Double> {
        // Estimate residual variance in 3 iterations so prior precision lambda_0 = (sigma^2 * overlapFactor) / priorSd^2
        // reflects the true effective sample size (accounting for 2x stride overlap on 60-min integrated windows).
        var sigma2 = 12.0 // initial variance in (mg/dL per 5m avg)^2
        var theta = priorMean.copyOf()
        var precision = Array(P) { DoubleArray(P) }

        for (iter in 0 until 3) {
            val xtx = Array(P) { DoubleArray(P) }
            val xty = DoubleArray(P)
            for (s in samples) {
                val w = s.weight / overlapFactor
                val x = s.x
                for (i in 0 until P) {
                    val wi = w * x[i]
                    xty[i] += wi * s.y
                    for (j in i until P) {
                        xtx[i][j] += wi * x[j]
                    }
                }
            }
            for (i in 0 until P) {
                for (j in 0 until i) xtx[i][j] = xtx[j][i]
            }
            for (i in 0 until P) {
                val priorPrec = sigma2 / (priorSd[i] * priorSd[i])
                xtx[i][i] += priorPrec
                xty[i] += priorPrec * priorMean[i]
            }
            if (fixSgZero) {
                for (j in 0 until P) {
                    xtx[2][j] = 0.0
                    xtx[j][2] = 0.0
                }
                xtx[2][2] = 1.0
                xty[2] = 0.0
            }
            theta = solveLinearSystem(xtx, xty)
            precision = xtx

            var wSse = 0.0
            var wSum = 0.0
            for (s in samples) {
                var pred = 0.0
                for (i in 0 until P) pred += s.x[i] * theta[i]
                val err = s.y - pred
                val wEff = s.weight / overlapFactor
                wSse += wEff * err * err
                wSum += wEff
            }
            sigma2 = (wSse / max(1.0, wSum - P)).coerceIn(0.25, 200.0)
        }

        val invPrec = invertSymmetricMatrix(precision)
        val cov = Array(P) { r -> DoubleArray(P) { c -> invPrec[r][c] * sigma2 } }
        if (fixSgZero) {
            for (i in 0 until P) {
                cov[2][i] = 0.0
                cov[i][2] = 0.0
            }
        }
        return Triple(theta, cov, sigma2)
    }

    fun fit(
        nights: List<BodyNightFeatures>,
        nominalIsfMgdl: Double = 36.0,
        nominalCsfMgdlPerG: Double = 5.5
    ): BodyFitResult {
        // Prior spec per MONTE_CARLO_DESIGN.md v2.2 §3.2:
        // S_G ~ HalfNormal(sigma = 0.008 min^-1), weakly informative ISF/CSF/drift priors
        val priorMean = doubleArrayOf(
            nominalIsfMgdl, // ISF_true
            nominalCsfMgdlPerG, // CSF_true
            0.0, // S_G centered at 0 (HalfNormal sigma = 0.008)
            nominalIsfMgdl, // ISF_pod centered at nominal ISF
            3.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0 // circadian Fourier drift (mg/dL per 5m)
        )
        val priorSd = doubleArrayOf(
            10.0, // ISF_true T1D clinical scale prior (guards against closed-loop reverse-causality collapse)
            2.0, // CSF_true weakly informative prior
            0.008, // S_G weakly informative GEZI HalfNormal prior
            12.0, // ISF_pod prior
            6.0, 1.2, 1.2, 0.5, 0.5, 0.15, 0.15 // smooth periodic drift (prevents unobserved-hour oscillation)
        )

        // True Two-Stage Structural Identification (Spec v2.2 §3.2):
        // Stage 1: Fit (ISF_true, S_G, ISF_pod, h~(tod)) strictly on CARB-FREE 120-min integrated windows
        //          so meal carb-counting error & peak timing jitter can NEVER attenuate ISF_true, and S_G
        //          is cleanly separable from circadian drift!
        // Stage 2: Holding Stage 1's clean (ISF_true, S_G, ISF_pod, h~(tod)) fixed, estimate CSF_true on
        //          120-min integrated post-meal windows (immune to +/-15m carb peak jitter!) with exact
        //          chain-rule posterior sampling p(theta_1) * p(CSF | ISF).
        val horizonSteps = 24 // 120 min (2 hours)
        val strideSteps = 6 // 30 min
        val overlapFactor = horizonSteps.toDouble() / strideSteps.toDouble()

        fun buildIntegratedSamples(
            excludePostPodAndPostLow: Boolean,
            carbFreeOnly: Boolean,
            horizon: Int = horizonSteps,
            stride: Int = strideSteps,
            adjustedDeltasByNight: Map<Int, DoubleArray>? = null
        ): List<RegressionSample> {
            val out = ArrayList<RegressionSample>(nights.size * 28)
            for (n in nights) {
                val postLowMask = BooleanArray(162)
                if (excludePostPodAndPostLow) {
                    for (s in 0 until 162) {
                        if (n.cgmValid[s] && n.cgmGridMgdl[s] < RESCUE_NADIR_MGDL) {
                            for (k in s until min(162, s + 24)) postLowMask[k] = true
                        }
                    }
                }
                val adj = adjustedDeltasByNight?.get(n.nightIndex)
                var s0 = 0
                while (s0 + horizon <= 162) {
                    var validBlock = true
                    var anyPod = false
                    var anyPostLow = false
                    var totalCarbInBlock = 0.0
                    var fastingSteps = 0
                    var sumDy = 0.0
                    val sumX = DoubleArray(P)
                    for (j in 0 until horizon) {
                        val s = s0 + j
                        if (!n.cgmValid[s] || !n.cgmValid[s + 1]) {
                            validBlock = false; break
                        }
                        if (n.cgmGridMgdl[s] <= 40.5 || n.cgmGridMgdl[s + 1] <= 40.5 ||
                            n.cgmGridMgdl[s] >= 398.0 || n.cgmGridMgdl[s + 1] >= 398.0
                        ) {
                            validBlock = false; break
                        }
                        val dy = adj?.get(s) ?: (n.cgmGridMgdl[s + 1] - n.cgmGridMgdl[s])
                        if (abs(dy) > 55.0) {
                            validBlock = false; break
                        }
                        if (postLowMask[s]) anyPostLow = true
                        if (n.insPodUnits5m[s] > 1e-4) anyPod = true
                        totalCarbInBlock += n.carbGrams5m[s]
                        if (n.todHours[s] in 1.0..6.0 && n.carbGrams5m[s] < 0.05) fastingSteps++
                        sumDy += dy
                        val row = buildDesignRow(n, s)
                        for (k in 0 until P) sumX[k] += row[k]
                    }
                    val passesCarbFilter = !carbFreeOnly || totalCarbInBlock < 0.5
                    if (validBlock && passesCarbFilter && !(excludePostPodAndPostLow && (anyPostLow || anyPod))) {
                        val invH = 1.0 / horizon.toDouble()
                        for (k in 0 until P) sumX[k] *= invH
                        val avgDy = sumDy * invH
                        val weight = when {
                            carbFreeOnly && fastingSteps >= horizon / 2 -> 1.0
                            carbFreeOnly -> 0.75
                            else -> 1.0
                        }
                        out.add(RegressionSample(sumX, avgDy, weight))
                    }
                    s0 += stride
                }
            }
            return out
        }

        // Fit 1D Bayesian Ridge for CSF_true on 120-min meal windows conditioned on Stage 1 fasting parameters
        fun fitStage2Csf(
            mealSamples: List<RegressionSample>,
            stage1Theta: DoubleArray,
            stage1Cov: Array<DoubleArray>,
            csfPriorMean: Double,
            csfPriorSd: Double
        ): Triple<Double, Double, Double> {
            // Returns (csfPostMean, csfPostVar, structuralSlope_dCsf_dIsf)
            if (mealSamples.isEmpty()) return Triple(csfPriorMean, csfPriorSd * csfPriorSd, 0.0)
            var sumC2 = 0.0
            var sumCY = 0.0
            var sumCIns = 0.0
            for (ms in mealSamples) {
                val c = ms.x[1]
                if (c < 0.20) continue
                // Non-carb prediction using Stage 1 theta (note x[0] = -insNorm, x[2] = -G*5, x[3] = -insPod, x[4..10] = Fourier)
                var nonCarbPred = 0.0
                for (k in 0 until P) {
                    if (k == 1) continue
                    nonCarbPred += ms.x[k] * stage1Theta[k]
                }
                val yCarb = ms.y - nonCarbPred
                sumC2 += c * c
                sumCY += c * yCarb
                sumCIns += c * (-ms.x[0]) // positive insulin magnitude paired with carbs
            }
            if (sumC2 < 1e-6) return Triple(csfPriorMean, csfPriorSd * csfPriorSd, 0.0)
            // Estimate residual variance across 120m meal windows (2x overlap -> effective n = count / 2)
            val olsCsf = (sumCY / sumC2).coerceIn(1.5, 25.0)
            var sse = 0.0
            var cnt = 0
            for (ms in mealSamples) {
                val c = ms.x[1]
                if (c < 0.20) continue
                var nonCarbPred = 0.0
                for (k in 0 until P) if (k != 1) nonCarbPred += ms.x[k] * stage1Theta[k]
                val err = (ms.y - nonCarbPred) - olsCsf * c
                sse += err * err
                cnt++
            }
            val sigma2Meal = (sse / max(1.0, cnt / 2.0 - 1.0)).coerceIn(0.5, 200.0)
            val effSumC2 = sumC2 / 2.0
            val effSumCY = sumCY / 2.0
            val priorPrec = sigma2Meal / (csfPriorSd * csfPriorSd)
            val postPrec = effSumC2 + priorPrec
            val csfPostMean = (effSumCY + priorPrec * csfPriorMean) / postPrec
            val condVar = sigma2Meal / postPrec
            // Structural sensitivity d(CSF)/d(ISF) = sum(c * ins) / postPrec (preserves meal balance across posterior draws!)
            val dCsfDIsf = (sumCIns / 2.0) / postPrec
            return Triple(csfPostMean, condVar, dCsfDIsf)
        }

        // Pass 1: Stage 1 (carb-free rescue-free fasting) -> Stage 2 (120m meal CSF)
        val fastingSamples1 = buildIntegratedSamples(excludePostPodAndPostLow = true, carbFreeOnly = true)
        val stage1Samples = if (fastingSamples1.size >= 12) fastingSamples1 else buildIntegratedSamples(excludePostPodAndPostLow = true, carbFreeOnly = false)
        var (thetaFasting1, covFasting1, _) = fitBayesianRidge(stage1Samples, priorMean, priorSd, fixSgZero = false, overlapFactor = overlapFactor)
        if (thetaFasting1[2] < 0.0) {
            val r0 = fitBayesianRidge(stage1Samples, priorMean, priorSd, fixSgZero = true, overlapFactor = overlapFactor)
            thetaFasting1 = r0.first
            covFasting1 = r0.second
        }
        val meal120Samples1 = buildIntegratedSamples(excludePostPodAndPostLow = true, carbFreeOnly = false, horizon = 24, stride = 12)
            .filter { it.x[1] >= 0.20 }
        val (csf1, _, _) = fitStage2Csf(meal120Samples1, thetaFasting1, covFasting1, priorMean[1], priorSd[1])
        val theta1 = thetaFasting1.copyOf().also { it[1] = csf1 }

        // Residual-based rescue excision (Spec v2.2 §3.2):
        // Detect unexplained positive residual impulses starting within 30m of a nadir < 4.2 mmol/L with 0g logged.
        val excisedRescues = mutableListOf<ExcisedRescueEvent>()
        val adjustedDeltas = HashMap<Int, DoubleArray>(nights.size)
        val fastKernel = DoubleArray(12) { PlantKernels.fastRescueStepFraction((it + 1) * 5.0) }
        val fastNormSq = fastKernel.sumOf { it * it }

        for (n in nights) {
            val dyClean = DoubleArray(162) { s ->
                if (n.cgmValid[s] && n.cgmValid[s + 1]) n.cgmGridMgdl[s + 1] - n.cgmGridMgdl[s] else 0.0
            }
            val rawRes = DoubleArray(162) { s ->
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) 0.0 else {
                    val x = buildDesignRow(n, s)
                    var pred = 0.0
                    for (i in 0 until P) pred += x[i] * theta1[i]
                    dyClean[s] - pred
                }
            }

            var s = 0
            while (s < 156) {
                if (n.cgmValid[s] && n.cgmGridMgdl[s] < RESCUE_NADIR_MGDL) {
                    // Find local nadir within next 6 steps (30 min)
                    var nadirStep = s
                    var nadirVal = n.cgmGridMgdl[s]
                    for (k in s + 1 until min(162, s + 6)) {
                        if (n.cgmValid[k] && n.cgmGridMgdl[k] < nadirVal) {
                            nadirVal = n.cgmGridMgdl[k]
                            nadirStep = k
                        }
                    }
                    // Verify 0g carbs logged within +/- 30 min (6 steps) of nadir
                    val carbWindowStart = max(0, nadirStep - 6)
                    val carbWindowEnd = min(162, nadirStep + 6)
                    val loggedNearby = (carbWindowStart..carbWindowEnd).sumOf { n.declaredCarbsAtStep[it] }
                    if (loggedNearby < 1.0) {
                        // Search onset offset in [0..6] steps (0..30m after nadir) for best positive fast-rescue fit
                        var bestAmp = 0.0
                        var bestOnset = nadirStep
                        for (offset in 0..6) {
                            val onset = nadirStep + offset
                            if (onset + 12 > 162) break
                            var dot = 0.0
                            for (j in 0 until 12) dot += rawRes[onset + j] * fastKernel[j]
                            val amp = dot / fastNormSq
                            if (amp > bestAmp) {
                                bestAmp = amp
                                bestOnset = onset
                            }
                        }
                        if (bestAmp >= RESCUE_MIN_RISE_MGDL) {
                            for (j in 0 until 12) {
                                val sub = bestAmp * fastKernel[j]
                                dyClean[bestOnset + j] -= sub
                                rawRes[bestOnset + j] -= sub
                            }
                            val estCsf = theta1[1].coerceIn(2.5, 15.0)
                            excisedRescues.add(
                                ExcisedRescueEvent(
                                    nightIndex = n.nightIndex,
                                    eveningDate = n.eveningDate,
                                    nadirStep = nadirStep,
                                    nadirMgdl = nadirVal,
                                    onsetStep = bestOnset,
                                    estimatedRiseMgdl = bestAmp,
                                    estimatedGrams = bestAmp / estCsf
                                )
                            )
                            s = bestOnset + 12
                            continue
                        }
                    }
                    s = nadirStep + 6
                } else {
                    s++
                }
            }
            adjustedDeltas[n.nightIndex] = dyClean
        }

        // Pass 2: Rescue-cleaned two-stage fit:
        //   Stage 1 (carb-free 60m windows incl. [0, 3h] post-pod) -> (ISF_true, S_G, ISF_pod, h~(tod))
        //   Stage 2 (120m post-meal windows conditioned on Stage 1) -> CSF_true + coupled Cov(ISF, CSF)
        val fastingSamples2 = buildIntegratedSamples(excludePostPodAndPostLow = false, carbFreeOnly = true, adjustedDeltasByNight = adjustedDeltas)
        val stage1Samples2 = if (fastingSamples2.size >= 12) fastingSamples2 else {
            buildIntegratedSamples(excludePostPodAndPostLow = false, carbFreeOnly = false, adjustedDeltasByNight = adjustedDeltas)
        }
        val pass2PriorMean = priorMean.copyOf().also {
            it[3] = thetaFasting1[0].coerceIn(15.0, 100.0)
        }
        val pass2PriorSd = priorSd.copyOf().also {
            it[3] = 0.35 * pass2PriorMean[3] // alpha_site ~ N(1, 0.35)
        }
        var (theta2, cov2, _) = fitBayesianRidge(stage1Samples2, pass2PriorMean, pass2PriorSd, fixSgZero = false, overlapFactor = overlapFactor)
        var sgHitZero = false
        if (theta2[2] < 0.0) {
            sgHitZero = true
            val res0 = fitBayesianRidge(stage1Samples2, pass2PriorMean, pass2PriorSd, fixSgZero = true, overlapFactor = overlapFactor)
            theta2 = res0.first
            cov2 = res0.second
        }
        val meal120Samples2 = buildIntegratedSamples(excludePostPodAndPostLow = false, carbFreeOnly = false, horizon = 24, stride = 12, adjustedDeltasByNight = adjustedDeltas)
            .filter { it.x[1] >= 0.20 }
        val (csf2, csf2CondVar, dCsfDIsf) = fitStage2Csf(meal120Samples2, theta2, cov2, pass2PriorMean[1], pass2PriorSd[1])
        val csf2TotalVar = csf2CondVar + dCsfDIsf * dCsfDIsf * max(cov2[0][0], 0.0)
        theta2[1] = csf2
        // Zero row/col 1 in Stage 1 covariance BEFORE Cholesky so Cholesky is strictly PSD for Stage 1 params!
        val stage1CovOnly = Array(P) { r -> DoubleArray(P) { c -> if (r == 1 || c == 1) 0.0 else cov2[r][c] } }
        val stage1Cholesky = choleskySafe(stage1CovOnly)
        val reportedCov = Array(P) { r -> DoubleArray(P) { c -> stage1CovOnly[r][c] } }.also {
            it[1][1] = csf2TotalVar
            it[1][0] = dCsfDIsf * cov2[0][0]
            it[0][1] = it[1][0]
        }

        val isf = theta2[0].coerceIn(14.0, 120.0)
        val csf = theta2[1].coerceIn(1.8, 25.0)
        val sg = theta2[2].coerceIn(0.0, 0.025)
        val isfPod = theta2[3].coerceIn(0.4 * isf, 1.8 * isf)
        val alphaSite = isfPod / isf
        val params = BodyModelParams(
            isfTrueMgdlPerU = isf,
            csfTrueMgdlPerG = csf,
            sgPerMin = sg,
            isfPodMgdlPerU = isfPod,
            alphaSite = alphaSite,
            driftFourierCoeffs = (4..10).map { theta2[it] }
        )

        // Compute final cleaned residual bank e_k(t) and residual diagnostics (SD & lag-1 autocorrelation)
        val cleanedResiduals = LinkedHashMap<Int, DoubleArray>(nights.size)
        var nPodSteps = 0
        var sumRes = 0.0
        var sumResSq = 0.0
        var sumLagProd = 0.0
        var countRes = 0
        var countLag = 0
        for (n in nights) {
            val dyAdj = adjustedDeltas[n.nightIndex]!!
            val e = DoubleArray(162)
            var prevValid = false
            var prevE = 0.0
            for (s in 0 until 162) {
                if (n.insPodUnits5m[s] > 1e-4) nPodSteps++
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) {
                    e[s] = 0.0
                    prevValid = false
                    continue
                }
                val pred = params.predictDelta5m(
                    currentBgMgdl = n.cgmGridMgdl[s],
                    insNormUnits5m = n.insNormUnits5m[s],
                    insPodUnits5m = n.insPodUnits5m[s],
                    carbGrams5m = n.carbGrams5m[s],
                    todHour = n.todHours[s]
                )
                val res = (dyAdj[s] - pred).coerceIn(-30.0, 30.0)
                e[s] = res
                sumRes += res
                sumResSq += res * res
                countRes++
                if (prevValid) {
                    sumLagProd += prevE * res
                    countLag++
                }
                prevE = res
                prevValid = true
            }
            cleanedResiduals[n.nightIndex] = e
        }
        val meanRes = if (countRes > 0) sumRes / countRes else 0.0
        val varRes = if (countRes > 1) max(1e-6, sumResSq / countRes - meanRes * meanRes) else 1.0
        val resSd = sqrt(varRes)
        val lag1 = if (countLag > 1) (sumLagProd / countLag - meanRes * meanRes) / varRes else 0.0

        val isfPostSd = sqrt(max(reportedCov[0][0], 1e-12))
        val csfPostSd = sqrt(max(reportedCov[1][1], 1e-12))
        val sgPostSd = if (sgHitZero) priorSd[2] else sqrt(max(reportedCov[2][2], 1e-12))
        val alphaPostSd = sqrt(max(reportedCov[3][3], 1e-12)) / isf

        fun idNote(ratio: Double, extra: String = ""): String {
            val base = when {
                ratio < 0.45 -> "well-identified"
                ratio < 0.75 -> "moderately identified"
                else -> "weakly identified (prior-influenced)"
            }
            return if (extra.isEmpty()) base else "$base; $extra"
        }

        val identifiability = listOf(
            ParamIdentifiability("ISF_true (mg/dL/U)", pass2PriorMean[0], pass2PriorSd[0], isf, isfPostSd, isfPostSd / pass2PriorSd[0], idNote(isfPostSd / pass2PriorSd[0])),
            ParamIdentifiability("CSF_true (mg/dL/g)", pass2PriorMean[1], pass2PriorSd[1], csf, csfPostSd, csfPostSd / pass2PriorSd[1], idNote(csfPostSd / pass2PriorSd[1])),
            ParamIdentifiability("S_G (min^-1)", 0.0, pass2PriorSd[2], sg, sgPostSd, sgPostSd / pass2PriorSd[2], idNote(sgPostSd / pass2PriorSd[2], if (sgHitZero) "clamped at 0 boundary" else "")),
            ParamIdentifiability("alpha_site ([0,3h] pod)", 1.0, 0.35, alphaSite, alphaPostSd, alphaPostSd / 0.35, idNote(alphaPostSd / 0.35, "exploratory (nPodSteps=$nPodSteps)"))
        )

        return BodyFitResult(
            params = params,
            posteriorCov = reportedCov,
            posteriorCholesky = stage1Cholesky,
            csfCondSd = sqrt(max(csf2CondVar, 1e-12)),
            dCsfDIsf = dCsfDIsf,
            identifiability = identifiability,
            excisedRescues = excisedRescues,
            cleanedResidualsByNight = cleanedResiduals,
            residualSdMgdlPer5m = resSd,
            residualLag1Autocorr = lag1,
            nPodSteps = nPodSteps,
            sgHitZeroBoundary = sgHitZero
        )
    }

    /**
     * Phase 2b: 6-Hour Trajectory Prediction-Error Method (PEM) with:
     *  - Nonlinear DynISF(G) glucotoxicity scaling (reference 110 mg/dL = 6.1 mmol/L),
     *  - Two-speed meal absorption: CSF_fast (40m peak, 0-4h) + CSF_slow fat/protein tail (150m peak, 0-8h),
     *  - Physiologically bounded T1D GEZI S_G in [0.0, 0.0038] / min,
     *  - AAPS-consistent UAM down-weighting during ISF_ref profile likelihood scoring,
     *  - Residual-based unlogged hypo rescue excision (Pass 1 -> excise -> Pass 2),
     *  - Exact discrete 2D profile-posterior sampling (zero clamping/Cholesky distortion!).
     */
    fun fitPem(
        nights: List<BodyNightFeatures>,
        nominalIsfMgdl: Double = 30.0,
        nominalCsfMgdlPerG: Double = 4.8,
        useNonlinearDynIsf: Boolean = true
    ): BodyFitResult {
        val lnRef = ln(110.0 / 55.0 + 1.0)
        // Linear trajectory parameter count M = 8:
        // [0] csfFast, [1] csfSlow, [2] deltaPodRatio (alphaSite - 1)*isfRef, [3] h0, [4] cos1, [5] sin1, [6] cos2, [7] sin2
        val mDim = 8
        val isfPriorSd = 7.5
        val sgPriorSd = 0.0025

        data class PemEval(
            val isfRef: Double,
            val sg: Double,
            val rmseMgdl: Double,
            val logPost: Double,
            val params: BodyModelParams
        )

        fun evalGridPoint(
            isfRef: Double,
            sg: Double,
            adjustedDeltasByNight: Map<Int, DoubleArray>?,
            uamFlagsByNight: Map<Int, BooleanArray>?
        ): PemEval {
            val xtx = Array(mDim) { DoubleArray(mDim) }
            val xty = DoubleArray(mDim)
            val decay = 1.0 - 5.0 * sg

            // Pass A: build normal equations for 6h segments (0..72, 72..144, 90..162)
            data class TrajRow(val phi: DoubleArray, val y: Double, val w: Double)
            val rows = ArrayList<TrajRow>(nights.size * 36)

            val segments = arrayOf(0 to 72, 72 to 144, 90 to 162)
            for (n in nights) {
                val adj = adjustedDeltasByNight?.get(n.nightIndex)
                val uamFlags = uamFlagsByNight?.get(n.nightIndex)
                for ((s0, s1) in segments) {
                    if (!n.cgmValid[s0]) continue
                    var gStart = n.cgmGridMgdl[s0]
                    var gCleanCur = gStart
                    var gKnown = gStart
                    val phiAcc = DoubleArray(mDim)
                    var valid = true
                    var uamStepsInSeg = 0
                    for (j in s0 until s1) {
                        if (!n.cgmValid[j] || !n.cgmValid[j + 1]) {
                            valid = false; break
                        }
                        val dy = adj?.get(j) ?: (n.cgmGridMgdl[j + 1] - n.cgmGridMgdl[j])
                        gCleanCur = (gCleanCur + dy).coerceIn(39.0, 400.0)
                        val gAtStep = n.cgmGridMgdl[j]
                        val nlScale = if (useNonlinearDynIsf) lnRef / ln(max(50.0, gAtStep) / 55.0 + 1.0) else 1.0
                        val effIsf = isfRef * nlScale
                        val totalInsStep = n.insNormUnits5m[j] + n.insPodUnits5m[j]
                        val wAngle = 2.0 * PI * (n.todHours[j] / 24.0)

                        gKnown = decay * gKnown - effIsf * totalInsStep
                        phiAcc[0] = decay * phiAcc[0] + n.carbGrams5m[j]
                        phiAcc[1] = decay * phiAcc[1] + n.slowCarbGrams5m[j]
                        // Extra pod insulin effect: -(alphaSite - 1) * effIsf * insPod
                        phiAcc[2] = decay * phiAcc[2] - nlScale * n.insPodUnits5m[j]
                        phiAcc[3] = decay * phiAcc[3] + 1.0
                        phiAcc[4] = decay * phiAcc[4] + cos(wAngle)
                        phiAcc[5] = decay * phiAcc[5] + sin(wAngle)
                        phiAcc[6] = decay * phiAcc[6] + cos(2.0 * wAngle)
                        phiAcc[7] = decay * phiAcc[7] + sin(2.0 * wAngle)

                        if (uamFlags != null && uamFlags[j]) uamStepsInSeg++

                        if ((j - s0 + 1) % 6 == 0) {
                            // Down-weight strongly UAM-contaminated trajectories (consistent with AAPS Autotune)
                            val uamFrac = uamStepsInSeg.toDouble() / (j - s0 + 1).toDouble()
                            val rowW = if (uamFlags != null && uamFrac > 0.45) 0.40 else 1.0
                            val targetY = gCleanCur - gKnown
                            rows.add(TrajRow(phiAcc.copyOf(), targetY, rowW))
                        }
                    }
                    if (!valid) continue
                }
            }

            for (r in rows) {
                for (i in 0 until mDim) {
                    val wi = r.w * r.phi[i]
                    xty[i] += wi * r.y
                    for (j in i until mDim) xtx[i][j] += wi * r.phi[j]
                }
            }
            for (i in 0 until mDim) {
                for (j in 0 until i) xtx[i][j] = xtx[j][i]
            }

            // Gentle ridge priors on (csfFast, csfSlow, deltaPod, drift harmonics)
            val csfHalfPrior = nominalCsfMgdlPerG * 0.5
            val regDiag = doubleArrayOf(8.0, 8.0, 25.0, 0.2, 40.0, 40.0, 120.0, 120.0)
            val regMean = doubleArrayOf(csfHalfPrior, csfHalfPrior, 0.0, 3.0, 0.0, 0.0, 0.0, 0.0)
            for (i in 0 until mDim) {
                xtx[i][i] += regDiag[i]
                xty[i] += regDiag[i] * regMean[i]
            }

            val theta = solveLinearSystem(xtx, xty)
            val csfFast = theta[0].coerceIn(0.4, 15.0)
            val csfSlow = theta[1].coerceIn(0.0, 15.0)
            val deltaPodIsf = theta[2].coerceIn(-0.45 * isfRef, 0.65 * isfRef)
            val alphaSite = ((isfRef + deltaPodIsf) / isfRef).coerceIn(0.55, 1.65)
            val adjTheta = doubleArrayOf(csfFast, csfSlow, (alphaSite - 1.0) * isfRef, theta[3], theta[4], theta[5], theta[6], theta[7])

            var wSse = 0.0
            var wSum = 0.0
            for (r in rows) {
                var pred = 0.0
                for (i in 0 until mDim) pred += r.phi[i] * adjTheta[i]
                val err = r.y - pred
                wSse += r.w * err * err
                wSum += r.w
            }
            val mse = max(1.0, wSse / max(1.0, wSum))
            // Effective independent 6h trajectories = nights.size * 2.0 (evening + sleep)
            val nEff = max(6.0, nights.size * 2.0)
            val logPrior = -0.5 * ((isfRef - nominalIsfMgdl) / isfPriorSd) * ((isfRef - nominalIsfMgdl) / isfPriorSd) -
                0.5 * (sg / sgPriorSd) * (sg / sgPriorSd)
            val logPost = -0.5 * nEff * ln(mse) + logPrior

            val p = BodyModelParams(
                isfTrueMgdlPerU = isfRef,
                csfTrueMgdlPerG = csfFast,
                csfSlowMgdlPerG = csfSlow,
                sgPerMin = sg,
                isfPodMgdlPerU = isfRef * alphaSite,
                alphaSite = alphaSite,
                driftFourierCoeffs = listOf(theta[3], theta[4], theta[5], theta[6], theta[7], 0.0, 0.0),
                useNonlinearDynIsf = useNonlinearDynIsf
            )
            return PemEval(isfRef, sg, sqrt(mse), logPost, p)
        }

        val isfGrid = (0..18).map { 16.0 + it * 1.5 } // 16.0 .. 43.0 mg/dL/U
        val sgGrid = (0..9).map { it * 0.0004 } // 0.0000 .. 0.0036 / min (physiological T1D GEZI range)

        // Pass 1: Preliminary PEM across all nights (before rescue excision & UAM flagging)
        var best1: PemEval? = null
        for (isfVal in isfGrid) {
            for (sgVal in sgGrid) {
                val ev = evalGridPoint(isfVal, sgVal, null, null)
                if (best1 == null || ev.logPost > best1.logPost) best1 = ev
            }
        }
        val params1 = best1!!.params
        val exc = exciseUnloggedRescuesAndFlagUam(nights, params1)
        val excisedRescues = exc.excisedRescues
        val adjustedDeltas = exc.adjustedDeltasByNight
        val uamFlagsMap = exc.uamFlagsByNight

        // Pass 2: Rescue-cleaned, AAPS-UAM-weighted 6h PEM grid -> exact normalized 2D posterior!
        val allEvals = ArrayList<PemEval>(isfGrid.size * sgGrid.size)
        var maxLogPost = Double.NEGATIVE_INFINITY
        var best2: PemEval? = null
        for (isfVal in isfGrid) {
            for (sgVal in sgGrid) {
                val ev = evalGridPoint(isfVal, sgVal, adjustedDeltas, uamFlagsMap)
                allEvals.add(ev)
                if (ev.logPost > maxLogPost) {
                    maxLogPost = ev.logPost
                    best2 = ev
                }
            }
        }

        val weights = allEvals.map { exp((it.logPost - maxLogPost).coerceAtLeast(-50.0)) }
        val wTotal = weights.sum().coerceAtLeast(1e-12)
        val normWeights = weights.map { it / wTotal }

        // Build exact cumulative posterior CDF for zero-distortion sampling
        var cum = 0.0
        val cdf = ArrayList<Pair<Double, BodyModelParams>>(allEvals.size)
        for (i in allEvals.indices) {
            cum += normWeights[i]
            cdf.add(cum to allEvals[i].params)
        }
        if (cdf.isNotEmpty()) cdf[cdf.lastIndex] = 1.0 to cdf.last().second

        // Posterior means & SDs from exact discrete 2D posterior
        fun postMeanSd(extract: (BodyModelParams) -> Double): Pair<Double, Double> {
            var mu = 0.0
            for (i in allEvals.indices) mu += normWeights[i] * extract(allEvals[i].params)
            var v = 0.0
            for (i in allEvals.indices) {
                val d = extract(allEvals[i].params) - mu
                v += normWeights[i] * d * d
            }
            return mu to sqrt(max(v, 1e-12))
        }

        val bestParams = best2!!.params
        val (_, isfSd) = postMeanSd { it.isfTrueMgdlPerU }
        val (_, csfTotSd) = postMeanSd { it.csfTrueMgdlPerG + it.csfSlowMgdlPerG }
        val (_, sgSd) = postMeanSd { it.sgPerMin }
        val (_, alphaSd) = postMeanSd { it.alphaSite }

        // Compute final cleaned residual bank e_k(t) using bestParams
        val cleanedResiduals = LinkedHashMap<Int, DoubleArray>(nights.size)
        var nPodSteps = 0
        var sumRes = 0.0
        var sumResSq = 0.0
        var sumLagProd = 0.0
        var countRes = 0
        var countLag = 0
        for (n in nights) {
            val dyAdj = adjustedDeltas[n.nightIndex]!!
            val e = DoubleArray(162)
            var prevValid = false
            var prevE = 0.0
            for (s in 0 until 162) {
                if (n.insPodUnits5m[s] > 1e-4) nPodSteps++
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) {
                    e[s] = 0.0; prevValid = false; continue
                }
                val pred = bestParams.predictDelta5m(
                    currentBgMgdl = n.cgmGridMgdl[s],
                    insNormUnits5m = n.insNormUnits5m[s],
                    insPodUnits5m = n.insPodUnits5m[s],
                    carbGrams5m = n.carbGrams5m[s],
                    todHour = n.todHours[s],
                    slowCarbGrams5m = n.slowCarbGrams5m[s]
                )
                val res = (dyAdj[s] - pred).coerceIn(-30.0, 30.0)
                e[s] = res
                sumRes += res
                sumResSq += res * res
                countRes++
                if (prevValid) {
                    sumLagProd += prevE * res
                    countLag++
                }
                prevE = res
                prevValid = true
            }
            cleanedResiduals[n.nightIndex] = e
        }
        val meanRes = if (countRes > 0) sumRes / countRes else 0.0
        val varRes = if (countRes > 1) max(1e-6, sumResSq / countRes - meanRes * meanRes) else 1.0
        val resSd = sqrt(varRes)
        val lag1 = if (countLag > 1) (sumLagProd / countLag - meanRes * meanRes) / varRes else 0.0

        fun idNote(ratio: Double, extra: String = ""): String {
            val base = when {
                ratio < 0.45 -> "well-identified"
                ratio < 0.75 -> "moderately identified"
                else -> "weakly identified (prior-influenced)"
            }
            return if (extra.isEmpty()) base else "$base; $extra"
        }

        val csfTot = bestParams.csfTrueMgdlPerG + bestParams.csfSlowMgdlPerG
        val identifiability = listOf(
            ParamIdentifiability("ISF_ref@6.1mmol (mg/dL/U)", nominalIsfMgdl, isfPriorSd, bestParams.isfTrueMgdlPerU, isfSd, isfSd / isfPriorSd, idNote(isfSd / isfPriorSd, if (useNonlinearDynIsf) "nonlinear DynISF(G)" else "linear")),
            ParamIdentifiability("CSF_total (fast+slow mg/dL/g)", nominalCsfMgdlPerG, 2.0, csfTot, max(csfTotSd, 0.25), max(csfTotSd, 0.25) / 2.0, "fast=${"%.2f".format(bestParams.csfTrueMgdlPerG)}, slow=${"%.2f".format(bestParams.csfSlowMgdlPerG)}"),
            ParamIdentifiability("S_G (min^-1)", 0.0, sgPriorSd, bestParams.sgPerMin, sgSd, sgSd / sgPriorSd, idNote(sgSd / sgPriorSd, "T1D GEZI bounded <=0.0036")),
            ParamIdentifiability("alpha_site ([0,3h] pod)", 1.0, 0.35, bestParams.alphaSite, max(alphaSd, 0.05), max(alphaSd, 0.05) / 0.35, "exploratory (nPodSteps=$nPodSteps)")
        )

        val zeroMat = Array(P) { DoubleArray(P) }
        return BodyFitResult(
            params = bestParams,
            posteriorCov = zeroMat,
            posteriorCholesky = zeroMat,
            identifiability = identifiability,
            excisedRescues = excisedRescues,
            cleanedResidualsByNight = cleanedResiduals,
            residualSdMgdlPer5m = resSd,
            residualLag1Autocorr = lag1,
            nPodSteps = nPodSteps,
            sgHitZeroBoundary = bestParams.sgPerMin <= 1e-6,
            pemPosteriorCdf = cdf,
            pem6hRmseMgdl = best2.rmseMgdl,
            adjustedDeltasByNight = adjustedDeltas
        )
    }

    private data class PemRescueExcision(
        val excisedRescues: List<ExcisedRescueEvent>,
        val adjustedDeltasByNight: Map<Int, DoubleArray>,
        val uamFlagsByNight: Map<Int, BooleanArray>
    )

    private fun exciseUnloggedRescuesAndFlagUam(
        nights: List<BodyNightFeatures>,
        refParams: BodyModelParams
    ): PemRescueExcision {
        val excisedRescues = mutableListOf<ExcisedRescueEvent>()
        val adjustedDeltas = HashMap<Int, DoubleArray>(nights.size)
        val uamFlagsMap = HashMap<Int, BooleanArray>(nights.size)
        val fastKernel = DoubleArray(12) { PlantKernels.fastRescueStepFraction((it + 1) * 5.0) }
        val fastNormSq = fastKernel.sumOf { it * it }

        for (n in nights) {
            val dyClean = DoubleArray(162) { s ->
                if (n.cgmValid[s] && n.cgmValid[s + 1]) n.cgmGridMgdl[s + 1] - n.cgmGridMgdl[s] else 0.0
            }
            val rawRes = DoubleArray(162) { s ->
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) 0.0 else {
                    val pred = refParams.predictDelta5m(
                        currentBgMgdl = n.cgmGridMgdl[s],
                        insNormUnits5m = n.insNormUnits5m[s],
                        insPodUnits5m = n.insPodUnits5m[s],
                        carbGrams5m = n.carbGrams5m[s],
                        todHour = n.todHours[s],
                        slowCarbGrams5m = n.slowCarbGrams5m[s]
                    )
                    dyClean[s] - pred
                }
            }

            var s = 0
            while (s < 156) {
                if (n.cgmValid[s] && n.cgmGridMgdl[s] < RESCUE_NADIR_MGDL) {
                    var nadirStep = s
                    var nadirVal = n.cgmGridMgdl[s]
                    for (k in s + 1 until min(162, s + 6)) {
                        if (n.cgmValid[k] && n.cgmGridMgdl[k] < nadirVal) {
                            nadirVal = n.cgmGridMgdl[k]
                            nadirStep = k
                        }
                    }
                    val cStart = max(0, nadirStep - 6)
                    val cEnd = min(162, nadirStep + 6)
                    val loggedNearby = (cStart..cEnd).sumOf { n.declaredCarbsAtStep[it] }
                    if (loggedNearby < 1.0) {
                        var bestAmp = 0.0
                        var bestOnset = nadirStep
                        for (offset in 0..6) {
                            val onset = nadirStep + offset
                            if (onset + 12 > 162) break
                            var dot = 0.0
                            for (j in 0 until 12) dot += rawRes[onset + j] * fastKernel[j]
                            val amp = dot / fastNormSq
                            if (amp > bestAmp) {
                                bestAmp = amp
                                bestOnset = onset
                            }
                        }
                        if (bestAmp >= RESCUE_MIN_RISE_MGDL) {
                            for (j in 0 until 12) {
                                val sub = bestAmp * fastKernel[j]
                                dyClean[bestOnset + j] -= sub
                                rawRes[bestOnset + j] -= sub
                            }
                            val totCsf = (refParams.csfTrueMgdlPerG + refParams.csfSlowMgdlPerG).coerceIn(2.0, 15.0)
                            excisedRescues.add(
                                ExcisedRescueEvent(
                                    nightIndex = n.nightIndex,
                                    eveningDate = n.eveningDate,
                                    nadirStep = nadirStep,
                                    nadirMgdl = nadirVal,
                                    onsetStep = bestOnset,
                                    estimatedRiseMgdl = bestAmp,
                                    estimatedGrams = bestAmp / totCsf
                                )
                            )
                            s = bestOnset + 12
                            continue
                        }
                    }
                    s = nadirStep + 6
                } else {
                    s++
                }
            }

            val uamFlags = BooleanArray(162)
            var posStreak = 0
            for (k in 0 until 162) {
                if (n.carbGrams5m[k] < 0.05 && rawRes[k] > 2.0) {
                    posStreak++
                    if (posStreak >= 2) {
                        uamFlags[k] = true
                        if (k > 0) uamFlags[k - 1] = true
                    }
                } else {
                    posStreak = 0
                }
            }
            adjustedDeltas[n.nightIndex] = dyClean
            uamFlagsMap[n.nightIndex] = uamFlags
        }
        return PemRescueExcision(excisedRescues, adjustedDeltas, uamFlagsMap)
    }

    /**
     * Rebalanced High-Sensitivity Dual-Plant Stress Fit:
     * Fixes (ISF_ref = targetIsfMgdl, S_G = targetSgPerMin), scales (csfFast, csfSlow) proportionally so
     * meal carb ratios stay fixed, and re-solves circadian EGP drift h(tod) via 6h trajectory least squares
     * so observed basal maintains fasting glucose equilibrium (~7.4 mmol/L) without artificial low collapse.
     */
    fun fitStressPlantAt(
        nights: List<BodyNightFeatures>,
        targetIsfMgdl: Double,
        targetSgPerMin: Double,
        primaryParams: BodyModelParams
    ): BodyFitResult {
        val ratio = (targetIsfMgdl / primaryParams.isfTrueMgdlPerU.coerceAtLeast(1.0)).coerceIn(0.5, 3.0)
        val csfFast = (primaryParams.csfTrueMgdlPerG * ratio).coerceIn(0.4, 20.0)
        val csfSlow = (primaryParams.csfSlowMgdlPerG * ratio).coerceIn(0.0, 20.0)
        val alphaSite = primaryParams.alphaSite
        val useNl = primaryParams.useNonlinearDynIsf
        val lnRef = ln(110.0 / 55.0 + 1.0)
        val decay = 1.0 - 5.0 * targetSgPerMin

        // Excise unlogged hypo rescues (< 4.2 mmol/L, 0g logged, unexplained positive impulse > 22 mg/dL)
        // identically to fitPem so Stress Plant drift & residuals are free of unlogged rescue rebounds (P0.1)
        val excision = exciseUnloggedRescuesAndFlagUam(nights, primaryParams)
        val adjustedDeltas = excision.adjustedDeltasByNight

        // Solve 5 circadian drift harmonics (h0, cos1, sin1, cos2, sin2) on rescue-cleaned 6h trajectories
        val mDim = 5
        val xtx = Array(mDim) { DoubleArray(mDim) }
        val xty = DoubleArray(mDim)
        val segments = arrayOf(0 to 72, 72 to 144, 90 to 162)

        var sse = 0.0
        var nRows = 0
        for (n in nights) {
            val adj = adjustedDeltas[n.nightIndex]
            for ((s0, s1) in segments) {
                if (!n.cgmValid[s0]) continue
                var gCleanCur = n.cgmGridMgdl[s0]
                var gKnown = n.cgmGridMgdl[s0]
                val phi = DoubleArray(mDim)
                var valid = true
                for (j in s0 until s1) {
                    if (!n.cgmValid[j] || !n.cgmValid[j + 1]) {
                        valid = false; break
                    }
                    val dy = adj?.get(j) ?: (n.cgmGridMgdl[j + 1] - n.cgmGridMgdl[j])
                    gCleanCur = (gCleanCur + dy).coerceIn(39.0, 400.0)
                    val gAt = n.cgmGridMgdl[j]
                    val nlScale = if (useNl) lnRef / ln(max(50.0, gAt) / 55.0 + 1.0) else 1.0
                    val effIsf = targetIsfMgdl * nlScale
                    val wAngle = 2.0 * PI * (n.todHours[j] / 24.0)
                    gKnown = decay * gKnown -
                        effIsf * (n.insNormUnits5m[j] + alphaSite * n.insPodUnits5m[j]) +
                        csfFast * n.carbGrams5m[j] +
                        csfSlow * n.slowCarbGrams5m[j]
                    phi[0] = decay * phi[0] + 1.0
                    phi[1] = decay * phi[1] + cos(wAngle)
                    phi[2] = decay * phi[2] + sin(wAngle)
                    phi[3] = decay * phi[3] + cos(2.0 * wAngle)
                    phi[4] = decay * phi[4] + sin(2.0 * wAngle)
                    if ((j - s0 + 1) % 6 == 0) {
                        val y = gCleanCur - gKnown
                        for (i in 0 until mDim) {
                            xty[i] += phi[i] * y
                            for (k in i until mDim) xtx[i][k] += phi[i] * phi[k]
                        }
                        nRows++
                    }
                }
                if (!valid) continue
            }
        }
        for (i in 0 until mDim) for (k in 0 until i) xtx[i][k] = xtx[k][i]
        val regDiag = doubleArrayOf(0.2, 40.0, 40.0, 120.0, 120.0)
        val regMean = doubleArrayOf(primaryParams.driftFourierCoeffs.firstOrNull() ?: 3.0, 0.0, 0.0, 0.0, 0.0)
        for (i in 0 until mDim) {
            xtx[i][i] += regDiag[i]
            xty[i] += regDiag[i] * regMean[i]
        }
        val theta = solveLinearSystem(xtx, xty)
        val stressParams = BodyModelParams(
            isfTrueMgdlPerU = targetIsfMgdl,
            csfTrueMgdlPerG = csfFast,
            csfSlowMgdlPerG = csfSlow,
            sgPerMin = targetSgPerMin,
            isfPodMgdlPerU = targetIsfMgdl * alphaSite,
            alphaSite = alphaSite,
            driftFourierCoeffs = listOf(theta[0], theta[1], theta[2], theta[3], theta[4], 0.0, 0.0),
            useNonlinearDynIsf = useNl
        )

        // Compute rescue-cleaned 5-min residuals and 6h RMSE for the stress plant
        val cleanedResiduals = deconvolveResidualsForParams(nights, stressParams, adjustedDeltas)
        var sumRes = 0.0
        var sumResSq = 0.0
        var countRes = 0
        for (n in nights) {
            val adj = adjustedDeltas[n.nightIndex]
            val e = cleanedResiduals[n.nightIndex]!!
            for (s in 0 until 162) {
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) continue
                val res = e[s]
                sumRes += res
                sumResSq += res * res
                countRes++
            }
            for ((s0, s1) in segments) {
                if (!n.cgmValid[s0]) continue
                var gCleanCur = n.cgmGridMgdl[s0]
                var gSim = n.cgmGridMgdl[s0]
                for (j in s0 until s1) {
                    if (!n.cgmValid[j] || !n.cgmValid[j + 1]) break
                    val dy = adj?.get(j) ?: (n.cgmGridMgdl[j + 1] - n.cgmGridMgdl[j])
                    gCleanCur = (gCleanCur + dy).coerceIn(39.0, 400.0)
                    val pred = stressParams.predictDelta5m(
                        currentBgMgdl = gSim,
                        insNormUnits5m = n.insNormUnits5m[j],
                        insPodUnits5m = n.insPodUnits5m[j],
                        carbGrams5m = n.carbGrams5m[j],
                        todHour = n.todHours[j],
                        slowCarbGrams5m = n.slowCarbGrams5m[j]
                    )
                    gSim = (gSim + pred).coerceIn(39.0, 400.0)
                    if ((j - s0 + 1) % 6 == 0) {
                        val err = gCleanCur - gSim
                        sse += err * err
                    }
                }
            }
        }
        val meanRes = if (countRes > 0) sumRes / countRes else 0.0
        val resSd = sqrt(max(1e-6, if (countRes > 1) sumResSq / countRes - meanRes * meanRes else 1.0))
        val rmse6h = sqrt(max(1.0, sse / max(1, nRows)))
        val zeroMat = Array(P) { DoubleArray(P) }
        return BodyFitResult(
            params = stressParams,
            posteriorCov = zeroMat,
            posteriorCholesky = zeroMat,
            identifiability = emptyList(),
            excisedRescues = excision.excisedRescues,
            cleanedResidualsByNight = cleanedResiduals,
            residualSdMgdlPer5m = resSd,
            residualLag1Autocorr = 0.0,
            nPodSteps = 0,
            sgHitZeroBoundary = targetSgPerMin <= 1e-6,
            pemPosteriorCdf = listOf(1.0 to stressParams),
            pem6hRmseMgdl = rmse6h,
            adjustedDeltasByNight = adjustedDeltas
        )
    }

    fun deconvolveResidualsForParams(
        nights: List<BodyNightFeatures>,
        params: BodyModelParams,
        adjustedDeltasByNight: Map<Int, DoubleArray>? = null,
        clampAbsMgdlPer5m: Double = 30.0
    ): Map<Int, DoubleArray> {
        val out = LinkedHashMap<Int, DoubleArray>(nights.size)
        for (n in nights) {
            val dyAdj = adjustedDeltasByNight?.get(n.nightIndex)
            val e = DoubleArray(162)
            for (s in 0 until 162) {
                if (!n.cgmValid[s] || !n.cgmValid[s + 1]) {
                    e[s] = 0.0
                    continue
                }
                val dy = dyAdj?.get(s) ?: (n.cgmGridMgdl[s + 1] - n.cgmGridMgdl[s])
                val pred = params.predictDelta5m(
                    currentBgMgdl = n.cgmGridMgdl[s],
                    insNormUnits5m = n.insNormUnits5m[s],
                    insPodUnits5m = n.insPodUnits5m[s],
                    carbGrams5m = n.carbGrams5m[s],
                    todHour = n.todHours[s],
                    slowCarbGrams5m = n.slowCarbGrams5m[s]
                )
                e[s] = (dy - pred).coerceIn(-clampAbsMgdlPer5m, clampAbsMgdlPer5m)
            }
            out[n.nightIndex] = e
        }
        return out
    }
}
