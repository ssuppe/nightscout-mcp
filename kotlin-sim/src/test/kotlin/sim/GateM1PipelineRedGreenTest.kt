package sim

import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GateM1PipelineRedGreenTest {

    private fun syntheticSchedule(): BaseProfileSchedule = BaseProfileSchedule(
        name = "Profile A",
        isMmol = true,
        timezoneId = "Europe/London",
        diaHours = 9.0,
        peakMinutes = 75,
        basalBlocks = listOf(
            TimedBlock(0, 0.95),
            TimedBlock(18 * 3600, 1.10)
        ),
        isfBlocks = listOf(TimedBlock(0, 4.5)),
        icBlocks = listOf(TimedBlock(0, 6.4)),
        targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
    )

    @Test
    fun `profileTimeline applies timed override and reverts to underlying permanent switch after expiry`() {
        val base = syntheticSchedule()
        val t0000 = ZonedDateTime.parse("2026-11-15T00:00:00Z").toInstant().toEpochMilli()
        val t1900 = ZonedDateTime.parse("2026-11-15T19:00:00Z").toInstant().toEpochMilli()

        val timeline = ProfileTimeline(
            listOf(
                ProfileSwitchEvent(timestampMs = t0000, baseSchedule = base, percentage = 100, causalDurationMs = 0L),
                ProfileSwitchEvent(timestampMs = t1900, baseSchedule = base, percentage = 50, causalDurationMs = 15 * 60_000L)
            )
        )

        // At 19:10 -> 50% timed override active (1.10 * 0.50 = 0.55 U/h)
        val duringOverride = timeline.resolveAt(t1900 + 10 * 60_000L)!!
        assertEquals(50, duringOverride.percentage)
        assertEquals(0.55, duringOverride.currentBasalUhr, 1e-6)
        assertEquals(0.55, duringOverride.maxDailyBasalUhr, 1e-6)

        // At 19:16 -> reverted to permanent 100% switch (1.10 U/h)
        val afterExpiry = timeline.resolveAt(t1900 + 16 * 60_000L)!!
        assertEquals(100, afterExpiry.percentage)
        assertEquals(1.10, afterExpiry.currentBasalUhr, 1e-6)
    }

    @Test
    fun `isfForCarbs averages only the latest sample per 5 minute slot over 24 hours`() {
        val t0 = 1_700_100_000_000L // exact multiple of 300_000
        val lookup = IsfForCarbsLookup(
            listOf(
                // Older than 24h -> excluded
                LoopSensSample(t0 - 24 * 3600_000L, 90.0),
                // Two runs in same 5m slot [slot A] -> only the later one (40.0) counts!
                LoopSensSample(t0 - 600_000L + 10_000L, 20.0),
                LoopSensSample(t0 - 600_000L + 25_000L, 40.0),
                // One run in next 5m slot [slot B] -> 30.0
                LoopSensSample(t0 - 300_000L + 10_000L, 30.0)
            )
        )
        assertEquals(35.0, lookup.averageMgdl(t0)!!, 1e-6)
    }

    @Test
    fun `dynIsfSensitivityRatio matches OpenAPSSMBPlugin tddRatio divided by 60 percent carb damped carbsRatio`() {
        val res = DynIsfSensitivityRatio.computeRatio(
            adjustSensitivity = true,
            tddLast24h = 60.0,
            tdd7d = 40.0,
            tddLast24hCarbs = 225.0,
            tdd7dCarbs = 150.0,
            all7DaysHaveCarbs = true
        )
        // tddRatio = 60/40 = 1.5; carbsRatio = ((225/150 - 1) * 0.6) + 1 = 1.3; ratio = 1.5 / 1.3
        assertEquals(1.5, res.ratioFromTdd, 1e-6)
        assertEquals(1.3, res.ratioFromCarbs, 1e-6)
        assertEquals(1.5 / 1.3, res.ratio, 1e-6)
    }

    @Test
    fun `oref1CobReconstructor decays meal COB faster under tighter dynamic ISF for carbs`() {
        val base = syntheticSchedule()
        val t0 = 1_700_100_000_000L
        val timeline = ProfileTimeline(
            listOf(ProfileSwitchEvent(timestampMs = t0 - 12 * 3600_000L, baseSchedule = base, percentage = 100, causalDurationMs = 0L))
        )
        // Flat BG at 140 mg/dL every 5m for 3 hours; 30g carbs entered 60m ago; zero insulin -> ci = min_5m_carbimpact = 8.0
        val sgvsNewestFirst = (0..36).map { k -> SgvSample(timestampMs = t0 - k * 300_000L, mgdl = 140.0) }
        val carbs = listOf(CarbSample(timestampMs = t0 - 60 * 60_000L, grams = 30.0))

        // Static profile ISF = 4.5 * 18.01559 = 81.07 mg/dL
        val staticMeal = Oref1CobReconstructor.computeMealData(
            nowMs = t0,
            sgvsNewestFirst = sgvsNewestFirst,
            boluses = emptyList(),
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = timeline,
            isfForCarbs = IsfForCarbsLookup(emptyList()),
            min5mCarbImpact = 8.0
        )
        // Tight dynamic ISF = 32.0 mg/dL -> absorbs ~2.53x faster per 5m!
        val dynMeal = Oref1CobReconstructor.computeMealData(
            nowMs = t0,
            sgvsNewestFirst = sgvsNewestFirst,
            boluses = emptyList(),
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = timeline,
            isfForCarbs = IsfForCarbsLookup(listOf(LoopSensSample(t0 - 90 * 60_000L, 32.0))),
            min5mCarbImpact = 8.0
        )

        assertTrue(staticMeal.mealCOB > 18.0 && staticMeal.mealCOB < 26.0, "Unexpected static COB: ${staticMeal.mealCOB}")
        assertTrue(dynMeal.mealCOB < staticMeal.mealCOB - 8.0, "Expected dyn COB (${dynMeal.mealCOB}) << static COB (${staticMeal.mealCOB})")
    }

    @Test
    fun `gateM1Scorer compares against suggested decision within 0_05 tolerances`() {
        val exactMatch = GateM1Scorer.scoreDecision(
            suggestedRate = 1.512,
            suggestedDuration = 30,
            suggestedUnits = 0.05,
            currentTempRate = 1.0,
            currentTempDuration = 20,
            twinRate = 1.50,
            twinDuration = 30,
            twinUnits = 0.05
        )
        assertTrue(exactMatch.fullMatched)
        assertNull(exactMatch.mismatchCategory)

        val smbMismatch = GateM1Scorer.scoreDecision(
            suggestedRate = 0.0,
            suggestedDuration = 30,
            suggestedUnits = 0.15,
            currentTempRate = 1.0,
            currentTempDuration = 20,
            twinRate = 0.0,
            twinDuration = 30,
            twinUnits = 0.05
        )
        assertTrue(smbMismatch.rateMatched)
        assertFalse(smbMismatch.smbMatched)
        assertFalse(smbMismatch.fullMatched)
        assertEquals("SMB_DIFF", smbMismatch.mismatchCategory)
    }

    @Test
    fun `oref1CobReconstructor excludes bucket whose rounded minute is not strictly before nowMs`() {
        val base = syntheticSchedule()
        // Newest SGV at 01:09:22Z -> roundUpToMinute = 01:10:00Z; evaluated at nowMs = 01:09:33Z
        val tNewestSgv = ZonedDateTime.parse("2026-11-30T01:09:22Z").toInstant().toEpochMilli()
        val nowMs = tNewestSgv + 11_000L // 01:09:33Z < 01:10:00Z
        val afterMinuteMs = tNewestSgv + 40_000L // 01:10:02Z > 01:10:00Z

        val timeline = ProfileTimeline(
            listOf(ProfileSwitchEvent(tNewestSgv - 12 * 3600_000L, base, 100, 0L))
        )
        val sgvs = (0..20).map { k -> SgvSample(tNewestSgv - k * 300_000L, 140.0) }
        val carbs = listOf(CarbSample(tNewestSgv - 30 * 60_000L, 30.0))
        val isf = IsfForCarbsLookup(listOf(LoopSensSample(tNewestSgv - 60 * 60_000L, 32.0)))

        val mealBeforeMinute = Oref1CobReconstructor.computeMealData(
            nowMs = nowMs,
            sgvsNewestFirst = sgvs,
            boluses = emptyList(),
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = timeline,
            isfForCarbs = isf
        )
        val mealAfterMinute = Oref1CobReconstructor.computeMealData(
            nowMs = afterMinuteMs,
            sgvsNewestFirst = sgvs,
            boluses = emptyList(),
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = timeline,
            isfForCarbs = isf
        )
        // Before 01:10:00Z, bucket 01:10:00Z is NOT in autosensDataTable yet -> exactly 1 fewer 5m absorption step (~1.6g higher COB)!
        val oneStepGrams = 8.0 * 6.4 / 32.0 // 1.6g
        assertEquals(oneStepGrams, mealBeforeMinute.mealCOB - mealAfterMinute.mealCOB, 0.05)
    }

    @Test
    fun `iobHistoryMath uses profile at Temp Basal start timestamp per IobCobCalculatorPlugin L697`() {
        val base = syntheticSchedule() // basal = 1.10 at 19:00
        val t1850 = ZonedDateTime.parse("2026-11-29T18:50:00Z").toInstant().toEpochMilli()
        val t1900 = t1850 + 10 * 60_000L
        val t1910 = t1900 + 10 * 60_000L

        // 50% profile switch active from 18:50 to 19:05 (15m); Temp Basal starts at 19:00 (inside 50%) and runs 10m until 19:10
        val timeline = ProfileTimeline(
            listOf(
                ProfileSwitchEvent(t1850 - 3600_000L, base, 100, 0L),
                ProfileSwitchEvent(t1850, base, 50, 15 * 60_000L)
            )
        )
        val tb = RawTempBasalRecord(startMs = t1900, rateUhr = 0.55, storedDurationMs = 10 * 60_000L, enactedDurationMinAtStart = 30)
        // Because profile at t.startMs (19:00) is 50% (basal = 0.55 U/h), a 0.55 U/h temp basal has 0.0 net basal insulin!
        val iob = IobHistoryMath.calculateIobAt(
            evalTimeMs = t1910,
            nowMs = t1910,
            boluses = emptyList(),
            tempBasals = listOf(tb),
            profileTimeline = timeline,
            sensitivityRatioForBasal = 1.0
        )
        assertEquals(0.0, iob.netbasalinsulin, 1e-4)
    }

    @Test
    fun `iobHistoryMath rounds Temp Basal passed duration to integer minutes per DurationExtensions L18`() {
        val base = syntheticSchedule() // 0.95 at 00:00
        val t0 = ZonedDateTime.parse("2026-11-30T01:00:00Z").toInstant().toEpochMilli()
        val timeline = ProfileTimeline(
            listOf(ProfileSwitchEvent(t0 - 3600_000L, base, 100, 0L))
        )
        // 320,000 ms = 5.333 min -> DurationExtensions.getPassedDurationToTimeInMinutes rounds to 5 int minutes!
        // Net basal rate = 3.95 - 0.95 = 3.0 U/h -> 5.0m = 0.250 U (whereas unrounded 5.333m = 0.267 U)
        val tb = RawTempBasalRecord(startMs = t0, rateUhr = 3.95, storedDurationMs = 320_000L, enactedDurationMinAtStart = 30)
        val iob = IobHistoryMath.calculateIobAt(
            evalTimeMs = t0 + 320_000L,
            nowMs = t0 + 320_000L,
            boluses = emptyList(),
            tempBasals = listOf(tb),
            profileTimeline = timeline,
            sensitivityRatioForBasal = 1.0
        )
        assertEquals(0.250, iob.netbasalinsulin, 1e-3)
    }

    @Test
    fun `safetyBasalConstraint matches OpenAPSSMBPlugin plus SafetyPlugin floorTo 0_05 exactly`() {
        // 1.45 * 3.0 * 100 = 434.99999999999994 -> floor/100 = 4.34 -> floorTo(0.05) = 4.30
        assertEquals(4.30, SafetyBasalConstraint.maxBasalAllowed(6.0, 1.40, 1.45), 1e-6)
        // 0.70 * 3.0 * 100 = 209.99999999999997 -> floor/100 = 2.09 -> floorTo(0.05) = 2.05
        assertEquals(2.05, SafetyBasalConstraint.maxBasalAllowed(6.0, 0.60, 0.70), 1e-6)
        // 0.75 * 3.0 = 2.25 exact -> 2.25; 1.05 * 4.0 = 4.20 exact -> 4.20
        assertEquals(2.25, SafetyBasalConstraint.maxBasalAllowed(6.0, 0.60, 0.75), 1e-6)
        assertEquals(4.20, SafetyBasalConstraint.maxBasalAllowed(6.0, 1.05, 1.45), 1e-6)
    }

    @Test
    fun `causalTempBasal ignores sub-5-second Omnipod Dash cancel markers`() {
        val t0 = 1_700_000_000_000L
        val records = listOf(
            // 563 ms zero-temp cancel marker followed 5s later by a real temp basal
            RawTempBasalRecord(startMs = t0, rateUhr = 0.0, storedDurationMs = 563L, enactedDurationMinAtStart = null),
            RawTempBasalRecord(startMs = t0 + 5_000L, rateUhr = 0.35, storedDurationMs = 300_000L, enactedDurationMinAtStart = 30)
        )
        // Evaluated 3s after the 563ms marker (at t0 + 3000ms): no active temp basal!
        val snap = CausalTempBasalResolver.resolveAt(records, scheduledBasalUhr = 0.70, nowMs = t0 + 3_000L)
        assertFalse(snap.isActive)
        assertEquals(0.0, snap.remainingMinutes, 1e-6)
    }

    @Test
    fun `expandCarbs splits extended carbs into 15 minute integer chunks per AppRepository L731`() {
        val t0 = 1_700_000_000_000L
        val chunks = CarbExpander.expand(timestampMs = t0, grams = 5.0, durationMs = 120 * 60_000L)
        assertEquals(5.0, chunks.sumOf { it.grams }, 1e-6)
        assertEquals(5, chunks.size) // 5 non-zero 1g ticks across 8 x 15-min slots
        assertEquals(t0, chunks.first().timestampMs)
        assertEquals(1.0, chunks.first().grams, 1e-6)
        assertEquals(t0 + 6 * 15 * 60_000L, chunks.last().timestampMs)
    }

    @Test
    fun `profileTimeline basalForSwitchAt rounds to Omnipod Dash 0_05 step per EPS`() {
        val sched = BaseProfileSchedule(
            name = "Profile B",
            isMmol = true,
            timezoneId = "Europe/London",
            diaHours = 9.0,
            peakMinutes = 75,
            basalBlocks = listOf(TimedBlock(0, 1.3875)),
            isfBlocks = listOf(TimedBlock(0, 4.5)),
            icBlocks = listOf(TimedBlock(0, 6.4)),
            targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
        )
        val t0 = ZonedDateTime.parse("2026-01-15T05:00:00Z").toInstant().toEpochMilli()
        val timeline = ProfileTimeline(listOf(ProfileSwitchEvent(t0 - 3600_000L, sched, 100, 0L)))
        val sw = timeline.resolveSwitchAt(t0)!!
        assertEquals(1.40, timeline.basalForSwitchAt(sw, t0), 1e-6)
    }

    @Test
    fun `causalTempBasal uses causal prior planned duration when enacted is missing`() {
        val t0 = 1_700_000_000_000L
        val records = listOf(
            // Zero-temp started at t0 (twin commanded 120m), replaced 5m later at t0 + 300s, enacted omitted
            RawTempBasalRecord(startMs = t0, rateUhr = 0.0, storedDurationMs = 300_000L, enactedDurationMinAtStart = null),
            RawTempBasalRecord(startMs = t0 + 300_000L, rateUhr = 0.25, storedDurationMs = 300_000L, enactedDurationMinAtStart = 30)
        )
        // Evaluated at t0 + 295s (5 min later, just before replacement), with causal twin prior duration = 120m
        val snap = CausalTempBasalResolver.resolveAt(
            records = records,
            scheduledBasalUhr = 0.70,
            nowMs = t0 + 295_000L,
            fallbackPlannedDurationMin = 120
        )
        assertTrue(snap.isActive)
        assertEquals(115.0, snap.remainingMinutes, 0.2)
    }

    @Test
    fun `profileTimeline respects BLE revert commit latency after timed switch expiry`() {
        val t0 = ZonedDateTime.parse("2026-01-15T16:09:30Z").toInstant().toEpochMilli()
        val base = BaseProfileSchedule(
            name = "Profile A",
            isMmol = true,
            timezoneId = "Europe/London",
            diaHours = 9.0,
            peakMinutes = 75,
            basalBlocks = listOf(TimedBlock(0, 1.2)),
            isfBlocks = listOf(TimedBlock(0, 4.5)),
            icBlocks = listOf(TimedBlock(0, 6.0)),
            targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
        )
        val timeline = ProfileTimeline(
            switches = listOf(
                ProfileSwitchEvent(t0 - 3_600_000L, base, 100, 0L),
                ProfileSwitchEvent(t0, base, 50, 15 * 60_000L)
            ),
            profileRevertCommitLatencyMs = 5_000L
        )
        // 1 second after scheduled expiry: Omnipod BLE CommandLoadProfile has not committed yet -> still 50%
        assertEquals(50, timeline.resolveAt(t0 + 15 * 60_000L + 1_000L)!!.percentage)
        // 6 seconds after scheduled expiry: reverted to 100%
        assertEquals(100, timeline.resolveAt(t0 + 15 * 60_000L + 6_000L)!!.percentage)
    }

    @Test
    fun `oref1CobReconstructor excludes newest bucket when autosensCalcTime precedes rounded bgTime`() {
        // SGV arrives at 05:39:29 -> roundUpToMinute = 05:40:00.
        // PrepareGraphDataRunner runs at 05:39:31 (autosensCalcTimeMs), even if deliverAt slips to 05:40:10!
        val baseMin = ZonedDateTime.parse("2026-01-15T05:00:00Z").toInstant().toEpochMilli()
        val sgvsAsc = (0..8).map { i ->
            SgvSample(baseMin + (i * 5L) * 60_000L - 31_000L, 100.0) // :59:29, :04:29, ..., :39:29
        }
        val newestSgvMs = sgvsAsc.last().timestampMs // 05:39:29
        val deliverAtMs = baseMin + 40 * 60_000L + 10_000L // 05:40:10
        val carbAt0538 = CarbSample(baseMin + 38 * 60_000L, 30.0)
        val sched = BaseProfileSchedule(
            name = "Profile A",
            isMmol = true,
            timezoneId = "Europe/London",
            diaHours = 9.0,
            peakMinutes = 75,
            basalBlocks = listOf(TimedBlock(0, 1.0)),
            isfBlocks = listOf(TimedBlock(0, 2.5)),
            icBlocks = listOf(TimedBlock(0, 6.0)),
            targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
        )
        val timeline = ProfileTimeline(listOf(ProfileSwitchEvent(baseMin - 3_600_000L, sched, 100, 0L)))
        val md = Oref1CobReconstructor.computeMealData(
            nowMs = deliverAtMs,
            sgvsNewestFirst = sgvsAsc.reversed(),
            boluses = emptyList(),
            tempBasals = emptyList(),
            carbs = listOf(carbAt0538),
            profileTimeline = timeline,
            isfForCarbs = IsfForCarbsLookup(emptyList()),
            min5mCarbImpact = 8.0,
            absorptionCutoffHours = 6.0,
            autosensCalcTimeMs = newestSgvMs + 2_000L // 05:39:31 < 05:40:00
        )
        // Carbs entered at 05:38 are counted in mealData.carbs (30g), NOT yet in autosensData.cob (0g)
        assertEquals(30.0, md.carbs, 1e-6)
        assertEquals(0.0, md.mealCOB, 1e-6)
    }
}
