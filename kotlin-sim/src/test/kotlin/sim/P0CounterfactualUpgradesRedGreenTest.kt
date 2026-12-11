package sim

import app.aaps.core.data.configuration.Constants
import java.io.File
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class P0CounterfactualUpgradesRedGreenTest {

    private fun buildSyntheticFeaturesWithUnloggedRescue(): List<BodyNightFeatures> {
        val trueIsf = 34.0
        val trueCsf = 5.8
        val trueSg = 0.0018
        val trueDrift5m = 2.5
        val baseStart = ZonedDateTime.parse("2026-01-10T18:00:00Z").toInstant().toEpochMilli()
        val steps = 162
        val nights = mutableListOf<BodyNightFeatures>()

        for (n in 0 until 8) {
            val startMs = baseStart + n * 86_400_000L
            val g = DoubleArray(steps + 1)
            val valid = BooleanArray(steps + 1) { true }
            val aInsNorm = DoubleArray(steps)
            val aInsPod = DoubleArray(steps)
            val aCarb = DoubleArray(steps)
            val aSlowCarb = DoubleArray(steps)
            val declaredCarbsAtStep = DoubleArray(steps + 1)
            val todHours = DoubleArray(steps)

            val regimeBasal = 0.032 + (n % 4) * 0.008
            g[0] = 120.0 + (n % 3) * 15.0

            for (s in 0 until steps) {
                todHours[s] = (18.0 + s * 5.0 / 60.0) % 24.0
                if (n % 2 == 0 && s == 12) declaredCarbsAtStep[s] = 45.0
                if (n % 2 == 0 && s > 12) {
                    val el = (s - 12) * 5.0
                    aCarb[s] = 45.0 * PlantKernels.mealCarbStepFraction(el)
                    aSlowCarb[s] = 45.0 * PlantKernels.slowMealCarbStepFraction(el)
                }
                var insStep = when {
                    n == 3 && s in 86..96 -> 0.0
                    n % 2 == 0 && s in 12..36 -> regimeBasal + 0.12 * sin((s - 12) * Math.PI / 24.0)
                    else -> regimeBasal
                }
                if (n == 3 && s in 76..87) {
                    insStep += 0.16 // induce low < 4.2 mmol/L (~60 mg/dL) around step 88 on carb-free Night 3
                }
                aInsNorm[s] = insStep

                var dg = -trueSg * g[s] * 5.0 - trueIsf * aInsNorm[s] +
                    trueCsf * 0.5 * aCarb[s] + trueCsf * 0.5 * aSlowCarb[s] + trueDrift5m
                // Inject genuine unlogged 48 mg/dL hypo rescue impulse ONLY on Night 3 starting at step 89
                if (n == 3 && s in 89..100) {
                    dg += 48.0 * PlantKernels.fastRescueStepFraction((s - 88) * 5.0)
                }
                g[s + 1] = (g[s] + dg).coerceIn(45.0, 320.0)
            }

            nights.add(
                BodyNightFeatures(
                    nightIndex = n,
                    eveningDate = "2026-01-${(10 + n).toString().padStart(2, '0')}",
                    startMs = startMs,
                    cgmGridMgdl = g,
                    cgmValid = valid,
                    insNormUnits5m = aInsNorm,
                    insPodUnits5m = aInsPod,
                    carbGrams5m = aCarb,
                    declaredCarbsAtStep = declaredCarbsAtStep,
                    todHours = todHours,
                    slowCarbGrams5m = aSlowCarb
                )
            )
        }
        return nights
    }

    @Test
    fun `P0_1a fitStressPlantAt excises unlogged hypo rescues before computing cleanedResidualsByNight`() {
        val nights = buildSyntheticFeaturesWithUnloggedRescue()
        val primaryFit = BodyIdentifier.fitPem(nights, nominalIsfMgdl = 34.0, nominalCsfMgdlPerG = 5.8)
        assertTrue(primaryFit.excisedRescues.any { it.nightIndex == 3 }, "Primary fitPem must detect Night 3 unlogged rescue")

        val stressFit = BodyIdentifier.fitStressPlantAt(
            nights = nights,
            targetIsfMgdl = 44.0,
            targetSgPerMin = 0.0016,
            primaryParams = primaryFit.params
        )

        assertTrue(
            stressFit.excisedRescues.any { it.nightIndex == 3 },
            "fitStressPlantAt must also populate excisedRescues for Night 3"
        )

        // Compare peak residual in rescue window [88..100] against raw unexcised dy - pred
        val n3 = nights[3]
        val stressRes3 = stressFit.cleanedResidualsByNight[3]!!
        var rawSpikeSum = 0.0
        var cleanedSpikeSum = 0.0
        for (s in 89..98) {
            val rawDy = n3.cgmGridMgdl[s + 1] - n3.cgmGridMgdl[s]
            val pred = stressFit.params.predictDelta5m(
                currentBgMgdl = n3.cgmGridMgdl[s],
                insNormUnits5m = n3.insNormUnits5m[s],
                insPodUnits5m = n3.insPodUnits5m[s],
                carbGrams5m = n3.carbGrams5m[s],
                todHour = n3.todHours[s],
                slowCarbGrams5m = n3.slowCarbGrams5m[s]
            )
            rawSpikeSum += (rawDy - pred)
            cleanedSpikeSum += stressRes3[s]
        }
        assertTrue(
            cleanedSpikeSum < rawSpikeSum - 30.0,
            "Stress plant cleaned residuals must excise the ~48 mg/dL unlogged rescue spike (cleaned=$cleanedSpikeSum vs raw=$rawSpikeSum)"
        )
    }

    @Test
    fun `P0_1b deconvolveResidualsForParams reproduces historical CGM across posterior body draws and TournamentRunner defaults to NIGHT_MATCHED`() {
        val nights = buildSyntheticFeaturesWithUnloggedRescue()
        val primaryFit = BodyIdentifier.fitPem(nights, nominalIsfMgdl = 34.0, nominalCsfMgdlPerG = 5.8)

        // Posterior draw with noticeably shifted ISF (e.g. 46 vs ~34 mg/dL/U)
        val shiftedDraw = primaryFit.params.copy(isfTrueMgdlPerU = 46.0, isfPodMgdlPerU = 46.0)
        val reDeconvolved = BodyIdentifier.deconvolveResidualsForParams(
            nights = nights,
            params = shiftedDraw,
            adjustedDeltasByNight = primaryFit.adjustedDeltasByNight
        )

        // Replay calm Night 0 (no excised rescue) with historical insulin/carbs + shiftedDraw + reDeconvolved[0]
        val n0 = nights[0]
        val e0 = reDeconvolved[0]!!
        val simG = DoubleArray(163)
        simG[0] = n0.cgmGridMgdl[0]
        var sqErr = 0.0
        for (s in 0 until 162) {
            val d = shiftedDraw.predictDelta5m(
                currentBgMgdl = simG[s],
                insNormUnits5m = n0.insNormUnits5m[s],
                insPodUnits5m = n0.insPodUnits5m[s],
                carbGrams5m = n0.carbGrams5m[s],
                todHour = n0.todHours[s],
                slowCarbGrams5m = n0.slowCarbGrams5m[s]
            ) + e0[s]
            simG[s + 1] = (simG[s] + d).coerceIn(39.0, 400.0)
            val err = simG[s + 1] - n0.cgmGridMgdl[s + 1]
            sqErr += err * err
        }
        val rmse = sqrt(sqErr / 162.0)
        assertTrue(rmse < 0.25, "Per-draw night-matched deconvolution must reproduce historical CGM cleanly (got RMSE=$rmse mg/dL)")

        // Verify TournamentRunner.runFromFile defaults residualPairingMode to NIGHT_MATCHED on a fast 4-night fixture
        val tmpReplay = buildMiniReplayJsonFile(numDays = 5)
        try {
            val report = TournamentRunner.runFromFile(
                replayPath = tmpReplay.absolutePath,
                outPath = null,
                stage = "A",
                outerDrawsPrimary = 2,
                outerDrawsStress = 1,
                innerReplicates = 1,
                threads = 2,
                selectedPolicyNames = setOf("P0", "P5a"),
                numNights = 4
            )
            assertEquals(ResidualPairingMode.NIGHT_MATCHED.name, report.residualPairingMode)
        } finally {
            tmpReplay.delete()
        }
    }

    @Test
    fun `P0_2a simulateEvening expands 180m eCarbs in physiological plant instead of dumping instantaneously at t0`() {
        val (fastDataset, body) = buildMealDataset(carbGrams = 36.0, carbDurationMs = 0L)
        val (eCarbDataset, _) = buildMealDataset(carbGrams = 36.0, carbDurationMs = 180 * 60_000L)

        val zeroRes = DoubleArray(162)
        val noCorr = ManualCorrectionModel.fit(emptyList())
        val rescue = SyntheticRescuePolicy()
        val p0 = PolicyConfig(name = "P0")

        val fastCtx = ClosedLoopSimulator.prepareNightContext(fastDataset.nights[0], fastDataset)
        val eCarbCtx = ClosedLoopSimulator.prepareNightContext(eCarbDataset.nights[0], eCarbDataset)

        val fastRoll = ClosedLoopSimulator.simulateEvening(
            ctx = fastCtx, bodyParams = body, residualTrajectory = zeroRes,
            manualCorrModel = noCorr, rescuePolicy = rescue, policy = p0,
            seed = 1L, outerIdx = 0, innerIdx = 0, nightSlot = 0, carbErrorSigma = 0.0
        )
        val eCarbRoll = ClosedLoopSimulator.simulateEvening(
            ctx = eCarbCtx, bodyParams = body, residualTrajectory = zeroRes,
            manualCorrModel = noCorr, rescuePolicy = rescue, policy = p0,
            seed = 1L, outerIdx = 0, innerIdx = 0, nightSlot = 0, carbErrorSigma = 0.0
        )

        // Meal is at 18:15 (step 3); at 19:00 (step 12, +45m), 180m eCarbs has only released ~25% of its chunks vs 100% immediate dump!
        val fastBgAt45m = fastRoll.simCgmMgdl[12]
        val eCarbBgAt45m = eCarbRoll.simCgmMgdl[12]
        assertTrue(
            eCarbBgAt45m < fastBgAt45m - 15.0,
            "180m eCarbs plant rollout must rise much more gradually at +45m than 0m instant carb dump (eCarb=$eCarbBgAt45m vs fast=$fastBgAt45m)"
        )
    }

    @Test
    fun `P0_2b prepareNightContext truncates straddling temp basals at startMs and enactTempBasal floors to 0_05`() {
        val (baseDs, body) = buildMealDataset(carbGrams = 0.0, carbDurationMs = 0L, initialBgMgdl = 175.0)
        val startMs = baseDs.nights[0].startMs
        // Temp basal started at 17:50 (startMs - 10m) with storedDurationMs = 25m (leaking 15m past 18:00!)
        val straddlingTb = RawTempBasalRecord(
            startMs = startMs - 10 * 60_000L,
            rateUhr = 2.40,
            storedDurationMs = 25 * 60_000L,
            enactedDurationMinAtStart = null
        )
        val dsWithTb = baseDs.copy(allTempBasals = listOf(straddlingTb))
        val ctx = ClosedLoopSimulator.prepareNightContext(dsWithTb.nights[0], dsWithTb)

        assertEquals(1, ctx.frozenTempBasals.size)
        val frozenTb = ctx.frozenTempBasals.single()
        assertEquals(
            10 * 60_000L,
            frozenTb.storedDurationMs,
            "Straddling temp basal must be truncated cleanly at startMs (10m elapsed, zero post-startMs hindsight)"
        )
        assertTrue(frozenTb.startMs + frozenTb.storedDurationMs <= startMs)

        // Verify SafetyPlugin floorTo(0.05) temp-basal quantization helper used by ClosedLoopSimulator.enactTempBasal
        assertEquals(3.30, ClosedLoopSimulator.quantizeTempBasalRate(3.34), 1e-9)
        assertEquals(3.95, ClosedLoopSimulator.quantizeTempBasalRate(3.96), 1e-9)
        assertEquals(0.90, ClosedLoopSimulator.quantizeTempBasalRate(0.94), 1e-9)
    }

    @Test
    fun `P0_3a BolusWizardModel parses Nightscout BCR and dynamically shrinks bolus when 125pct profile automation is disabled`() {
        // Representative Bolus Wizard record structure (32g carbs, 62.54g COB, 65% percentageCorrection, AAPS 4.0 unscaled IOB)
        val bcrJson = """
            {"basalIOB":-1.07,"bolusIOB":9.05,"carbs":32.0,"carbsInsulin":6.4516129,"cob":62.54,"cobInsulin":12.608871,"dateCreated":1796582365000,"glucoseDifference":0.0,"glucoseInsulin":0.0,"glucoseTrend":0.0,"glucoseValue":162.0,"ic":4.96,"id":4393,"isValid":true,"isf":27.0,"note":"","otherCorrection":0.0,"percentageCorrection":65,"profileName":"Mar 1 copy (125%)","superbolusInsulin":0.0,"targetBGHigh":165.0,"targetBGLow":155.0,"timestamp":1796582365000,"totalInsulin":4.40,"trendInsulin":0.0,"wasBasalIOBUsed":true,"wasBolusIOBUsed":true,"wasCOBUsed":true,"wasGlucoseUsed":true,"wasSuperbolusUsed":false,"wasTempTargetUsed":false,"wasTrendUsed":false,"wereCarbsUsed":true}
        """.trimIndent()

        val parsed = NightDatasetBuilder.parseBolusWizardRecord(1796582365000L, bcrJson)
        assertNotNull(parsed, "NightDatasetBuilder.parseBolusWizardRecord must parse Nightscout bolusCalculatorResult JSON")
        val rec = parsed!!
        assertEquals(32.0, rec.carbsGrams, 1e-6)
        assertEquals(65, rec.percentageCorrection)
        assertTrue(rec.wasCobUsed && rec.wasBasalIobUsed && rec.unscaledIobMode)

        // At 125% profile (CR = 6.2 / 1.25 = 4.96 g/U): ((32 + 62.54)/4.96)*0.65 - (9.05 - 1.07) = 12.3897 - 7.98 = 4.4097 -> 4.40 U
        val doseAt125 = BolusWizardModel.computeBolusUnits(
            record = rec,
            carbsGrams = 32.0,
            activeIcGramsPerU = 4.96,
            isfForCarbsMgdlPerU = 27.0,
            simBgMgdl = 162.0,
            shortAvgDeltaMgdlPer5m = 0.0,
            targetLowMgdl = 155.0,
            targetHighMgdl = 165.0,
            otherCobGrams = 62.54,
            bolusIobUnits = 9.05,
            basalIobUnits = -1.07
        )
        // Counterfactual 100% profile (CR = 6.2 g/U): ((32 + 62.54)/6.2)*0.65 - (9.05 - 1.07) = 9.9114 - 7.98 = 1.9314 -> 1.95 U
        val doseAt100 = BolusWizardModel.computeBolusUnits(
            record = rec,
            carbsGrams = 32.0,
            activeIcGramsPerU = 6.20,
            isfForCarbsMgdlPerU = 27.0,
            simBgMgdl = 162.0,
            shortAvgDeltaMgdlPer5m = 0.0,
            targetLowMgdl = 155.0,
            targetHighMgdl = 165.0,
            otherCobGrams = 62.54,
            bolusIobUnits = 9.05,
            basalIobUnits = -1.07
        )
        assertEquals(4.40, doseAt125, 0.051)
        assertEquals(1.95, doseAt100, 0.051)
        assertTrue(doseAt125 - doseAt100 >= 2.40, "125% CR shrinkage must inflate wizard bolus by ~2.45 U")

        // Full closed-loop test: disabling a 125% profile switch prior to a wizard meal bolus reduces total simulated insulin
        val (wizDs, body) = buildMealDatasetWithWizardAnd125Switch(rec)
        val ctx = ClosedLoopSimulator.prepareNightContext(wizDs.nights[0], wizDs)
        val zeroRes = DoubleArray(162)
        val noCorr = ManualCorrectionModel.fit(emptyList())
        val rescue = SyntheticRescuePolicy()

        val rollWith125 = ClosedLoopSimulator.simulateEvening(
            ctx = ctx, bodyParams = body, residualTrajectory = zeroRes,
            manualCorrModel = noCorr, rescuePolicy = rescue,
            policy = PolicyConfig(name = "P0_125on"),
            seed = 7L, outerIdx = 0, innerIdx = 0, nightSlot = 0, carbErrorSigma = 0.0
        )
        val rollWithout125 = ClosedLoopSimulator.simulateEvening(
            ctx = ctx, bodyParams = body, residualTrajectory = zeroRes,
            manualCorrModel = noCorr, rescuePolicy = rescue,
            policy = PolicyConfig(name = "P_125off", overrideAutomationEventsJson = "[]", enableDynamicBolusWizard = true),
            seed = 7L, outerIdx = 0, innerIdx = 0, nightSlot = 0, carbErrorSigma = 0.0
        )
        val rollWithout125FrozenWizard = ClosedLoopSimulator.simulateEvening(
            ctx = ctx, bodyParams = body, residualTrajectory = zeroRes,
            manualCorrModel = noCorr, rescuePolicy = rescue,
            policy = PolicyConfig(name = "P_125off_frozen", overrideAutomationEventsJson = "[]", enableDynamicBolusWizard = false),
            seed = 7L, outerIdx = 0, innerIdx = 0, nightSlot = 0, carbErrorSigma = 0.0
        )
        // Verify dynamic BolusWizardModel shrank the 18:15 wizard bolus by >1.2 U when 125% gorge profile switch is disabled,
        // raised +90m post-meal BG vs frozen bolus replay, and reduced total closed-loop insulin!
        assertTrue(
            rollWith125.wizardBolusUnits > rollWithout125.wizardBolusUnits + 1.2,
            "Disabling 125% profile must shrink dynamic wizard bolus by >1.2 U (125on=${rollWith125.wizardBolusUnits} vs 125off=${rollWithout125.wizardBolusUnits})"
        )
        assertTrue(
            rollWithout125.simCgmMgdl[21] > rollWithout125FrozenWizard.simCgmMgdl[21] + 2.0,
            "Dynamic BolusWizardModel must raise +90m post-meal BG vs frozen 125%-inflated bolus (dyn=${rollWithout125.simCgmMgdl[21]} vs frozen=${rollWithout125FrozenWizard.simCgmMgdl[21]})"
        )
        assertTrue(
            rollWithout125.metrics.totalInsulinUnits < rollWith125.metrics.totalInsulinUnits - 0.5,
            "Disabling 125% gorge rule must reduce wizard + loop insulin (125on=${rollWith125.metrics.totalInsulinUnits} vs 125off=${rollWithout125.metrics.totalInsulinUnits})"
        )
    }

    @Test
    fun `P0_3b AwakeTrendAwareRescuePolicy triggers preemptively at 7_33 DoubleDown awake and preserves 4_2 alarm delay during sleep`() {
        val policy = AwakeTrendAwareRescuePolicy.default()
        val awake1920Ms = ZonedDateTime.parse("2030-03-06T19:20:00Z").toInstant().toEpochMilli()
        val sleep0230Ms = ZonedDateTime.parse("2030-03-07T02:30:00Z").toInstant().toEpochMilli()

        // Evening walk live state: BG = 7.33 mmol/L (132.0 mg/dL), delta5m = -1.17 mmol/L (-21.1 mg/dL), netIob = 12.3 U
        val awakeRescue = policy.maybeSchedule(
            simBgMgdl = 7.33 * Constants.MMOLL_TO_MGDL,
            stepIdx = 16,
            lastRescueScheduledStep = -100,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -1.17 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 12.3,
            nowMs = awake1920Ms,
            timezoneId = "Europe/London"
        )
        assertNotNull(awakeRescue, "Awake 7.33 mmol/L DoubleDown with 12.3U IOB must trigger preemptive rescue")
        assertEquals(15.0, awakeRescue!!.grams, 1e-6)
        assertTrue(awakeRescue.latencyMinutes in 2..5, "Awake trend rescue latency must be 2..5 min, got ${awakeRescue.latencyMinutes}")
        assertEquals(17, awakeRescue.deliveryStep, "2..5 min latency must deliver on the very next 5m step (step 17)")

        // Awake at 7.33 mmol/L with low IOB (2.0 U) -> must NOT preemptively rescue
        val lowIobAwake = policy.maybeSchedule(
            simBgMgdl = 7.33 * Constants.MMOLL_TO_MGDL,
            stepIdx = 16,
            lastRescueScheduledStep = -100,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -1.17 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 2.0,
            nowMs = awake1920Ms,
            timezoneId = "Europe/London"
        )
        assertNull(lowIobAwake, "Low IOB (2.0 U <= 4.5 U) at 7.33 mmol/L must not trigger high-IOB preemptive rescue")

        // Asleep at 02:30 (23:30-07:00 window): even with BG = 7.0 mmol/L, delta = -1.1 mmol/L, IOB = 6.0 U -> NO awake rescue!
        val sleepAbove42 = policy.maybeSchedule(
            simBgMgdl = 7.0 * Constants.MMOLL_TO_MGDL,
            stepIdx = 102,
            lastRescueScheduledStep = -100,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -1.1 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 6.0,
            nowMs = sleep0230Ms,
            timezoneId = "Europe/London"
        )
        assertNull(sleepAbove42, "During 23:30-07:00 sleep, rescue must NOT fire above 4.2 mmol/L")

        // Asleep at 02:30 once BG crosses < 4.2 mmol/L (3.9 mmol/L) -> fires with 10-30m wake-up latency (2..6 steps)
        val sleepLow = policy.maybeSchedule(
            simBgMgdl = 3.9 * Constants.MMOLL_TO_MGDL,
            stepIdx = 102,
            lastRescueScheduledStep = -100,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -0.4 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 1.5,
            nowMs = sleep0230Ms,
            timezoneId = "Europe/London"
        )
        assertNotNull(sleepLow, "During 23:30-07:00 sleep, < 4.2 mmol/L must trigger nocturnal alarm rescue")
        assertTrue(sleepLow!!.deliveryStep - 102 in 2..6, "Sleep alarm wake-up delay must be 10..30m (2..6 steps)")
    }

    // --- Synthetic test dataset builders ---

    private fun buildMealDataset(
        carbGrams: Double,
        carbDurationMs: Long,
        initialBgMgdl: Double = 115.0
    ): Pair<LoadedReplayDataset, BodyModelParams> {
        val startMs = ZonedDateTime.parse("2026-01-15T18:00:00Z").toInstant().toEpochMilli()
        val sched = BaseProfileSchedule(
            name = "TestProfile",
            isMmol = true,
            timezoneId = "Europe/London",
            diaHours = 9.0,
            peakMinutes = 75,
            basalBlocks = listOf(TimedBlock(0, 0.95)),
            isfBlocks = listOf(TimedBlock(0, 2.2)),
            icBlocks = listOf(TimedBlock(0, 6.2)),
            targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
        )
        val ps = listOf(ProfileSwitchEvent(startMs - 10 * 86_400_000L, sched, 100, 0L))
        val pt = ProfileTimeline(ps)

        val sgvs = mutableListOf<SgvSample>()
        var t = startMs - 8 * 86_400_000L
        while (t <= startMs + 14 * 3_600_000L) {
            sgvs.add(SgvSample(t, initialBgMgdl))
            t += 300_000L
        }
        val boluses = mutableListOf<BolusSample>()
        val carbs = mutableListOf<CarbSample>()
        val rawCarbs = mutableListOf<Triple<Long, Double, Long>>()
        for (d in 1..8) {
            val base = startMs - d * 86_400_000L
            boluses.add(BolusSample(base + 4 * 3_600_000L, 12.0, false))
            boluses.add(BolusSample(base + 12 * 3_600_000L, 12.0, false))
            carbs.add(CarbSample(base + 4 * 3_600_000L, 75.0))
            carbs.add(CarbSample(base + 12 * 3_600_000L, 75.0))
        }
        if (carbGrams > 0.0) {
            val mealMs = startMs + 15 * 60_000L // 18:15 (step 3)
            rawCarbs.add(Triple(mealMs, carbGrams, carbDurationMs))
            carbs.addAll(CarbExpander.expand(mealMs, carbGrams, carbDurationMs))
            boluses.add(BolusSample(mealMs, 3.0, false))
        }
        boluses.sortBy { it.timestampMs }
        carbs.sortBy { it.timestampMs }

        val tddEngine = TddCalculatorEngine(
            startMs = sgvs.first().timestampMs,
            endMs = sgvs.last().timestampMs + 600_000L,
            boluses = boluses,
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = pt
        )
        val night = NightDatasetBuilder.buildSingleNight(
            nightIndex = 0,
            eveningStartMs = startMs,
            timezoneId = "Europe/London",
            allSgvs = sgvs,
            allBoluses = boluses,
            allCarbs = carbs,
            allTempBasals = emptyList(),
            allTempTargets = emptyList(),
            allProfileSwitches = emptyList(),
            allSiteChangesMs = emptyList(),
            allSettingsExportsMs = emptyList(),
            profileTimeline = pt,
            rawCarbRecords = rawCarbs
        )
        val ds = LoadedReplayDataset(
            settings = ControllerSettings(),
            timezoneId = "Europe/London",
            allSgvs = sgvs,
            allBoluses = boluses,
            allCarbs = carbs,
            allTempBasals = emptyList(),
            allTempTargets = emptyList(),
            allProfileSwitches = ps,
            allSiteChangesMs = emptyList(),
            allSettingsExportsMs = emptyList(),
            profileTimeline = pt,
            tddEngine = tddEngine,
            nights = listOf(night)
        )
        val body = BodyModelParams(
            isfTrueMgdlPerU = 36.0,
            csfTrueMgdlPerG = 4.0,
            csfSlowMgdlPerG = 2.0,
            sgPerMin = 0.0018,
            isfPodMgdlPerU = 36.0,
            alphaSite = 1.0,
            driftFourierCoeffs = listOf(3.8, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        )
        return ds to body
    }

    private fun buildMealDatasetWithWizardAnd125Switch(templateRec: BolusWizardRecord): Pair<LoadedReplayDataset, BodyModelParams> {
        val (baseDs, body) = buildMealDataset(carbGrams = 0.0, carbDurationMs = 0L, initialBgMgdl = 160.0)
        val startMs = baseDs.nights[0].startMs
        // Step 0 (18:00): automation fires 125% profile switch for 30m when BG >= 6.0 mmol/L
        val gorgeAutoJson = """
            [
              {
                "id": "gorge-125",
                "title": "fast velocity gorge",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerBg\\\",\\\"data\\\":{\\\"bg\\\":6.0,\\\"units\\\":\\\"mmol\\\",\\\"comparator\\\":\\\"IS_EQUAL_OR_GREATER\\\"}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionProfileSwitchPercent\",\"data\":{\"percentage\":125.0,\"durationInMinutes\":30}}"
                ]
              }
            ]
        """.trimIndent()

        // Step 3 (18:15): user logs 45g meal via Bolus Wizard with 80% percentageCorrection
        val mealMs = startMs + 15 * 60_000L
        val wizRec = templateRec.copy(
            timestampMs = mealMs,
            carbsGrams = 45.0,
            percentageCorrection = 80,
            totalCalculatedUnits = 7.25,
            unscaledIobMode = true
        )
        val newCarbs = (baseDs.allCarbs + CarbSample(mealMs, 45.0)).sortedBy { it.timestampMs }
        val newBoluses = (baseDs.allBoluses + BolusSample(mealMs + 2_000L, 7.25, false)).sortedBy { it.timestampMs }
        val rawCarbs = listOf(Triple(mealMs, 45.0, 0L))
        val night = NightDatasetBuilder.buildSingleNight(
            nightIndex = 0,
            eveningStartMs = startMs,
            timezoneId = "Europe/London",
            allSgvs = baseDs.allSgvs,
            allBoluses = newBoluses,
            allCarbs = newCarbs,
            allTempBasals = emptyList(),
            allTempTargets = emptyList(),
            allProfileSwitches = emptyList(),
            allSiteChangesMs = emptyList(),
            allSettingsExportsMs = emptyList(),
            profileTimeline = baseDs.profileTimeline,
            rawCarbRecords = rawCarbs,
            allBolusWizards = listOf(wizRec)
        )
        val ds = baseDs.copy(
            settings = baseDs.settings.copy(automationEventsJson = gorgeAutoJson),
            allBoluses = newBoluses,
            allCarbs = newCarbs,
            nights = listOf(night),
            allBolusWizards = listOf(wizRec)
        )
        return ds to body
    }

    private fun buildMiniReplayJsonFile(numDays: Int): File {
        val tmp = File.createTempFile("mini-p0-replay-", ".json")
        val endZdt = ZonedDateTime.parse("2026-02-01T10:00:00Z")
        val startZdt = endZdt.minusDays((numDays + 8).toLong())
        val entries = StringBuilder("[")
        var t = startZdt.toInstant().toEpochMilli()
        val endMs = endZdt.toInstant().toEpochMilli()
        var first = true
        while (t <= endMs) {
            if (!first) entries.append(",")
            first = false
            entries.append("""{"date":$t,"sgv":118.0}""")
            t += 300_000L
        }
        entries.append("]")
        val profTs = startZdt.toInstant().toEpochMilli()
        val profileJsonEscaped = """{\"units\":\"mmol\",\"timezone\":\"Europe/London\",\"dia\":9.0,\"basal\":[{\"time\":\"00:00\",\"timeAsSeconds\":0,\"value\":0.95}],\"sens\":[{\"time\":\"00:00\",\"timeAsSeconds\":0,\"value\":2.2}],\"carbratio\":[{\"time\":\"00:00\",\"timeAsSeconds\":0,\"value\":6.5}],\"target_low\":[{\"time\":\"00:00\",\"timeAsSeconds\":0,\"value\":5.5}],\"target_high\":[{\"time\":\"00:00\",\"timeAsSeconds\":0,\"value\":5.5}]}"""
        val treatments = StringBuilder("[")
        treatments.append("""{"eventType":"Profile Switch","date":$profTs,"percentage":100,"duration":0,"profile":"Base","profileJson":"$profileJsonEscaped"}""")
        var dMs = profTs + 6 * 3_600_000L
        while (dMs < endMs) {
            treatments.append(""",""").append("""{"eventType":"Meal Bolus","date":$dMs,"insulin":6.0,"carbs":40.0}""")
            dMs += 12 * 3_600_000L
        }
        treatments.append("]")
        val root = """
            {
              "controllerConfig": {
                "insulinPeakMinutes": 75,
                "insulinDiaHours": 9.0,
                "useDynamicSensitivity": true,
                "dynIsfAdjustPercent": 75.0,
                "dynIsfAdjustSensitivity": true,
                "automationEventsJson": "[]"
              },
              "entries": $entries,
              "treatments": $treatments
            }
        """.trimIndent()
        tmp.writeText(root)
        return tmp
    }
}
