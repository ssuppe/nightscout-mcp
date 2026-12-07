package sim

import app.aaps.core.interfaces.aps.IobTotal
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SimulatorPerformanceTest {

    private fun sampleProfile(): BaseProfileSchedule = BaseProfileSchedule(
        name = "Synthetic",
        isMmol = true,
        timezoneId = "Europe/London",
        diaHours = 9.0,
        peakMinutes = 75,
        basalBlocks = listOf(
            TimedBlock(0, 0.95),
            TimedBlock(4 * 3600, 1.15),
            TimedBlock(9 * 3600, 0.85),
            TimedBlock(18 * 3600, 1.00),
            TimedBlock(21 * 3600, 0.95)
        ),
        isfBlocks = listOf(TimedBlock(0, 2.0)),
        icBlocks = listOf(TimedBlock(0, 8.0)),
        targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
    )

    private fun assertIobClose(expected: IobTotal, actual: IobTotal, idx: Int, label: String = "") {
        val tol = 1e-9
        assertEquals(expected.time, actual.time, "$label[$idx].time")
        assertEquals(expected.lastBolusTime, actual.lastBolusTime, "$label[$idx].lastBolusTime")
        assertTrue(abs(expected.iob - actual.iob) <= tol, "$label[$idx].iob exp=${expected.iob} act=${actual.iob}")
        assertTrue(abs(expected.activity - actual.activity) <= tol, "$label[$idx].activity exp=${expected.activity} act=${actual.activity}")
        assertTrue(abs(expected.basaliob - actual.basaliob) <= tol, "$label[$idx].basaliob exp=${expected.basaliob} act=${actual.basaliob}")
        assertTrue(abs(expected.bolussnooze - actual.bolussnooze) <= tol, "$label[$idx].bolussnooze exp=${expected.bolussnooze} act=${actual.bolussnooze}")
        assertTrue(abs(expected.netbasalinsulin - actual.netbasalinsulin) <= tol, "$label[$idx].netbasalinsulin exp=${expected.netbasalinsulin} act=${actual.netbasalinsulin}")
        assertTrue(abs(expected.hightempinsulin - actual.hightempinsulin) <= tol, "$label[$idx].hightempinsulin exp=${expected.hightempinsulin} act=${actual.hightempinsulin}")
        assertTrue(abs(expected.netInsulin - actual.netInsulin) <= tol, "$label[$idx].netInsulin exp=${expected.netInsulin} act=${actual.netInsulin}")
        val eZt = expected.iobWithZeroTemp
        val aZt = actual.iobWithZeroTemp
        if (eZt != null && aZt != null) {
            assertIobClose(eZt, aZt, idx, "$label.zt")
        } else {
            assertEquals(eZt == null, aZt == null, "$label[$idx].iobWithZeroTemp nullness")
        }
    }

    @Test
    fun `fast batched calculateSmbIobArray matches per-slot reference bit-for-bit`() {
        val base = sampleProfile()
        // 2026-10-25 00:00Z crosses UK DST fallback (01:00 UTC -> 02:00 BST -> 01:00 GMT)
        val t0 = Instant.parse("2026-10-25T00:00:00Z").toEpochMilli()
        val switches = listOf(
            ProfileSwitchEvent(t0 - 24 * 3_600_000L, base, 100, 0L, 0),
            ProfileSwitchEvent(t0 - 3 * 3_600_000L, base, 115, 90 * 60_000L, 0),
            ProfileSwitchEvent(t0 + 1 * 3_600_000L, base, 85, 120 * 60_000L, 0)
        )
        val pt = ProfileTimeline(switches)

        val boluses = (0 until 24).map { i ->
            BolusSample(t0 - (24 - i) * 20 * 60_000L + 17_000L, 0.25 + (i % 5) * 0.35, isSmb = (i % 4 != 0))
        }
        val tbs = (0 until 80).map { i ->
            RawTempBasalRecord(
                startMs = t0 - (80 - i) * 6 * 60_000L,
                rateUhr = (i % 7) * 0.45,
                storedDurationMs = 30 * 60_000L,
                enactedDurationMinAtStart = 30
            )
        }

        val nowMs = t0 + 90 * 60_000L
        val ref = Array(48) { idx ->
            IobHistoryMath.calculateIobAt(
                evalTimeMs = nowMs + idx * 300_000L,
                nowMs = nowMs,
                boluses = boluses,
                tempBasals = tbs,
                profileTimeline = pt,
                sensitivityRatioForBasal = 1.12,
                bolusSnoozeDivisor = 2.0,
                includeZeroTempAfterNow = true
            )
        }
        val fast = IobHistoryMath.calculateSmbIobArray(
            nowMs = nowMs,
            boluses = boluses,
            tempBasals = tbs,
            profileTimeline = pt,
            sensitivityRatio = 1.12,
            exerciseMode = false,
            halfBasalExerciseTarget = 160,
            isTempTarget = false,
            effectiveTargetMgdl = 99.0,
            bolusSnoozeDivisor = 2.0
        )

        assertEquals(48, fast.size)
        for (i in 0 until 48) {
            assertIobClose(ref[i], fast[i], i, "smbIob")
        }
    }

    @Test
    fun `DST-exact local seconds calculation matches ZonedDateTime across UK transitions`() {
        val zone = ZoneId.of("Europe/London")
        val base = sampleProfile()
        val switches = listOf(ProfileSwitchEvent(0L, base, 100, 0L, 0))
        val pt = ProfileTimeline(switches)
        val probeInstants = listOf(
            Instant.parse("2026-01-15T03:59:59Z"),
            Instant.parse("2026-03-29T00:30:00Z"),
            Instant.parse("2026-03-29T01:30:00Z"),
            Instant.parse("2026-07-10T20:45:00Z"),
            Instant.parse("2026-10-25T00:30:00Z"),
            Instant.parse("2026-10-25T01:30:00Z"),
            Instant.parse("2026-12-01T18:00:00Z")
        )
        for (inst in probeInstants) {
            val ms = inst.toEpochMilli()
            val zdt = inst.atZone(zone)
            val sec = zdt.hour * 3600 + zdt.minute * 60 + zdt.second
            val expectedBasal = base.basalBlocks.last { it.timeAsSeconds <= sec }.value
            val actual = pt.basalForSwitchAt(switches[0], ms)
            assertEquals(expectedBasal, actual, 1e-9, "Mismatch at $inst")
        }
    }

    @Test
    fun `single-thread closed-loop rollout throughput meets N100 speedup target`() {
        val base = sampleProfile()
        val startMs = Instant.parse("2026-12-01T18:00:00Z").toEpochMilli()
        val frozenSgvs = (0..120).map { k -> SgvSample(startMs - (120 - k) * 300_000L, 125.0) }
        val frozenBoluses = (0 until 15).map { k -> BolusSample(startMs - (15 - k) * 25 * 60_000L, 0.4, isSmb = k % 3 != 0) }
        val frozenTbs = (0 until 80).map { k ->
            RawTempBasalRecord(startMs - (80 - k) * 5 * 60_000L, 0.95 + (k % 3) * 0.25, 30 * 60_000L, 30)
        }
        val frozenPs = listOf(ProfileSwitchEvent(startMs - 24 * 3_600_000L, base, 100, 0L, 0))
        val frozenSens = (0..120).map { k -> LoopSensSample(startMs - (120 - k) * 300_000L, 28.0) }
        val pt = ProfileTimeline(frozenPs)
        val night = NightDatasetBuilder.buildSingleNight(
            nightIndex = 0,
            eveningStartMs = startMs,
            timezoneId = "Europe/London",
            allSgvs = frozenSgvs + (1..162).map { SgvSample(startMs + it * 300_000L, 125.0) },
            allBoluses = frozenBoluses + listOf(BolusSample(startMs + 25 * 60_000L, 4.5, false)),
            allCarbs = listOf(CarbSample(startMs + 30 * 60_000L, 50.0)),
            allTempBasals = frozenTbs,
            allTempTargets = emptyList(),
            allProfileSwitches = emptyList(),
            allSiteChangesMs = listOf(startMs - 20 * 3_600_000L),
            allSettingsExportsMs = listOf(startMs - 20 * 3_600_000L),
            profileTimeline = pt
        )
        // Pre-warm immutable pre-18:00 meal-data caches just like prepareNightContext() does in production
        val preIobC = HashMap<Long, IobTotal>(128)
        val preIsfC = HashMap<Long, Double>(128)
        val preProfC = HashMap<Long, EffectiveProfileAtTime>(128)
        Oref1CobReconstructor.computeMealData(
            nowMs = startMs,
            sgvsNewestFirst = frozenSgvs.asReversed(),
            boluses = frozenBoluses,
            tempBasals = frozenTbs,
            carbs = emptyList(),
            profileTimeline = pt,
            isfForCarbs = IsfForCarbsLookup(frozenSens, liveSortedList = true),
            pastIobCache = preIobC,
            autosensCalcTimeMs = startMs + 1L,
            pastIsfCache = preIsfC,
            pastProfileCache = preProfC
        )
        preIobC.remove(IobHistoryMath.roundUpToMinute(startMs))
        preIsfC.remove(startMs)
        preProfC.remove(IobHistoryMath.roundUpToMinute(startMs))

        val ctx = PreparedNightContext(
            night = night,
            settings = ControllerSettings(
                useDynamicSensitivity = true,
                dynIsfAdjustSensitivity = true,
                dynIsfAdjustPercent = 75.0,
                useSmb = true,
                enableSmbAlways = false,
                enableSmbWithCob = true,
                enableSmbAfterCarbs = true,
                useUam = true,
                maxIobSmb = 12.0,
                maxBasal = 4.0,
                insulinPeakMinutes = 75,
                insulinDiaHours = 9.0
            ),
            timezoneId = "Europe/London",
            frozenSgvs = frozenSgvs,
            frozenBoluses = frozenBoluses,
            frozenTempBasals = frozenTbs,
            frozenCarbs = emptyList(),
            frozenProfileSwitches = frozenPs,
            frozenTempTargets = emptyList(),
            frozenTwinSensHistory = frozenSens,
            pre18PlantNorm5m = DoubleArray(108) { 0.08 },
            pre18PlantPod5m = DoubleArray(108),
            pre18CarbTail5m = DoubleArray(162),
            pre18SlowCarbTail5m = DoubleArray(162),
            pre18TddInsulin5m = DoubleArray(288) { 0.2 },
            pre18TddCarbs5m = DoubleArray(288) { 0.6 },
            tddEveningBaseline = FivePartTdd(58.0, 58.0, 58.0, 9.6, 9.6, 175.0, 175.0, true),
            todayMidnightTo18Insulin = 42.0,
            todayMidnightTo18Carbs = 125.0,
            prior6DayInsulinSum = 348.0,
            prior6DayCarbsSum = 1050.0,
            prior6DaysAllHaveCarbs = true,
            todHours = DoubleArray(162) { s -> (18.0 + s * 5.0 / 60.0) % 24.0 },
            pre18PastIobCache = preIobC,
            pre18PastIsfCache = preIsfC,
            pre18PastProfileCache = preProfC
        )
        val body = BodyModelParams(
            isfTrueMgdlPerU = 17.5,
            csfTrueMgdlPerG = 1.2,
            csfSlowMgdlPerG = 1.5,
            sgPerMin = 0.0036,
            isfPodMgdlPerU = 10.0,
            alphaSite = 0.57,
            driftFourierCoeffs = listOf(4.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
            useNonlinearDynIsf = true
        )
        val zeroRes = DoubleArray(162)
        val mc = ManualCorrectionModel(
            logitIntercept = -6.5,
            logitSlopeExcessBgMmol = 0.08,
            logitSlopeIob = -0.05,
            logitSlopeAwake = 1.0,
            doseIntercept = 1.5,
            doseSlopeExcessBgMmol = 0.4,
            doseSlopeIob = -0.1,
            nPositiveEvents = 10
        )
        val rescue = SyntheticRescuePolicy()
        val policy = PolicyConfig("P0")

        // Warmup JVM JIT (3 rollouts)
        repeat(3) { w ->
            ClosedLoopSimulator.simulateEvening(ctx, body, zeroRes, mc, rescue, policy, 42L, w, 0, 0)
        }
        // Quick micro-profile of key sub-operations (162 ticks)
        val profPt = ProfileTimeline(frozenPs)
        val profNow = startMs + 80 * 300_000L
        val tIob0 = System.nanoTime()
        repeat(162) {
            IobHistoryMath.calculateSmbIobArray(profNow, frozenBoluses, frozenTbs, profPt, 1.0, false, 160, false, 99.0, 2.0)
        }
        val msIob = (System.nanoTime() - tIob0) / 1e6
        val tMeal0 = System.nanoTime()
        val pIobC = HashMap<Long, IobTotal>()
        val pIsfC = HashMap<Long, Double>()
        val revSgv = frozenSgvs.reversed()
        val bkts = Oref1CobReconstructor.buildBucketsNewestFirst(revSgv, 10.0)
        val gsProf = Oref1CobReconstructor.computeGlucoseStatus(bkts)!!
        repeat(162) {
            Oref1CobReconstructor.computeMealData(
                nowMs = profNow,
                sgvsNewestFirst = revSgv,
                boluses = frozenBoluses,
                tempBasals = frozenTbs,
                carbs = emptyList(),
                profileTimeline = profPt,
                isfForCarbs = IsfForCarbsLookup(frozenSens),
                pastIobCache = pIobC,
                pastIsfCache = pIsfC,
                precomputedBucketsNewestFirst = bkts
            )
        }
        val msMeal = (System.nanoTime() - tMeal0) / 1e6
        val db = app.aaps.plugins.aps.openAPSSMB.DetermineBasalSMB(
            app.aaps.core.interfaces.profile.SimProfileUtil(true),
            app.aaps.core.interfaces.utils.fabric.NoopFabricPrivacy
        )
        val iobSample = IobHistoryMath.calculateSmbIobArray(profNow, frozenBoluses, frozenTbs, profPt, 1.0, false, 160, false, 99.0, 2.0)
        val mealSample = Oref1CobReconstructor.computeMealData(profNow, revSgv, frozenBoluses, frozenTbs, emptyList(), profPt, IsfForCarbsLookup(frozenSens), pastIobCache = pIobC, pastIsfCache = pIsfC, precomputedBucketsNewestFirst = bkts)
        val oapsProf = app.aaps.core.interfaces.aps.OapsProfile(
            max_iob = 12.0, max_daily_basal = 1.15, max_basal = 4.0, min_bg = 99.0, max_bg = 99.0, target_bg = 99.0,
            carb_ratio = 8.0, sens = 36.0, current_basal = 0.95, variable_sens = 28.0, insulinDivisor = 55, TDD = 58.0,
            enableUAM = true, enableSMB_with_COB = true, enableSMB_after_carbs = true, out_units = "mmol/L"
        )
        val tDb0 = System.nanoTime()
        repeat(162) {
            db.determine_basal(gsProf, app.aaps.core.interfaces.aps.CurrentTemp(15, 0.95), iobSample, oapsProf, app.aaps.core.interfaces.aps.AutosensResult(1.0), mealSample, true, profNow, false, true)
        }
        val msDb = (System.nanoTime() - tDb0) / 1e6
        println("PROFILE 162 ticks: calculateSmbIobArray=${"%.1f".format(msIob)}ms, computeMealData=${"%.1f".format(msMeal)}ms, determine_basal=${"%.1f".format(msDb)}ms")

        val nBench = 20
        val tStart = System.nanoTime()
        var lastResult: EveningRolloutResult? = null
        repeat(nBench) { k ->
            lastResult = ClosedLoopSimulator.simulateEvening(ctx, body, zeroRes, mc, rescue, policy, 100L, k, 0, 0)
        }
        val elapsedSec = (System.nanoTime() - tStart) / 1e9
        val rps = nBench / elapsedSec
        val tPar0 = System.nanoTime()
        val nPar = 36
        val pool3 = java.util.concurrent.ForkJoinPool(3)
        try {
            pool3.submit {
                java.util.stream.IntStream.range(0, nPar).parallel().mapToObj { k ->
                    ClosedLoopSimulator.simulateEvening(ctx, body, zeroRes, mc, rescue, policy, 200L, k, 0, 0)
                }.toList()
            }.get()
        } finally {
            pool3.shutdown()
        }
        val parSec = (System.nanoTime() - tPar0) / 1e9
        val parRps = nPar / parSec
        println("BENCH single-thread: $nBench rollouts in ${"%.3f".format(elapsedSec)}s = ${"%.1f".format(rps)} rollouts/sec (${"%.1f".format(elapsedSec * 1000.0 / nBench)} ms/rollout), finalBG=${"%.1f".format(lastResult!!.simCgmMgdl[162])}")
        println("BENCH 3-core capped parallel: $nPar rollouts in ${"%.3f".format(parSec)}s = ${"%.1f".format(parRps)} rollouts/sec (${"%.1f".format(parSec * 1000.0 / nPar)} ms/rollout wall)")
        // Matches SafetyPlugin.floorTo(rate, 0.05) temp-basal quantization (P0.2: 116.23 vs legacy roundTo 116.10)
        assertEquals(116.23, lastResult.simCgmMgdl[162], 0.05, "Optimized trajectory must match floorTo(0.05) baseline finalBG=116.23")
        assertTrue(rps >= 4.5, "Expected single-thread throughput >= 4.5 rollouts/sec on N100 (vs 2.22 baseline), got ${"%.2f".format(rps)}")
        assertTrue(parRps >= 10.0, "Expected 3-core parallel throughput >= 10.0 rollouts/sec on N100 (vs 6.42 baseline), got ${"%.2f".format(parRps)}")
    }
}
