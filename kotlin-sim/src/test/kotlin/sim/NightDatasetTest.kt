package sim

import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NightDatasetTest {

    @Test
    fun `hypoEpisodeCounter requires at least 15 consecutive minutes below threshold`() {
        // 3 consecutive 5-min points = 15 min -> counts as L1 (< 70.27 mg/dL)
        val briefDip = doubleArrayOf(90.0, 68.0, 69.0, 80.0) // only 2 points (10m) -> NOT L1
        assertFalse(NightMetricsCalculator.hasSustainedHypo(briefDip, thresholdMgdl = 70.27, minConsecutiveSteps = 3))

        val sustainedL1 = doubleArrayOf(90.0, 68.0, 66.0, 69.0, 80.0) // 3 points (15m) -> L1
        assertTrue(NightMetricsCalculator.hasSustainedHypo(sustainedL1, thresholdMgdl = 70.27, minConsecutiveSteps = 3))
        assertFalse(NightMetricsCalculator.hasSustainedHypo(sustainedL1, thresholdMgdl = 54.05, minConsecutiveSteps = 3))

        val sustainedL2 = doubleArrayOf(65.0, 52.0, 50.0, 53.0, 60.0) // 3 points < 54.05 -> L2
        assertTrue(NightMetricsCalculator.hasSustainedHypo(sustainedL2, thresholdMgdl = 54.05, minConsecutiveSteps = 3))
    }

    @Test
    fun `extracts 163-point 18_00 to 07_30 grid and classifies meals vs manual corrections`() {
        val startZdt = ZonedDateTime.parse("2026-01-15T18:00:00Z")
        val startMs = startZdt.toInstant().toEpochMilli()
        val sgvs = (0..162).map { step ->
            SgvSample(startMs + step * 300_000L, 108.0 + (step % 5))
        }
        val boluses = listOf(
            // Meal bolus at 19:00 paired with 50g carb at 19:02
            BolusSample(startMs + 60 * 60_000L, 6.0, isSmb = false),
            // SMB at 20:00
            BolusSample(startMs + 120 * 60_000L, 0.4, isSmb = true),
            // Non-meal manual bedtime correction at 22:30 (no carbs nearby)
            BolusSample(startMs + 270 * 60_000L, 2.5, isSmb = false)
        )
        val carbs = listOf(
            CarbSample(startMs + 62 * 60_000L, 50.0)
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
            allSiteChangesMs = listOf(startMs + 180 * 60_000L),
            allSettingsExportsMs = emptyList(),
            profileTimeline = null
        )
        assertEquals(163, night.cgmGridMgdl.size)
        assertEquals(1, night.mealEvents.size)
        assertEquals(50.0, night.mealEvents[0].carbsGrams, 1e-6)
        assertEquals(6.0, night.mealEvents[0].pairedBolusUnits, 1e-6)
        assertEquals(1, night.manualCorrectionBoluses.size)
        assertEquals(2.5, night.manualCorrectionBoluses[0].units, 1e-6)
        assertEquals(1, night.observedMetrics.smbCount)
        // Site change at 21:00 -> step 40 (21:20) is inside [0, 3h] pod window
        assertTrue(night.inPostPodWindow[40])
        assertFalse(night.inPostPodWindow[10])
    }

    @Test
    fun `fourFoldSplit partitions 28 nights into 4 chronological 7-night folds with zero overlap`() {
        val folds = NightDatasetBuilder.createFourWeeklyFolds(28)
        assertEquals(4, folds.size)
        for (f in 0 until 4) {
            assertEquals(7, folds[f].testIndices.size)
            assertEquals(21, folds[f].trainIndices.size)
            assertTrue(folds[f].testIndices.intersect(folds[f].trainIndices.toSet()).isEmpty())
        }
        assertEquals((0 until 28).toSet(), folds.flatMap { it.testIndices }.toSet())
    }

    @Test
    fun `pairs pre-boluses and split meal boluses within 45 min of carbs without polluting manual corrections`() {
        val startMs = ZonedDateTime.parse("2026-01-15T18:00:00Z").toInstant().toEpochMilli()
        val sgvs = (0..162).map { SgvSample(startMs + it * 300_000L, 120.0) }
        val carbs = listOf(CarbSample(startMs + 60 * 60_000L, 60.0)) // 19:00 dinner
        val boluses = listOf(
            BolusSample(startMs + 35 * 60_000L, 4.0, isSmb = false), // 25m pre-bolus
            BolusSample(startMs + 70 * 60_000L, 2.5, isSmb = false), // +10m split dessert bolus
            BolusSample(startMs + 270 * 60_000L, 1.5, isSmb = false) // 22:30 standalone correction (210m away)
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
            profileTimeline = null
        )
        // Both pre-bolus (4.0U) and split bolus (2.5U) belong to meal insulin; only 22:30 (1.5U) is manual correction!
        assertEquals(1, night.manualCorrectionBoluses.size)
        assertEquals(1.5, night.manualCorrectionBoluses[0].units, 1e-6)
        assertEquals(6.5, night.mealBoluses.sumOf { it.units }, 1e-6)
    }

    @Test
    fun `pureSleepMetrics isolate 00_00-05_30 from 06_00 wake-up dips and track 4_2 mmol xDrip alarms`() {
        val grid = DoubleArray(163) { 108.0 } // flat 6.0 mmol/L
        // Dip to 3.6 mmol/L (64.9 mg/dL) ONLY at 06:15-06:30 (steps 147..150, after 05:30 = step 138)
        for (s in 147..150) grid[s] = 64.9
        val m = NightMetricsCalculator.summarizeGrid(grid, totalInsulinUnits = 20.0, smbCount = 10, automationTriggerCount = 1)
        assertTrue(m.hasL1Hypo, "Full overnight 00:00-07:30 should detect 06:15 L1 hypo")
        assertTrue(m.hasXdripAlarm42, "Full overnight should flag <4.2 mmol/L xDrip alarm")
        assertTrue(!m.pureSleepHasL1Hypo, "Pure sleep 00:00-05:30 must NOT count 06:15 dip as L1 hypo")
        assertTrue(!m.pureSleepHasL2Hypo, "Pure sleep 00:00-05:30 must NOT have L2 hypo")
        assertEquals(100.0, m.pureSleepTitrPct, 1e-6)
        assertEquals(108.0, m.pureSleepMeanMgdl, 1e-6)
    }
}
