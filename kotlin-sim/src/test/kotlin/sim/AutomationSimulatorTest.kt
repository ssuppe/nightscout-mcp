package sim

import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutomationSimulatorTest {

    private fun baseState(
        nowIso: String = "2026-12-01T02:15:00Z",
        bgMgdl: Double = 100.0,
        deltaMgdl: Double = 0.0,
        shortAvgDeltaMgdl: Double = 0.0,
        longAvgDeltaMgdl: Double = 0.0,
        iobUnits: Double = 0.5,
        cobGrams: Double = 0.0,
        hasActiveTempTarget: Boolean = false,
        activeProfilePercent: Int = 100,
        cannulaAgeHours: Double? = 24.0,
        lastNormalBolusAgoMin: Int? = 180
    ): AutomationEvalState = AutomationEvalState(
        nowMs = ZonedDateTime.parse(nowIso).toInstant().toEpochMilli(),
        timezoneId = "Europe/London",
        bgMgdl = bgMgdl,
        deltaMgdl = deltaMgdl,
        shortAvgDeltaMgdl = shortAvgDeltaMgdl,
        longAvgDeltaMgdl = longAvgDeltaMgdl,
        iobUnits = iobUnits,
        cobGrams = cobGrams,
        hasActiveTempTarget = hasActiveTempTarget,
        activeProfilePercent = activeProfilePercent,
        cannulaAgeHours = cannulaAgeHours,
        lastNormalBolusAgoMin = lastNormalBolusAgoMin
    )

    @Test
    fun `parses AAPS AUTOMATION_EVENTS double-encoded JSON string format and runs preconditions plus cooldown`() {
        // Matches AutomationEventObject.toJSON(): trigger & each action/child trigger are JSON *strings*
        val aapsJson = """
            [
              {
                "id": "rule-low-guard",
                "title": "Overnight Low Guard",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerTimeRange\\\",\\\"data\\\":{\\\"start\\\":0,\\\"end\\\":450}}\",\"{\\\"type\\\":\\\"TriggerBg\\\",\\\"data\\\":{\\\"bg\\\":4.8,\\\"units\\\":\\\"mmol\\\",\\\"comparator\\\":\\\"IS_EQUAL_OR_LESSER\\\"}}\",\"{\\\"type\\\":\\\"TriggerDelta\\\",\\\"data\\\":{\\\"value\\\":-0.1,\\\"units\\\":\\\"mmol\\\",\\\"deltaType\\\":\\\"SHORT_AVERAGE\\\",\\\"comparator\\\":\\\"IS_LESSER\\\"}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionStartTempTarget\",\"data\":{\"value\":7.0,\"units\":\"mmol\",\"durationInMinutes\":45}}",
                  "{\"type\":\"ActionProfileSwitchPercent\",\"data\":{\"percentage\":50.0,\"durationInMinutes\":15}}"
                ]
              }
            ]
        """.trimIndent()

        val sim = AutomationSimulator.fromAapsJson(aapsJson)
        assertEquals(1, sim.rules.size)

        // Condition met: 02:15 (135 min in (0, 450)), BG 86 mg/dL (<= round(4.8*18.0182)=86), shortAvgDelta -3.0 (< -1.8)
        val effects1 = sim.evaluateTick(baseState(bgMgdl = 86.0, shortAvgDeltaMgdl = -3.0))
        assertEquals(2, effects1.size)
        assertTrue(effects1[0] is AutomationEffect.StartTempTarget)
        assertEquals(45, (effects1[0] as AutomationEffect.StartTempTarget).durationMin)
        assertEquals(50, (effects1[1] as AutomationEffect.ProfileSwitchPercent).percentage)

        // Cooldown (5 minutes): firing 4 minutes later MUST be suppressed even if preconditions pass
        val effectsCooldown = sim.evaluateTick(baseState(nowIso = "2026-12-01T02:19:00Z", bgMgdl = 82.0, shortAvgDeltaMgdl = -3.0))
        assertTrue(effectsCooldown.isEmpty())

        // After 5m cooldown, if Temp Target is ALREADY active, ActionStartTempTarget built-in precondition NOT_EXISTS blocks rule!
        val effectsPrecondBlocked = sim.evaluateTick(
            baseState(nowIso = "2026-12-01T02:21:00Z", bgMgdl = 82.0, shortAvgDeltaMgdl = -3.0, hasActiveTempTarget = true)
        )
        assertTrue(effectsPrecondBlocked.isEmpty())

        // Once TT expires (hasActiveTempTarget = false) and profile is 100%, rule fires again
        val effects2 = sim.evaluateTick(
            baseState(nowIso = "2026-12-01T02:21:00Z", bgMgdl = 82.0, shortAvgDeltaMgdl = -3.0, hasActiveTempTarget = false)
        )
        assertEquals(2, effects2.size)
    }

    @Test
    fun `supports TriggerTimeRange wrap-around midnight with strict inequality and ActionStopProcessing`() {
        val aapsJson = """
            [
              {
                "id": "rule-pod-guard",
                "title": "Pod Guard",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerTimeRange\\\",\\\"data\\\":{\\\"start\\\":1320,\\\"end\\\":420}}\",\"{\\\"type\\\":\\\"TriggerCannulaAge\\\",\\\"data\\\":{\\\"cannulaAgeHours\\\":3.0,\\\"comparator\\\":\\\"IS_LESSER\\\"}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionSMBChange\",\"data\":{\"smbState\":false}}",
                  "{\"type\":\"ActionStopProcessing\",\"data\":{}}"
                ]
              },
              {
                "id": "rule-below",
                "title": "Should be stopped by ActionStopProcessing",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerIob\\\",\\\"data\\\":{\\\"insulin\\\":0.0,\\\"comparator\\\":\\\"IS_EQUAL_OR_GREATER\\\"}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionStartTempTarget\",\"data\":{\"value\":6.5,\"units\":\"mmol\",\"durationInMinutes\":30}}"
                ]
              }
            ]
        """.trimIndent()

        val sim = AutomationSimulator.fromAapsJson(aapsJson)
        // Strictly at 22:00 (1320 min): TriggerTimeRange uses strict '<' per TriggerTimeRange.kt:44 -> rule-pod-guard false, rule-below runs!
        val atBoundary = sim.evaluateTick(baseState(nowIso = "2026-12-01T22:00:00Z", cannulaAgeHours = 1.5))
        assertEquals(1, atBoundary.size)
        assertTrue(atBoundary[0] is AutomationEffect.StartTempTarget)

        // At 22:05 (1325 min) with cannulaAge 1.5h: rule-pod-guard fires SMB=false AND stops rule-below!
        val activeGuard = sim.evaluateTick(baseState(nowIso = "2026-12-01T22:05:00Z", cannulaAgeHours = 1.5))
        assertEquals(1, activeGuard.size)
        assertEquals(AutomationEffect.SetSmbEnabled(false), activeGuard[0])

        // Even 2 minutes later (inside rule-pod-guard's 5m cooldown), ActionStopProcessing STILL stops rule-below
        // while rule-pod-guard's conditions remain true (per AutomationRuntime.kt:590)!
        val duringCooldown = sim.evaluateTick(baseState(nowIso = "2026-12-01T22:07:00Z", cannulaAgeHours = 1.5))
        assertTrue(duringCooldown.isEmpty())
    }

    @Test
    fun `supports Scene latch enable-start-disable for P2 run-night policy`() {
        val latch = SceneLatchState(id = "run-night-scene", enabled = false, activeUntilMs = null)
        // Rest night: 23:30 start does nothing because scene is disabled
        val t2330 = ZonedDateTime.parse("2026-12-01T23:30:00Z").toInstant().toEpochMilli()
        val t2345 = ZonedDateTime.parse("2026-12-01T23:45:00Z").toInstant().toEpochMilli()
        val t0300 = ZonedDateTime.parse("2026-12-02T03:00:00Z").toInstant().toEpochMilli()
        val t0600 = ZonedDateTime.parse("2026-12-02T06:00:00Z").toInstant().toEpochMilli()

        assertFalse(latch.tryStart(t2330, durationMin = 390))
        assertFalse(latch.isRunningAt(t0300))

        // Run day: morning enables scene, 23:30 starts it (until 06:00), 23:45 disables future starts without cancelling running scene
        latch.setEnabled(true)
        assertTrue(latch.tryStart(t2330, durationMin = 390))
        latch.setEnabled(false)
        assertTrue(latch.isRunningAt(t2345))
        assertTrue(latch.isRunningAt(t0300))
        assertFalse(latch.isRunningAt(t0600))
    }

    @Test
    fun `supports TriggerPodChange firing once until settings export updates`() {
        val aapsJson = """
            [
              {
                "id": "rule-pod-change",
                "title": "Pod Change Boost",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerPodChange\\\",\\\"data\\\":{}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionSettingsExport\",\"data\":{\"text\":\"export\"}}",
                  "{\"type\":\"ActionProfileSwitchPercent\",\"data\":{\"percentage\":200.0,\"durationInMinutes\":120}}"
                ]
              }
            ]
        """.trimIndent()
        val sim = AutomationSimulator.fromAapsJson(aapsJson)
        val tPod = ZonedDateTime.parse("2026-01-15T23:00:00Z").toInstant().toEpochMilli()
        val tExportOld = tPod - 3_600_000L

        // Pod changed more recently than last settings export -> fires 200% / 120m + SettingsExport
        val st1 = baseState(nowIso = "2026-01-15T23:05:00Z").copy(
            lastPodChangeMs = tPod,
            lastSettingsExportMs = tExportOld
        )
        val fx1 = sim.evaluateTick(st1)
        assertTrue(fx1.any { it is AutomationEffect.ProfileSwitchPercent && it.percentage == 200 && it.durationMin == 120 })
        assertTrue(fx1.any { it is AutomationEffect.SettingsExport })

        // Once settings export timestamp updates to >= tPod, does not fire again
        val st2 = baseState(nowIso = "2026-01-15T23:15:00Z").copy(
            lastPodChangeMs = tPod,
            lastSettingsExportMs = tPod + 300_000L
        )
        assertTrue(sim.evaluateTick(st2).isEmpty())
    }
}
