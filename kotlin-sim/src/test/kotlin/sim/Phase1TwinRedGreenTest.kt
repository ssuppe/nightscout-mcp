package sim

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Phase1TwinRedGreenTest {

    @Test
    fun `insulinCurve boundary and peak at 75m DIA 9h matches ICfg exponential formula`() {
        val atZero = InsulinCurve.calc(amount = 1.0, minutesAgo = 0.0, peakMinutes = 75, diaHours = 9.0)
        assertEquals(1.0, atZero.iob, 1e-6)
        assertEquals(0.0, atZero.activity, 1e-9)

        val atEnd = InsulinCurve.calc(amount = 1.0, minutesAgo = 540.0, peakMinutes = 75, diaHours = 9.0)
        assertEquals(0.0, atEnd.iob, 1e-9)
        assertEquals(0.0, atEnd.activity, 1e-9)

        val a74 = InsulinCurve.calc(1.0, 74.0, peakMinutes = 75, diaHours = 9.0).activity
        val a75 = InsulinCurve.calc(1.0, 75.0, peakMinutes = 75, diaHours = 9.0).activity
        val a76 = InsulinCurve.calc(1.0, 76.0, peakMinutes = 75, diaHours = 9.0).activity
        assertTrue(a75 > a74 && a75 > a76, "Expected activity peak strictly at 75 min: a74=$a74, a75=$a75, a76=$a76")

        // Integral of activity dt from 0..540m (midpoint rule, dt=0.5m) must equal 1.0 unit
        var integral = 0.0
        val dt = 0.5
        var t = 0.25
        while (t < 540.0) {
            integral += InsulinCurve.calc(1.0, t, peakMinutes = 75, diaHours = 9.0).activity * dt
            t += dt
        }
        assertEquals(1.0, integral, 2e-3)
    }

    @Test
    fun `profileScaler scales basal up and ISF and IC down while keeping targets unchanged`() {
        val scaled200 = ProfileScaler.scaleValues(
            baseBasalUhr = 0.95,
            baseIsfRaw = 4.5,
            baseIcGramsPerU = 6.4,
            baseTargetLowRaw = 5.5,
            baseTargetHighRaw = 5.5,
            isMmol = true,
            percentage = 200
        )
        assertEquals(1.90, scaled200.basalUhr, 1e-6)
        assertEquals(2.25 * ProfileScaler.MMOLL_TO_MGDL, scaled200.isfMgdl, 1e-3)
        assertEquals(3.2, scaled200.icGramsPerU, 1e-6)
        assertEquals(5.5 * ProfileScaler.MMOLL_TO_MGDL, scaled200.targetLowMgdl, 1e-3)
        assertEquals(5.5 * ProfileScaler.MMOLL_TO_MGDL, scaled200.targetHighMgdl, 1e-3)
    }

    @Test
    fun `dynIsfMath uses divisor 55 for peak 75 and doubles weighted TDD under 200 percent profile`() {
        assertEquals(55, DynIsfMath.insulinDivisor(peakMinutes = 75))
        assertEquals(65, DynIsfMath.insulinDivisor(peakMinutes = 65))
        assertEquals(75, DynIsfMath.insulinDivisor(peakMinutes = 45))

        val tdd100 = DynIsfMath.weightedTdd(
            tddLast4h = 10.0,
            tddLast8to4h = 8.0,
            tdd1d = 50.0,
            tdd7d = 48.0,
            dynIsfAdjustPct = 75.0,
            profilePercentage = 100
        )
        val tdd200 = DynIsfMath.weightedTdd(
            tddLast4h = 10.0,
            tddLast8to4h = 8.0,
            tdd1d = 50.0,
            tdd7d = 48.0,
            dynIsfAdjustPct = 75.0,
            profilePercentage = 200
        )
        assertEquals(tdd100 * 2.0, tdd200, 1e-6)

        val isf100 = DynIsfMath.variableIsfMgdl(tdd100, bgMgdl = 180.0, peakMinutes = 75)
        val isf200 = DynIsfMath.variableIsfMgdl(tdd200, bgMgdl = 180.0, peakMinutes = 75)
        assertEquals(isf100 / 2.0, isf200, 1e-6)
    }

    @Test
    fun `causalTempBasal recovers original 30m duration before future truncation`() {
        val t0 = 1_700_000_000_000L
        val records = listOf(
            // Enacted as 30m at t0, later truncated in Nightscout to 5m10s when replaced at t0 + 310s
            RawTempBasalRecord(
                startMs = t0,
                rateUhr = 2.2,
                storedDurationMs = 310_000L,
                enactedDurationMinAtStart = 30
            ),
            RawTempBasalRecord(
                startMs = t0 + 310_000L,
                rateUhr = 0.0,
                storedDurationMs = 1_800_000L,
                enactedDurationMinAtStart = 30
            )
        )

        // Evaluated causally at t0 + 4m00s (BEFORE t0 + 310s existed!)
        val snapAt4m = CausalTempBasalResolver.resolveAt(records, scheduledBasalUhr = 1.0, nowMs = t0 + 240_000L)
        assertEquals(2.2, snapAt4m.rateUhr, 1e-6)
        assertEquals(26.0, snapAt4m.remainingMinutes, 0.2)
        // Remaining 26m of (2.2 - 1.0 = +1.2 U/h) = +0.52 U projected future net basal
        assertEquals(1.2 * (26.0 / 60.0), snapAt4m.projectedFutureNetBasalUnits, 0.02)
    }

    @Test
    fun `determineBasalSmb issues quantized SMB on normal target and blocks SMB on high temp target`() {
        val normalDecision = ControllerTwinFacade.evaluateSyntheticScenario(
            SyntheticSmbScenario(
                bgMgdl = 165.0,
                deltaMgdl = 4.0,
                cobGrams = 30.0,
                currentIobUnits = 1.2,
                targetBgMgdl = 99.0,
                isTempTargetActive = false,
                enableSmbWithHighTempTarget = false,
                minutesSinceLastBolus = 15.0
            )
        )
        assertTrue(normalDecision.smbUnits >= 0.05, "Expected positive SMB >= 0.05 U, got ${normalDecision.smbUnits} (${normalDecision.reason})")
        val remainder = abs((normalDecision.smbUnits * 20.0) - kotlin.math.round(normalDecision.smbUnits * 20.0))
        assertTrue(remainder < 1e-6, "Expected Omnipod 0.05 U quantization, got ${normalDecision.smbUnits}")

        // High Temp Target (110 mg/dL > 100 mg/dL) with enableSmbWithHighTempTarget = false MUST block SMB
        val highTtDecision = ControllerTwinFacade.evaluateSyntheticScenario(
            SyntheticSmbScenario(
                bgMgdl = 165.0,
                deltaMgdl = 4.0,
                cobGrams = 30.0,
                currentIobUnits = 1.2,
                targetBgMgdl = 110.0,
                isTempTargetActive = true,
                enableSmbWithHighTempTarget = false,
                minutesSinceLastBolus = 15.0
            )
        )
        assertEquals(0.0, highTtDecision.smbUnits, 1e-9)
    }

    @Test
    fun `automationEngine enforces 5 minute cooldown and supports ActionSMBChange`() {
        val harness = AutomationTestHarness()
        assertTrue(harness.isSmbEnabled())

        val t0 = 1_700_000_000_000L
        assertTrue(harness.fireRuleWith5MinCooldown("p4b-smb-off", nowMs = t0, smbToggleTo = false))
        assertFalse(harness.isSmbEnabled())

        // 4m59s later -> blocked by 5-minute rule cooldown
        assertFalse(harness.fireRuleWith5MinCooldown("p4b-smb-off", nowMs = t0 + 299_000L, smbToggleTo = true))
        assertFalse(harness.isSmbEnabled())

        // Exactly 5m00s later -> allowed to fire again
        assertTrue(harness.fireRuleWith5MinCooldown("p4b-smb-off", nowMs = t0 + 300_000L, smbToggleTo = true))
        assertTrue(harness.isSmbEnabled())
    }

    @Test
    fun `automationEngine scene latch keeps active scene running after disable flag`() {
        val harness = AutomationTestHarness(
            scenes = listOf(
                SimSceneDef(
                    name = "Run-Night Sleep",
                    enabled = false,
                    durationMinutes = 390,
                    profilePercentage = 85,
                    tempTargetMgdl = 108.0
                )
            )
        )
        val t2330 = 1_700_000_000_000L
        val t2345 = t2330 + 15 * 60_000L
        val t0200 = t2330 + 150 * 60_000L
        val t0601 = t2330 + 391 * 60_000L
        val nextNight2330 = t2330 + 24 * 3600_000L

        // Morning run rule arms the scene
        harness.setSceneEnabled("Run-Night Sleep", true)
        assertTrue(harness.runScene("Run-Night Sleep", nowMs = t2330))
        assertEquals("Run-Night Sleep", harness.activeSceneNameAt(t2330 + 60_000L))

        // 23:45 disarm rule clears enabled flag WITHOUT stopping the running scene
        harness.setSceneEnabled("Run-Night Sleep", false)
        assertEquals("Run-Night Sleep", harness.activeSceneNameAt(t0200))

        // Expires after 390m (06:00)
        assertNull(harness.activeSceneNameAt(t0601))

        // Rest night 23:30: disabled scene returns false (SceneDisabled no-op)
        assertFalse(harness.runScene("Run-Night Sleep", nowMs = nextNight2330))
        assertNull(harness.activeSceneNameAt(nextNight2330 + 60_000L))
    }
}
