package sim

import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BodyIdentifierTest {

    @Test
    fun `carb and rescue kernels integrate to unity and insulin activity conserves mass`() {
        val mealMass = (1..48).sumOf { step -> PlantKernels.mealCarbStepFraction(step * 5.0) }
        assertEquals(1.0, mealMass, 1e-6)

        val rescueMass = (1..12).sumOf { step -> PlantKernels.fastRescueStepFraction(step * 5.0) }
        assertEquals(1.0, rescueMass, 1e-6)

        val slowMass = (1..96).sumOf { step -> PlantKernels.slowMealCarbStepFraction(step * 5.0) }
        assertEquals(1.0, slowMass, 1e-6)
        val slowTailAfter3h = (37..96).sumOf { step -> PlantKernels.slowMealCarbStepFraction(step * 5.0) }
        assertTrue(slowTailAfter3h > 0.35, "Slow fat/protein kernel should carry >35% mass after 3h, got $slowTailAfter3h")

        // 1.0 U bolus integrated over 9h DIA in 5-min steps should conserve ~1.0 U
        val insMass = (0 until 108).sumOf { step ->
            val minAgo = step * 5.0 + 2.5
            InsulinCurve.calc(1.0, minAgo, peakMinutes = 75, diaHours = 9.0).activity * 5.0
        }
        assertEquals(1.0, insMass, 0.015)
    }

    @Test
    fun `bodyIdentifier recovers synthetic ISF, CSF, S_G and excises unlogged rescue spike without firing on suspension rebound`() {
        // Synthetic ground truth: ISF = 42 mg/dL/U, CSF = 6.5 mg/dL/g, S_G = 0.002 /min, constant drift h = 2.8 mg/dL per 5m
        val trueIsf = 42.0
        val trueCsf = 6.5
        val trueSg = 0.002
        val trueDrift5m = 2.8

        val baseStart = ZonedDateTime.parse("2026-01-01T18:00:00Z").toInstant().toEpochMilli()
        val stepsPerNight = 162
        val syntheticNights = mutableListOf<BodyNightFeatures>()

        for (n in 0 until 12) {
            val startMs = baseStart + n * 86_400_000L
            val g = DoubleArray(stepsPerNight + 1)
            val valid = BooleanArray(stepsPerNight + 1) { true }
            val aInsNorm = DoubleArray(stepsPerNight)
            val aInsPod = DoubleArray(stepsPerNight)
            val aCarb = DoubleArray(stepsPerNight)
            val declaredCarbsAtStep = DoubleArray(stepsPerNight + 1)
            val todHours = DoubleArray(stepsPerNight)

            // Vary insulin intensity around equilibrium (drift 2.8 - 0.002*110*5 = 1.7 -> 1.7/42 = 0.0405 U/5m)
            val regimeBasalPer5m = when (n % 4) {
                0 -> 0.030
                1 -> 0.038
                2 -> 0.045
                else -> 0.052
            }
            g[0] = 120.0 + (n % 3) * 20.0

            for (s in 0 until stepsPerNight) {
                val h = (18.0 + s * 5.0 / 60.0) % 24.0
                todHours[s] = h
                // Meal at step 12 (19:00) on even nights
                if (n % 2 == 0 && s == 12) declaredCarbsAtStep[s] = 40.0
                var carbAct = 0.0
                if (n % 2 == 0 && s > 12) {
                    carbAct = 40.0 * PlantKernels.mealCarbStepFraction((s - 12) * 5.0)
                }
                aCarb[s] = carbAct
                // Night 3: simulate low BG at step 90 with a genuine UNLOGGED 45 mg/dL fast rescue spike!
                // Night 5: simulate low BG at step 90 with ONLY loop suspension (0 insulin -> natural rebound, NO rescue!)
                val insStep = when {
                    n == 3 && s in 85..95 -> 0.0
                    n == 5 && s in 85..100 -> 0.0
                    n % 2 == 0 && s in 12..40 -> regimeBasalPer5m + 0.14 * sin((s - 12) * Math.PI / 28.0)
                    else -> regimeBasalPer5m
                }
                aInsNorm[s] = insStep

                var dg = -trueSg * g[s] * 5.0 - trueIsf * aInsNorm[s] + trueCsf * aCarb[s] + trueDrift5m
                // Force a dip before step 90 on nights 3 and 5 via extra insulin bolus effect so BG crosses < 4.2 mmol/L
                if ((n == 3 || n == 5) && s in 78..89) {
                    aInsNorm[s] += 0.12
                    dg = -trueSg * g[s] * 5.0 - trueIsf * aInsNorm[s] + trueCsf * aCarb[s] + trueDrift5m
                }
                // Inject unlogged 45 mg/dL rescue spike ONLY on night 3 starting at step 91
                if (n == 3 && s in 91..102) {
                    dg += 45.0 * PlantKernels.fastRescueStepFraction((s - 90) * 5.0)
                }
                g[s + 1] = (g[s] + dg).coerceIn(45.0, 320.0)
            }

            syntheticNights.add(
                BodyNightFeatures(
                    nightIndex = n,
                    eveningDate = "2026-01-${(n + 1).toString().padStart(2, '0')}",
                    startMs = startMs,
                    cgmGridMgdl = g,
                    cgmValid = valid,
                    insNormUnits5m = aInsNorm,
                    insPodUnits5m = aInsPod,
                    carbGrams5m = aCarb,
                    declaredCarbsAtStep = declaredCarbsAtStep,
                    todHours = todHours
                )
            )
        }

        val fit = BodyIdentifier.fit(
            nights = syntheticNights,
            nominalIsfMgdl = 40.0,
            nominalCsfMgdlPerG = 6.0
        )

        // Parameter recovery within tight synthetic tolerance
        assertEquals(trueIsf, fit.params.isfTrueMgdlPerU, 4.0)
        assertEquals(trueCsf, fit.params.csfTrueMgdlPerG, 0.8)
        assertEquals(trueSg, fit.params.sgPerMin, 0.0015)

        // Rescue excision: MUST detect night 3's unlogged rescue and MUST NOT false-fire on night 5's pure loop suspension!
        assertTrue(fit.excisedRescues.any { it.nightIndex == 3 }, "Should detect unlogged rescue on night 3")
        assertTrue(fit.excisedRescues.none { it.nightIndex == 5 }, "Must NOT false-fire on pure insulin suspension rebound on night 5")

        // Posterior covariance must be positive semi-definite and yield finite posterior draws
        val draw1 = fit.samplePosterior(seed = 42L, outerIdx = 0)
        val draw2 = fit.samplePosterior(seed = 42L, outerIdx = 1)
        assertTrue(draw1.isfTrueMgdlPerU > 5.0 && draw1.sgPerMin >= 0.0)
        assertTrue(abs(draw1.isfTrueMgdlPerU - draw2.isfTrueMgdlPerU) > 1e-6)
    }

    @Test
    fun `integralHorizonIdentification resists 10-minute CGM lag and carb timing jitter without attenuating ISF or CSF`() {
        val trueIsf = 34.0
        val trueCsf = 5.5
        val trueSg = 0.0018
        val trueDrift5m = 2.6
        val baseStart = ZonedDateTime.parse("2026-01-01T18:00:00Z").toInstant().toEpochMilli()
        val stepsPerNight = 162
        val syntheticNights = mutableListOf<BodyNightFeatures>()

        for (n in 0 until 14) {
            val startMs = baseStart + n * 86_400_000L
            val gTrue = DoubleArray(stepsPerNight + 1)
            val gCgm = DoubleArray(stepsPerNight + 1) // 2-step (10m) lagged CGM
            val valid = BooleanArray(stepsPerNight + 1) { true }
            val aInsNorm = DoubleArray(stepsPerNight)
            val aInsPod = DoubleArray(stepsPerNight)
            val aCarb = DoubleArray(stepsPerNight)
            val declaredAtStep = DoubleArray(stepsPerNight + 1)
            val todHours = DoubleArray(stepsPerNight)

            val regimeBasal = 0.032 + (n % 4) * 0.010
            gTrue[0] = 125.0 + (n % 3) * 15.0
            gCgm[0] = gTrue[0]
            val carbJitterSteps = if (n % 2 == 0) 3 else -2 // +/- 10-15 min carb absorption timing jitter!

            for (s in 0 until stepsPerNight) {
                todHours[s] = (18.0 + s * 5.0 / 60.0) % 24.0
                if (s == 16) declaredAtStep[s] = 50.0
                // Model feature uses nominal step 16, true plant uses jittered step 16 + carbJitterSteps
                aCarb[s] = if (s > 16) 50.0 * PlantKernels.mealCarbStepFraction((s - 16) * 5.0) else 0.0
                val trueCarbAct = if (s > 16 + carbJitterSteps) 50.0 * PlantKernels.mealCarbStepFraction((s - (16 + carbJitterSteps)) * 5.0) else 0.0
                aInsNorm[s] = regimeBasal + if (s in 16..50) 0.16 * sin((s - 16) * Math.PI / 34.0) else 0.0

                val dg = -trueSg * gTrue[s] * 5.0 - trueIsf * aInsNorm[s] + trueCsf * trueCarbAct + trueDrift5m
                gTrue[s + 1] = (gTrue[s] + dg).coerceIn(55.0, 320.0)
                // 10-minute exponential interstitial sensor lag (tau = 10 min -> alpha = 5/15 = 0.333)
                gCgm[s + 1] = gCgm[s] + (1.0 / 3.0) * (gTrue[s + 1] - gCgm[s])
            }
            syntheticNights.add(
                BodyNightFeatures(
                    nightIndex = n,
                    eveningDate = "2026-01-${(n + 1).toString().padStart(2, '0')}",
                    startMs = startMs,
                    cgmGridMgdl = gCgm,
                    cgmValid = valid,
                    insNormUnits5m = aInsNorm,
                    insPodUnits5m = aInsPod,
                    carbGrams5m = aCarb,
                    declaredCarbsAtStep = declaredAtStep,
                    todHours = todHours
                )
            )
        }

        val fit = BodyIdentifier.fit(syntheticNights, nominalIsfMgdl = 35.0, nominalCsfMgdlPerG = 5.5)
        assertEquals(trueIsf, fit.params.isfTrueMgdlPerU, 6.0, "ISF attenuated by CGM lag/jitter: ${fit.params.isfTrueMgdlPerU}")
        assertEquals(trueCsf, fit.params.csfTrueMgdlPerG, 1.2, "CSF attenuated by carb timing jitter: ${fit.params.csfTrueMgdlPerG}")

        // Regression test for PSD + joint rejection posterior sampling: 50 draws must preserve fasting equilibrium!
        val meanEq = fit.params.predictDelta5m(120.0, 0.045, 0.0, 0.0, 3.0)
        for (k in 0 until 50) {
            val draw = fit.samplePosterior(seed = 2026L, outerIdx = k)
            val drawEq = draw.predictDelta5m(120.0, 0.045, 0.0, 0.0, 3.0)
            assertTrue(abs(drawEq - meanEq) < 2.0, "Posterior draw #$k broke fasting equilibrium: drawEq=$drawEq vs meanEq=$meanEq")
            for (h in listOf(0.0, 3.0, 6.0)) {
                val diff = abs(draw.drift5mAtHour(h) - fit.params.drift5mAtHour(h))
                assertTrue(diff < 5.0, "Posterior draw #$k exploded drift at hour $h: diff=$diff")
            }
        }
    }

    @Test
    fun `nonlinearDynIsfPlant scales ISF with glucotoxicity and PEM recovers two-speed meal plus S_G`() {
        val params = BodyModelParams(
            isfTrueMgdlPerU = 26.0,
            csfTrueMgdlPerG = 2.0,
            csfSlowMgdlPerG = 2.2,
            sgPerMin = 0.0025,
            isfPodMgdlPerU = 26.0,
            alphaSite = 1.0,
            driftFourierCoeffs = listOf(4.2, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            useNonlinearDynIsf = true
        )
        assertEquals(26.0, params.effectiveIsfAtBg(110.0), 0.1)
        assertTrue(params.effectiveIsfAtBg(90.0) > 28.5, "Lower BG should be more sensitive")
        assertTrue(params.effectiveIsfAtBg(200.0) < 20.0, "High BG should exhibit glucotoxicity resistance")

        // Synthetic 10-night dataset generated by nonlinear DynISF(G) + two-speed meal + S_G = 0.0025
        val baseStart = ZonedDateTime.parse("2026-01-01T18:00:00Z").toInstant().toEpochMilli()
        val nights = (0 until 10).map { n ->
            val g = DoubleArray(163)
            val valid = BooleanArray(163) { true }
            val ai = DoubleArray(162)
            val ap = DoubleArray(162)
            val cf = DoubleArray(162)
            val cs = DoubleArray(162)
            val decl = DoubleArray(163)
            val tod = DoubleArray(162)
            g[0] = 105.0 + (n % 4) * 25.0
            val mealG = if (n % 2 == 0) 80.0 else 30.0
            decl[12] = mealG
            for (s in 0 until 162) {
                tod[s] = (18.0 + s * 5.0 / 60.0) % 24.0
                if (s > 12) {
                    cf[s] = mealG * PlantKernels.mealCarbStepFraction((s - 12) * 5.0)
                    cs[s] = mealG * PlantKernels.slowMealCarbStepFraction((s - 12) * 5.0)
                }
                ai[s] = 0.08 + (n % 3) * 0.02 + if (s in 12..54) (mealG / 80.0) * 0.14 * sin((s - 12) * Math.PI / 42.0) else 0.0
                val dg = params.predictDelta5m(g[s], ai[s], 0.0, cf[s], tod[s], slowCarbGrams5m = cs[s])
                g[s + 1] = (g[s] + dg).coerceIn(50.0, 320.0)
            }
            BodyNightFeatures(
                nightIndex = n,
                eveningDate = "2026-01-${(n + 1).toString().padStart(2, '0')}",
                startMs = baseStart + n * 86_400_000L,
                cgmGridMgdl = g,
                cgmValid = valid,
                insNormUnits5m = ai,
                insPodUnits5m = ap,
                carbGrams5m = cf,
                slowCarbGrams5m = cs,
                declaredCarbsAtStep = decl,
                todHours = tod
            )
        }

        val fit = BodyIdentifier.fitPem(nights, nominalIsfMgdl = 28.0, nominalCsfMgdlPerG = 4.5)
        assertEquals(26.0, fit.params.isfTrueMgdlPerU, 4.0)
        assertEquals(4.2, fit.params.csfTrueMgdlPerG + fit.params.csfSlowMgdlPerG, 0.8)
        assertEquals(0.0025, fit.params.sgPerMin, 0.0012)
        assertTrue(fit.params.csfSlowMgdlPerG > 1.2, "Should recover positive slow fat/protein tail: ${fit.params.csfSlowMgdlPerG}")

        // Rebalanced High-Sensitivity Stress Plant (1.45x ISF, lower S_G): preserves fasting equilibrium & fixed CR!
        val targetStressIsf = fit.params.isfTrueMgdlPerU * 1.45
        val targetStressSg = 0.0012
        val stressFit = BodyIdentifier.fitStressPlantAt(
            nights = nights,
            targetIsfMgdl = targetStressIsf,
            targetSgPerMin = targetStressSg,
            primaryParams = fit.params
        )
        assertEquals(targetStressIsf, stressFit.params.isfTrueMgdlPerU, 1e-6)
        assertEquals(targetStressSg, stressFit.params.sgPerMin, 1e-6)
        val primaryCr = fit.params.isfTrueMgdlPerU / (fit.params.csfTrueMgdlPerG + fit.params.csfSlowMgdlPerG)
        val stressCr = stressFit.params.isfTrueMgdlPerU / (stressFit.params.csfTrueMgdlPerG + stressFit.params.csfSlowMgdlPerG)
        assertEquals(primaryCr, stressCr, 1.5, "Stress plant should keep carb ratio close to primary ($primaryCr vs $stressCr)")
        val priEq = fit.params.predictDelta5m(130.0, 0.09, 0.0, 0.0, 3.0)
        val strEq = stressFit.params.predictDelta5m(130.0, 0.09, 0.0, 0.0, 3.0)
        assertTrue(abs(strEq - priEq) < 1.2, "Rebalanced stress plant broke fasting equilibrium: pri=$priEq str=$strEq")
    }
}
