package sim

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TournamentRunnerTest {

    private fun sampleBaseSchedule(): BaseProfileSchedule = BaseProfileSchedule(
        name = "Synthetic",
        isMmol = true,
        timezoneId = "Europe/London",
        diaHours = 9.0,
        peakMinutes = 75,
        basalBlocks = listOf(
            TimedBlock(0, 0.95),
            TimedBlock(4 * 3600, 1.15),
            TimedBlock(9 * 3600, 0.85),
            TimedBlock(21 * 3600, 0.95)
        ),
        isfBlocks = listOf(TimedBlock(0, 2.0)),
        icBlocks = listOf(TimedBlock(0, 8.0)),
        targetBlocks = listOf(TimedTargetBlock(0, 5.5, 5.5))
    )

    private fun sampleAutomationJson(): String = """
        [
          {
            "title": "Pod Change Boost",
            "enabled": true,
            "userAction": false,
            "trigger": {
              "type": "TriggerConnector",
              "data": {
                "connectorType": "AND",
                "triggerList": [
                  "{\"type\":\"TriggerPodChange\",\"data\":{}}"
                ]
              }
            },
            "actions": [
              "{\"type\":\"ActionSettingsExport\",\"data\":{\"text\":\"export\"}}",
              "{\"type\":\"ActionProfileSwitchPercent\",\"data\":{\"percentage\":200.0,\"durationInMinutes\":120}}"
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun `policyCatalog builds P0 through P5b with safe P4b hysteresis re-enable and daytime-only P1`() {
        val baseSched = sampleBaseSchedule()
        val settings = ControllerSettings(
            useDynamicSensitivity = true,
            dynIsfAdjustSensitivity = true,
            automationEventsJson = sampleAutomationJson()
        )
        val policies = TournamentPolicyCatalog.buildStageA(settings, baseSched)
        val byName = policies.associateBy { it.name }

        assertEquals(12, policies.size, "Expected 12 Stage A policies (P0..P5b)")
        assertTrue("P0" in byName && "P1a" in byName && "P1b" in byName && "P4a" in byName && "P4b" in byName && "P5a" in byName && "P5b" in byName)

        // P5a cleanly isolates dynIsfAdjustSensitivity=false at 1.0x basal
        val p5a = byName["P5a"]!!
        assertEquals(false, p5a.overrideDynIsfAdjustSensitivity)
        assertEquals(1.0, p5a.baseBasalMultiplier, 1e-9)
        assertTrue(p5a.eveningBasalOverrides.isEmpty())

        // P3a raises 21:00-03:59 by +15% rounded to 0.05 U/h (0.95 * 1.15 = 1.0925 -> 1.10) without touching 09:00
        val p3a = byName["P3a"]!!
        assertEquals(1.10, p3a.eveningBasalOverrides[22]!!, 1e-6)
        assertEquals(1.10, p3a.eveningBasalOverrides[1]!!, 1e-6)
        assertFalse(9 in p3a.eveningBasalOverrides)

        // P1a blocks 200% profile boost at 01:00 UTC while STILL running SettingsExport, and allows boost at 14:00 UTC
        val p1aSim = AutomationSimulator.fromAapsJson(byName["P1a"]!!.overrideAutomationEventsJson!!)
        val nightPodMs = Instant.parse("2026-12-01T01:00:00Z").toEpochMilli()
        val nightFx = p1aSim.evaluateTick(
            AutomationEvalState(
                nowMs = nightPodMs,
                timezoneId = "Europe/London",
                bgMgdl = 110.0,
                lastPodChangeMs = nightPodMs - 60_000L,
                lastSettingsExportMs = nightPodMs - 3_600_000L
            )
        )
        assertTrue(nightFx.any { it is AutomationEffect.SettingsExport }, "P1a must still export settings at night")
        assertTrue(nightFx.none { it is AutomationEffect.ProfileSwitchPercent }, "P1a must NOT fire 200% pod boost at 01:00")

        val dayPodMs = Instant.parse("2026-12-01T14:00:00Z").toEpochMilli()
        val p1bSim = AutomationSimulator.fromAapsJson(byName["P1b"]!!.overrideAutomationEventsJson!!)
        val dayFx = p1bSim.evaluateTick(
            AutomationEvalState(
                nowMs = dayPodMs,
                timezoneId = "Europe/London",
                bgMgdl = 110.0,
                lastPodChangeMs = dayPodMs - 60_000L,
                lastSettingsExportMs = dayPodMs - 3_600_000L
            )
        )
        val dayBoost = dayFx.filterIsInstance<AutomationEffect.ProfileSwitchPercent>().single()
        assertEquals(140, dayBoost.percentage)
        assertEquals(90, dayBoost.durationMin)

        // P4b disables SMBs at 01:00 when IOB >= 2.5 & COB <= 20, and RE-ENABLES at 06:05 (no stuck-off morning bug!)
        val p4bSim = AutomationSimulator.fromAapsJson(byName["P4b"]!!.overrideAutomationEventsJson!!)
        val fxOff = p4bSim.evaluateTick(
            AutomationEvalState(
                nowMs = Instant.parse("2026-12-01T01:00:00Z").toEpochMilli(),
                timezoneId = "Europe/London",
                bgMgdl = 140.0,
                iobUnits = 2.8,
                cobGrams = 5.0
            )
        )
        assertTrue(fxOff.any { it is AutomationEffect.SetSmbEnabled && !it.enabled }, "P4b must disable SMB at 01:00 with IOB=2.8")

        val fxOnLowIob = p4bSim.evaluateTick(
            AutomationEvalState(
                nowMs = Instant.parse("2026-12-01T02:00:00Z").toEpochMilli(),
                timezoneId = "Europe/London",
                bgMgdl = 130.0,
                iobUnits = 1.4,
                cobGrams = 0.0
            )
        )
        assertTrue(fxOnLowIob.any { it is AutomationEffect.SetSmbEnabled && it.enabled }, "P4b must re-enable SMB when IOB <= 1.5 (hysteresis)")

        val fxOnMorning = p4bSim.evaluateTick(
            AutomationEvalState(
                nowMs = Instant.parse("2026-12-01T06:05:00Z").toEpochMilli(),
                timezoneId = "Europe/London",
                bgMgdl = 120.0,
                iobUnits = 2.0,
                cobGrams = 0.0
            )
        )
        assertTrue(fxOnMorning.any { it is AutomationEffect.SetSmbEnabled && it.enabled }, "P4b must re-enable SMB at 06:05 morning safety restore")
    }

    @Test
    fun `holmBonferroni adjusts p-values monotonically and safetyVeto rejects stress-plant breaches`() {
        val raw = listOf(0.005, 0.04, 0.02, 0.25)
        val adj = TournamentScorer.holmBonferroni(raw)
        // Sorted indices: 0 (0.005 * 4 = 0.02), 2 (0.02 * 3 = 0.06), 1 (0.04 * 2 = 0.08), 3 (0.25 * 1 = 0.25)
        assertEquals(0.02, adj[0], 1e-9)
        assertEquals(0.08, adj[1], 1e-9)
        assertEquals(0.06, adj[2], 1e-9)
        assertEquals(0.25, adj[3], 1e-9)

        // Primary passes, Stress fails -> VETOED_BY_STRESS_PLANT
        val vetoed = TournamentScorer.classifyVerdict(
            primaryDeltaTitrPp = +4.5,
            primaryDeltaL2Upper90Pp = +0.3,
            primaryPureSleepDeltaL2Upper90Pp = +0.2,
            stressDeltaL2Upper90Pp = +2.1,
            stressDeltaL1MeanPp = +1.5
        )
        assertEquals("VETOED_BY_STRESS_PLANT", vetoed)

        // Primary L2 fails -> FAIL_PRIMARY_SAFETY
        val primaryFail = TournamentScorer.classifyVerdict(
            primaryDeltaTitrPp = +6.0,
            primaryDeltaL2Upper90Pp = +1.4,
            primaryPureSleepDeltaL2Upper90Pp = +0.4,
            stressDeltaL2Upper90Pp = +0.2,
            stressDeltaL1MeanPp = +0.5
        )
        assertEquals("FAIL_PRIMARY_SAFETY", primaryFail)

        // Both safe + meaningful TITR gain -> SAFE_CANDIDATE
        val safeWin = TournamentScorer.classifyVerdict(
            primaryDeltaTitrPp = +3.2,
            primaryDeltaL2Upper90Pp = +0.2,
            primaryPureSleepDeltaL2Upper90Pp = +0.1,
            stressDeltaL2Upper90Pp = +0.4,
            stressDeltaL1MeanPp = +0.8
        )
        assertEquals("SAFE_CANDIDATE", safeWin)
    }

    @Test
    fun `pairedClusterBootstrap returns exact zero delta for identical arrays and captures paired shift`() {
        val b = 10
        val n = 8
        val p0 = Array(b) { DoubleArray(n) { 60.0 + it } }
        val same = Array(b) { DoubleArray(n) { 60.0 + it } }
        val ciZero = TournamentScorer.pairedClusterBootstrap(same, p0, seed = 123L, nBoot = 500)
        assertEquals(0.0, ciZero.mean, 1e-9)
        assertEquals(0.0, ciZero.p05, 1e-9)
        assertEquals(0.0, ciZero.p95, 1e-9)

        val better = Array(b) { DoubleArray(n) { 65.0 + it } }
        val ciBetter = TournamentScorer.pairedClusterBootstrap(better, p0, seed = 123L, nBoot = 500)
        assertEquals(5.0, ciBetter.mean, 1e-6)
        assertEquals(5.0, ciBetter.p05, 1e-6)
        assertEquals(5.0, ciBetter.p95, 1e-6)
        assertTrue(ciBetter.twoSidedPValue < 0.01)
    }

    @Test
    fun `twoWayClusterBootstrap avoids single-draw quantization false alarms on rare binary L2 events`() {
        // 16 outer draws x 28 nights: policy eliminates L2 on 2 nights (-100) across most draws, with 1 isolated +100 flip on 1 draw
        val b = 16
        val n = 28
        val p0Bin = Array(b) { DoubleArray(n) { night -> if (night == 2 || night == 9) 100.0 else 0.0 } }
        val polBin = Array(b) { draw ->
            DoubleArray(n) { night ->
                when {
                    night == 2 && draw < 12 -> 0.0 // 12/16 draws cured night 2
                    night == 9 && draw < 6 -> 0.0  // 6/16 draws cured night 9
                    night == 15 && draw == 0 -> 100.0 // 1/448 isolated stochastic flip
                    night == 2 || night == 9 -> 100.0
                    else -> 0.0
                }
            }
        }
        val ci = TournamentScorer.pairedClusterBootstrap(polBin, p0Bin, seed = 777L, nBoot = 2000)
        assertTrue(ci.mean < -2.0, "Mean ΔL2 should be clearly negative, got ${ci.mean}")
        assertTrue(ci.p95 <= 1.0, "Two-way cluster bootstrap P95 must not suffer +3.57pp single-cell artifact, got ${ci.p95}")
    }

    @Test
    fun `summarizeDaytimeWindow scores 08_00-18_00 slice from 06_00-start rollout accurately`() {
        // 06:00 start -> steps 24..144 correspond to 08:00..18:00 (121 points = 10 hours)
        val grid = DoubleArray(163) { 115.0 } // 6.38 mmol/L (inside 3.9-7.8 and 3.9-10.0)
        // Early 06:30 dip (steps 5..8) BEFORE 08:00 should NOT count as a daytime 08:00-18:00 hypo
        for (s in 5..8) grid[s] = 62.0
        // Afternoon 14:00 spike > 10.0 mmol/L (185 mg/dL) for 6 steps (30 min out of 121 points)
        for (s in 96..101) grid[s] = 185.0

        val dm = DaytimeCheckRunner.summarizeDaytime08to18(grid)
        assertFalse(dm.hasL1Hypo, "06:30 dip must not count inside 08:00-18:00 daytime window")
        assertTrue(dm.tirPct in 94.0..96.0, "Expected ~115/121 (95.0%) TIR 3.9-10.0, got ${dm.tirPct}")
        assertTrue(dm.titrPct in 94.0..96.0, "Expected ~95.0% TITR 3.9-7.8, got ${dm.titrPct}")
        assertTrue(dm.timeAbove10Pct in 4.0..6.0, "Expected ~6/121 (5.0%) >10.0 mmol/L, got ${dm.timeAbove10Pct}")
    }

    @Test
    fun `stageBCatalog builds export-only P1_clean and combined P6 ratified bundle without 200pct pod boost day or night`() {
        val baseSched = sampleBaseSchedule()
        val settings = ControllerSettings(
            useDynamicSensitivity = true,
            dynIsfAdjustSensitivity = true,
            automationEventsJson = sampleAutomationJson()
        )
        val stageB = TournamentPolicyCatalog.buildStageB(settings, baseSched)
        val byName = stageB.associateBy { it.name }
        assertTrue(listOf("P0", "P5a", "P1_clean", "P6", "P6_plus5", "P6_withP4b").all { it in byName })

        val p6 = byName["P6"]!!
        assertEquals(false, p6.overrideDynIsfAdjustSensitivity, "P6 must turn dynIsfAdjustSensitivity OFF")
        val p6Sim = AutomationSimulator.fromAapsJson(p6.overrideAutomationEventsJson!!)
        // Even at 14:00 daytime, ratified P1_clean / P6 removes the 200% ProfileSwitch action completely while keeping SettingsExport!
        val dayPodMs = Instant.parse("2026-12-01T14:00:00Z").toEpochMilli()
        val fx = p6Sim.evaluateTick(
            AutomationEvalState(
                nowMs = dayPodMs,
                timezoneId = "Europe/London",
                bgMgdl = 110.0,
                lastPodChangeMs = dayPodMs - 60_000L,
                lastSettingsExportMs = dayPodMs - 3_600_000L
            )
        )
        assertTrue(fx.any { it is AutomationEffect.SettingsExport }, "P6 must keep SettingsExport on pod change")
        assertTrue(fx.none { it is AutomationEffect.ProfileSwitchPercent }, "Ratified P6 must remove 200% profile boost completely")
    }
}
