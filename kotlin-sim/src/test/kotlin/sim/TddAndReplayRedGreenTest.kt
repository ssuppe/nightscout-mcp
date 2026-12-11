package sim

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TddAndReplayRedGreenTest {

    private fun flatSchedule(basalUhr: Double = 1.0): BaseProfileSchedule = BaseProfileSchedule(
        name = "Profile A",
        isMmol = true,
        timezoneId = "Europe/London",
        diaHours = 9.0,
        peakMinutes = 75,
        basalBlocks = listOf(TimedBlock(0, basalUhr)),
        isfBlocks = listOf(TimedBlock(0, 4.5)),
        icBlocks = listOf(TimedBlock(0, 6.5)),
        targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
    )

    @Test
    fun `tddCalculatorEngine computes exact 5-part TDD and 7-day carb presence across local midnights`() {
        val zone = ZoneId.of("Europe/London")
        val day0 = ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        val evalNow = ZonedDateTime.of(2026, 11, 9, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

        val timeline = ProfileTimeline(
            listOf(ProfileSwitchEvent(day0 - 86_400_000L, flatSchedule(basalUhr = 1.0), 100, 0L))
        )
        // 8 complete days (day 1..day 8): each day has 24U basal + 10U bolus = 34U total and 100g carbs
        // On day 9 morning (00:00..12:00): add 4U bolus at 09:00 (inside -4h..0) and 2U bolus at 06:00 (inside -8h..-4h)
        val boluses = mutableListOf<BolusSample>()
        val carbs = mutableListOf<CarbSample>()
        for (d in 0 until 8) {
            val noon = day0 + d * 86_400_000L + 12 * 3_600_000L
            boluses.add(BolusSample(noon, 10.0, isSmb = false))
            carbs.add(CarbSample(noon, 100.0))
        }
        boluses.add(BolusSample(evalNow - 6 * 3_600_000L, 2.0, isSmb = false)) // inside -8..-4h
        boluses.add(BolusSample(evalNow - 2 * 3_600_000L, 4.0, isSmb = false)) // inside -4..0h
        carbs.add(CarbSample(evalNow - 2 * 3_600_000L, 50.0))

        val engine = TddCalculatorEngine(
            startMs = day0,
            endMs = evalNow + 3_600_000L,
            boluses = boluses,
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = timeline,
            zoneId = zone
        )

        val tdd = engine.computeFivePartAt(evalNow)
        assertNotNull(tdd)
        assertEquals(34.0, tdd.tdd1d, 0.1)
        assertEquals(34.0, tdd.tdd7d, 0.1)
        assertEquals(100.0, tdd.tdd7dAvgCarbs, 0.1)
        assertTrue(tdd.tdd7dAllDaysHaveCarbs)
        // -4h..0h: 4h * 1.0 basal + 4U bolus = 8.0 U
        assertEquals(8.0, tdd.tddLast4h, 0.1)
        // -8h..-4h: 4h * 1.0 basal + 2U bolus = 6.0 U
        assertEquals(6.0, tdd.tddLast8to4h, 0.1)
        // -24h..0h (day 8 12:00..day 9 12:00): 24U basal + (10U at day 8 12:00 + 2U + 4U) = 40U
        assertEquals(40.0, tdd.tddLast24h, 0.2)
    }

    @Test
    fun `tempTargetTimeline handles active window, expiry, and zero-duration cancel`() {
        val t0 = 1_700_000_000_000L
        val tl = TempTargetTimeline(
            listOf(
                TempTargetEvent(t0, 35 * 60_000L, 108.0, 108.0),
                TempTargetEvent(t0 + 10 * 60_000L, 0L, 0.0, 0.0), // explicit cancel at +10m
                TempTargetEvent(t0 + 20 * 60_000L, 15 * 60_000L, 126.0, 126.0)
            )
        )
        assertNull(tl.resolveAt(t0 - 1_000L))
        assertEquals(108.0, tl.resolveAt(t0 + 5 * 60_000L)?.midMgdl)
        assertNull(tl.resolveAt(t0 + 11 * 60_000L)) // canceled
        assertEquals(126.0, tl.resolveAt(t0 + 25 * 60_000L)?.midMgdl)
        assertNull(tl.resolveAt(t0 + 36 * 60_000L)) // expired
    }

    @Test
    fun `suggestedReasonParser extracts COB, ISF, and dosing sensitivity from AAPS reason string`() {
        val reason = "Dosing sensitivity: 40.0 using current BG;COB: 12.5, Dev: 1.1, BGI: -0.1, ISF: 2.2, CR: 6.43, Target: 5.5"
        val parsed = SuggestedReasonParser.parse(reason)
        assertEquals(12.5, parsed.cobGrams!!, 1e-6)
        assertEquals(2.2, parsed.isfMmolOrMgdl!!, 1e-6)
        assertEquals(40.0, parsed.dosingSensitivityMgdl!!, 1e-6)
        assertFalse(parsed.cobGrams == 0.0)
    }
}
