package sim

import app.aaps.core.data.configuration.Constants
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BiometricsDataSourceRedGreenTest {

    private fun epochMs(date: String, hour: Int, minute: Int, tz: String = "Europe/London"): Long =
        LocalDate.parse(date).atTime(hour, minute).atZone(ZoneId.of(tz)).toInstant().toEpochMilli()

    @Test
    fun `BiometricsLoader parses sidecar JSON and maps wearable sleep, steps, and HR onto 5m night grid`() {
        val tmpDir = Files.createTempDirectory("sim-bio-test").toFile()
        try {
            val sStart = epochMs("2030-03-08", 2, 21)
            val sEnd = epochMs("2030-03-08", 8, 48)
            val bioFile = File(tmpDir, "biometrics_sim.json")
            bioFile.writeText(
                """
                {
                  "source": "health_connect_pebble",
                  "sleepSessions": [
                    {
                      "recordKey": "pebble-dec8",
                      "startMs": $sStart,
                      "endMs": $sEnd,
                      "durationSec": 23220,
                      "stages": [
                        {"stage": "light", "startMs": $sStart, "endMs": ${epochMs("2030-03-08", 5, 52)}, "durationSec": 12660},
                        {"stage": "deep", "startMs": ${epochMs("2030-03-08", 5, 52)}, "endMs": $sEnd, "durationSec": 10560}
                      ]
                    }
                  ],
                  "stepIntervals": [
                    {"startMs": ${epochMs("2030-03-07", 19, 0)}, "endMs": ${epochMs("2030-03-07", 19, 10)}, "count": 900.0}
                  ],
                  "heartRateSamples": [
                    {"timestampMs": ${epochMs("2030-03-08", 3, 0)}, "bpm": 48.0},
                    {"timestampMs": ${epochMs("2030-03-08", 3, 4)}, "bpm": 52.0}
                  ]
                }
                """.trimIndent()
            )

            val timeline = BiometricsLoader.loadFromJsonFile(bioFile.absolutePath)
            assertEquals(1, timeline.sleepSessions.size)
            assertEquals(1, timeline.stepIntervals.size)
            assertEquals(2, timeline.heartRateSamples.size)

            // 01:00 AM is covered by Mar 8's night sleep session (02:21-08:48), so wearable proves user is AWAKE!
            assertEquals(false, timeline.isSleepingAt(epochMs("2030-03-08", 1, 0)))
            // 04:00 AM is inside wearable sleep session -> ASLEEP!
            assertEquals(true, timeline.isSleepingAt(epochMs("2030-03-08", 4, 0)))
            // Unrelated historical night (Feb 10) has no wearable sleep coverage -> null (clock fallback)
            assertNull(timeline.isSleepingAt(epochMs("2030-02-10", 3, 0)))

            assertEquals(450.0, timeline.stepsInWindow(epochMs("2030-03-07", 19, 0), epochMs("2030-03-07", 19, 5)), 1e-6)
            assertEquals(50.0, timeline.meanHeartRateInWindow(epochMs("2030-03-08", 3, 0), epochMs("2030-03-08", 3, 5))!!, 1e-6)

            // Build a single night (18:00 Mar 7 -> 07:30 Mar 8) with high BG while awake (00:00-02:15) and spotless BG while asleep!
            val evStart = epochMs("2030-03-07", 18, 0)
            val sgvs = (0..162).map { step ->
                val ts = evStart + step * 300_000L
                val mmol = if (ts in epochMs("2030-03-08", 0, 0)..epochMs("2030-03-08", 2, 15)) 11.8 else 5.6
                SgvSample(ts, mmol * Constants.MMOLL_TO_MGDL)
            }
            val night = NightDatasetBuilder.buildSingleNight(
                nightIndex = 0,
                eveningStartMs = evStart,
                timezoneId = "Europe/London",
                allSgvs = sgvs,
                allBoluses = emptyList(),
                allCarbs = emptyList(),
                allTempBasals = emptyList(),
                allTempTargets = emptyList(),
                allProfileSwitches = emptyList(),
                allSiteChangesMs = emptyList(),
                allSettingsExportsMs = emptyList(),
                profileTimeline = null,
                biometrics = timeline
            )
            val sleepMask = night.sleepMask
            val stepsPer5m = night.stepsPer5m
            val hrPer5m = night.hrPer5m
            assertNotNull(sleepMask)
            assertNotNull(stepsPer5m)
            assertNotNull(hrPer5m)
            assertEquals("pebble-dec8", night.observedSleepSession?.recordKey)

            // Step 84 = 01:00 (awake), Step 108 = 03:00 (asleep), Step 12 = 19:00 (450 steps)
            assertFalse(sleepMask[84])
            assertTrue(sleepMask[108])
            assertEquals(450.0, stepsPer5m[12], 1e-6)
            assertEquals(50.0, hrPer5m[108], 1e-6)

            // Fixed 00:00-07:30 TITR is polluted by awake 00:00-02:15 high, while actual wearable sleep TITR is 100%!
            assertTrue(night.observedMetrics.titrPct < 75.0)
            assertEquals(100.0, night.observedMetrics.actualSleepTitrPct, 1e-6)
            assertFalse(night.observedMetrics.actualSleepHasL1Hypo)
            assertFalse(night.observedMetrics.actualSleepHasAlarm42)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun `AwakeTrendAwareRescuePolicy honors wearable isAwakeOverride over fixed clock hours`() {
        val policy = AwakeTrendAwareRescuePolicy(
            sleepPolicy = SyntheticRescuePolicy.xdripRealistic(fixedLatencyMin = 20)
        )
        val ts0100 = epochMs("2030-03-08", 1, 0) // Clock says asleep (01:00)
        val ts2230 = epochMs("2030-03-07", 22, 30) // Clock says awake (22:30)

        // 1. At 01:00 AM, clock alone treats user as asleep -> no preemptive rescue at 6.5 mmol/L plunging!
        val clockOnly = policy.maybeSchedule(
            simBgMgdl = 6.5 * Constants.MMOLL_TO_MGDL,
            stepIdx = 84,
            lastRescueScheduledStep = -99,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -1.1 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 5.5,
            nowMs = ts0100,
            timezoneId = "Europe/London",
            isAwakeOverride = null
        )
        assertNull(clockOnly, "Clock-only 01:00 should assume asleep and skip awake preemptive rescue")

        // 2. With wearable proving user is still AWAKE at 01:00 (isAwakeOverride=true) -> prompt awake rescue fires!
        val pebbleAwake = policy.maybeSchedule(
            simBgMgdl = 6.5 * Constants.MMOLL_TO_MGDL,
            stepIdx = 84,
            lastRescueScheduledStep = -99,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -1.1 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 5.5,
            nowMs = ts0100,
            timezoneId = "Europe/London",
            isAwakeOverride = true
        )
        assertNotNull(pebbleAwake, "wearable awake override at 01:00 must allow preemptive rescue")
        assertTrue(pebbleAwake.latencyMinutes in 2..5, "Awake rescue latency must be 2..5 min, got ${pebbleAwake.latencyMinutes}")
        assertEquals(85, pebbleAwake.deliveryStep)

        // 3. At 22:30, wearable proves user already went to bed (isAwakeOverride=false) -> switches to nocturnal latency!
        val pebbleAsleepEarly = policy.maybeSchedule(
            simBgMgdl = 3.8 * Constants.MMOLL_TO_MGDL,
            stepIdx = 54,
            lastRescueScheduledStep = -99,
            seed = 42L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            delta5mMgdl = -0.3 * Constants.MMOLL_TO_MGDL,
            netIobUnits = 1.0,
            nowMs = ts2230,
            timezoneId = "Europe/London",
            isAwakeOverride = false
        )
        assertNotNull(pebbleAsleepEarly)
        assertEquals(20, pebbleAsleepEarly.latencyMinutes, "Early wearable sleep must use nocturnal 20m wake latency")
    }
}
