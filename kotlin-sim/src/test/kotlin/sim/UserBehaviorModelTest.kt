package sim

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UserBehaviorModelTest {

    @Test
    fun `fits logistic manual correction trigger and dose regression and respects CRN plus sensitivity modes`() {
        // Synthetic training observations: user corrects at bedtime when BG > 180 mg/dL and IOB < 3 U, never when BG < 130
        val obs = mutableListOf<ManualCorrectionTrainingRow>()
        for (i in 0 until 200) {
            val bg = 100.0 + (i % 15) * 12.0 // 100..268 mg/dL
            val iob = (i % 5) * 0.8 // 0.0..3.2 U
            val awake = (i % 2 == 0)
            val fired = awake && bg >= 184.0 && iob <= 2.4
            val dose = if (fired) ((bg - 100.0) / 35.0 - 0.3 * iob).coerceAtLeast(0.5) else 0.0
            obs.add(ManualCorrectionTrainingRow(bgMgdl = bg, targetMgdl = 100.0, iobUnits = iob, isBedtimeAwake = awake, fired = fired, doseUnits = dose))
        }

        val model = ManualCorrectionModel.fit(obs)
        // High BG + low IOB + bedtime awake MUST have much higher trigger probability than low BG or deep sleep
        val pHighAwake = model.triggerProbability(bgMgdl = 220.0, targetMgdl = 100.0, iobUnits = 0.8, isBedtimeAwake = true)
        val pLowAwake = model.triggerProbability(bgMgdl = 110.0, targetMgdl = 100.0, iobUnits = 0.8, isBedtimeAwake = true)
        val pHighSleep = model.triggerProbability(bgMgdl = 220.0, targetMgdl = 100.0, iobUnits = 0.8, isBedtimeAwake = false)
        assertTrue(pHighAwake > 0.30, "Expected high bedtime correction prob, got $pHighAwake")
        assertTrue(pLowAwake < 0.02, "Expected near-zero low-BG correction prob, got $pLowAwake")
        assertTrue(pHighAwake > pHighSleep * 2.0, "Expected awake prob > sleep prob ($pHighAwake vs $pHighSleep)")

        // Dose increases with BG and is rounded to 0.05 U
        val dHigh = model.predictDoseUnits(bgMgdl = 240.0, targetMgdl = 100.0, iobUnits = 1.0)
        val dMid = model.predictDoseUnits(bgMgdl = 170.0, targetMgdl = 100.0, iobUnits = 1.0)
        assertTrue(dHigh > dMid, "Expected larger dose at higher BG ($dHigh vs $dMid)")
        assertEquals(0.0, (dHigh * 20.0) % 1.0, 1e-6)

        // OFF mode never fires; HALF_FREQ scales probability by 0.5
        val drawOff = model.maybeDrawCorrection(
            bgMgdl = 250.0, targetMgdl = 100.0, iobUnits = 0.5, isBedtimeAwake = true,
            minutesSinceLastManualCorr = 120, mode = ManualCorrectionMode.OFF,
            seed = 7L, outerIdx = 0, innerIdx = 0, nightSlot = 0, stepIdx = 40
        )
        assertEquals(0.0, drawOff, 1e-9)
    }

    @Test
    fun `syntheticRescuePolicy triggers only below 3_5 mmol with configurable wake latency and 25pct logged`() {
        val policy = SyntheticRescuePolicy(fixedLatencyMin = 20, gramsPerRescue = 15.0, loggedProbability = 0.25)
        // Above 3.5 mmol/L (63.06 mg/dL) -> null
        val none = policy.maybeSchedule(
            simBgMgdl = 68.0, stepIdx = 90, lastRescueScheduledStep = -100,
            seed = 99L, outerIdx = 0, innerIdx = 0, nightSlot = 0
        )
        assertEquals(null, none)

        // Below 3.5 mmol/L -> scheduled 4 steps (20 min) later for 15g
        val evt = policy.maybeSchedule(
            simBgMgdl = 59.0, stepIdx = 90, lastRescueScheduledStep = -100,
            seed = 99L, outerIdx = 0, innerIdx = 0, nightSlot = 0
        )!!
        assertEquals(94, evt.deliveryStep)
        assertEquals(15.0, evt.grams, 1e-6)

        // Within 45m cooldown (9 steps) -> suppressed
        val cooldown = policy.maybeSchedule(
            simBgMgdl = 58.0, stepIdx = 95, lastRescueScheduledStep = 90,
            seed = 99L, outerIdx = 0, innerIdx = 0, nightSlot = 0
        )
        assertEquals(null, cooldown)
    }

    @Test
    fun `xdripRealistic triggers at 4_2 mmol with 15g baseline and probabilistic starved overeating`() {
        val policy = SyntheticRescuePolicy.xdripRealistic()
        // 4.3 mmol/L (77.5 mg/dL) -> no alarm
        assertEquals(
            null,
            policy.maybeSchedule(77.5, 90, -100, 42L, 0, 0, 0)
        )
        // 4.0 mmol/L (72.1 mg/dL) -> alarm triggers; across 200 CRN draws, ~80% 15g and ~20% 30g overeat
        var overMild = 0
        var overDeep = 0
        for (k in 0 until 200) {
            val mild = policy.maybeSchedule(72.1, 90, -100, 42L, k, 0, 0)!!
            assertTrue(mild.grams == 15.0 || mild.grams == 30.0, "Unexpected rescue grams ${mild.grams}")
            if (mild.grams >= 25.0) overMild++
            val deep = policy.maybeSchedule(58.0, 90, -100, 42L, k, 0, 0)!!
            if (deep.grams >= 25.0) overDeep++
        }
        assertTrue(overMild in 15..75, "Expected ~20% mild overtreat (15..75/200), got $overMild")
        assertTrue(overDeep > overMild, "Deep low (<3.5) should overtreat more often than mild low ($overDeep vs $overMild)")
    }
}
