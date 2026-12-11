package sim

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ForecastEngineTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val baseStartMs = 1_765_447_200_000L // 2025-12-11T10:00:00Z

    private fun flatHistory(bgMmol: Double, hoursBack: Int = 3): ForecastHistorySpec {
        val bgMgdl = bgMmol * 18.01559
        val sgvs = (0..(hoursBack * 12)).map { idx ->
            val ts = baseStartMs - (hoursBack * 12 - idx) * 300_000L
            ForecastSgv(timestampMs = ts, mgdl = bgMgdl)
        }
        return ForecastHistorySpec(
            sgvs = sgvs,
            tdd24h = 45.0,
            tdd7d = 45.0,
            tdd4h = 7.5,
            tdd8to4h = 7.5
        )
    }

    private fun baseRequest(
        horizonMin: Int = 60,
        bgMmol: Double = 6.0,
        nDraws: Int = 40,
        seed: Long = 42L,
        controller: ForecastControllerSpec = ForecastControllerSpec(),
        body: ForecastBodySpec = ForecastBodySpec(
            isfTrueMgdlPerU = 36.0,
            csfTrueMgdlPerG = 6.0,
            residualSdMgdlPer5m = 2.0,
            residualLag1 = 0.3
        ),
        history: ForecastHistorySpec = flatHistory(bgMmol),
        scenario: ForecastScenarioSpec = ForecastScenarioSpec()
    ): ForecastRequest = ForecastRequest(
        startMs = baseStartMs,
        horizonMinutes = horizonMin,
        timezoneId = "Europe/London",
        nDraws = nDraws,
        seed = seed,
        profile = ForecastProfileSpec(
            basalUhr = listOf(1.0),
            icGramsPerU = listOf(6.0),
            isfMgdlPerU = listOf(36.0),
            targetLowMgdl = 99.0,
            targetHighMgdl = 99.0,
            diaHours = 9.0,
            peakMinutes = 75
        ),
        controller = controller,
        body = body,
        history = history,
        scenario = scenario
    )

    @Test
    fun `supports arbitrary horizons and is deterministic for a given seed`() {
        for (horizon in listOf(60, 240, 480)) {
            val req = baseRequest(horizonMin = horizon, nDraws = 20, seed = 1234L)
            val r1 = ForecastEngine.run(req)
            val r2 = ForecastEngine.run(req)
            assertEquals(horizon / 5 + 1, r1.steps.size, "horizon=$horizon")
            assertEquals(0, r1.steps.first().offsetMin)
            assertEquals(horizon, r1.steps.last().offsetMin)
            assertEquals(baseStartMs + horizon * 60_000L, r1.steps.last().timestampMs)
            assertEquals(r1.steps.last().bgP50Mmol, r2.steps.last().bgP50Mmol, 1e-9)
            assertEquals(r1.summary, r2.summary)
            assertTrue(r1.steps.last().bgP10Mmol <= r1.steps.last().bgP50Mmol)
            assertTrue(r1.steps.last().bgP50Mmol <= r1.steps.last().bgP90Mmol)
        }
    }

    @Test
    fun `real AAPS controller delivers SMBs on high BG and respects disableSmb`() {
        val highWithSmb = ForecastEngine.run(
            baseRequest(
                horizonMin = 120,
                bgMmol = 11.0,
                nDraws = 20,
                controller = ForecastControllerSpec(useSmb = true, enableSmbAlways = true)
            )
        )
        val highNoSmb = ForecastEngine.run(
            baseRequest(
                horizonMin = 120,
                bgMmol = 11.0,
                nDraws = 20,
                controller = ForecastControllerSpec(useSmb = false)
            )
        )
        assertTrue(highWithSmb.summary.totalSmbP50U > 0.0, "Expected SMBs on 11.0 mmol/L")
        assertEquals(0.0, highNoSmb.summary.totalSmbP50U, 1e-9)
        assertTrue(
            highWithSmb.summary.endBgP50Mmol < 11.0,
            "Closed-loop should bring 11.0 mmol/L down, got ${highWithSmb.summary.endBgP50Mmol}"
        )

        val windowDisabled = ForecastEngine.run(
            baseRequest(
                horizonMin = 120,
                bgMmol = 11.0,
                nDraws = 10,
                controller = ForecastControllerSpec(useSmb = true, enableSmbAlways = true),
                scenario = ForecastScenarioSpec(
                    disableSmbWindows = listOf(PlannedDisableSmb(offsetMin = 0, durationMin = 120))
                )
            )
        )
        assertEquals(0.0, windowDisabled.summary.totalSmbP50U, 1e-9)
    }

    @Test
    fun `profile percent and temp target overrides reduce insulin delivery`() {
        val baseline = ForecastEngine.run(
            baseRequest(horizonMin = 180, bgMmol = 7.5, nDraws = 25, seed = 77L)
        )
        val gentle = ForecastEngine.run(
            baseRequest(
                horizonMin = 180,
                bgMmol = 7.5,
                nDraws = 25,
                seed = 77L,
                controller = ForecastControllerSpec(profilePercentOverride = 80),
                scenario = ForecastScenarioSpec(
                    tempTargets = listOf(
                        PlannedTempTarget(offsetMin = 0, lowMgdl = 117.0, highMgdl = 117.0, durationMin = 180)
                    )
                )
            )
        )
        assertTrue(
            gentle.summary.totalInsulinP50U < baseline.summary.totalInsulinP50U,
            "80% + 6.5 TT should deliver less insulin (${gentle.summary.totalInsulinP50U} vs ${baseline.summary.totalInsulinP50U})"
        )
        assertTrue(gentle.summary.endBgP50Mmol > baseline.summary.endBgP50Mmol)
    }

    @Test
    fun `slow meals peak lower at +60m than fast meals and two-wave rises later`() {
        val fast = ForecastEngine.run(
            baseRequest(
                horizonMin = 240,
                bgMmol = 6.0,
                nDraws = 25,
                seed = 99L,
                scenario = ForecastScenarioSpec(
                    meals = listOf(PlannedMeal(offsetMin = 0, grams = 60.0, speed = "fast", announced = false))
                )
            )
        )
        val slow = ForecastEngine.run(
            baseRequest(
                horizonMin = 240,
                bgMmol = 6.0,
                nDraws = 25,
                seed = 99L,
                scenario = ForecastScenarioSpec(
                    meals = listOf(PlannedMeal(offsetMin = 0, grams = 60.0, speed = "slow", announced = false))
                )
            )
        )
        val twoWave = ForecastEngine.run(
            baseRequest(
                horizonMin = 240,
                bgMmol = 6.0,
                nDraws = 25,
                seed = 99L,
                scenario = ForecastScenarioSpec(
                    meals = listOf(PlannedMeal(offsetMin = 0, grams = 60.0, speed = "two_wave", announced = false))
                )
            )
        )
        val fast60 = fast.steps.first { it.offsetMin == 60 }.bgP50Mmol
        val slow60 = slow.steps.first { it.offsetMin == 60 }.bgP50Mmol
        assertTrue(
            slow60 < fast60 - 0.5,
            "Slow meal at +60m ($slow60) should be noticeably lower than fast meal ($fast60)"
        )
        val twoWaveLateRise =
            twoWave.steps.first { it.offsetMin == 210 }.bgP50Mmol -
                twoWave.steps.first { it.offsetMin == 105 }.bgP50Mmol
        val fastLateRise =
            fast.steps.first { it.offsetMin == 210 }.bgP50Mmol -
                fast.steps.first { it.offsetMin == 105 }.bgP50Mmol
        assertTrue(
            twoWaveLateRise > fastLateRise + 0.5,
            "Two-wave meal should rise more in +105..+210m ($twoWaveLateRise vs fast $fastLateRise)"
        )
    }

    @Test
    fun `walking with active IOB pulls BG lower than sitting`() {
        val historyWithBolus = flatHistory(7.0).copy(
            boluses = listOf(ForecastBolus(timestampMs = baseStartMs - 25 * 60_000L, units = 3.5, isSmb = false))
        )
        val sit = ForecastEngine.run(
            baseRequest(horizonMin = 60, bgMmol = 7.0, nDraws = 30, seed = 55L, history = historyWithBolus)
        )
        val walk = ForecastEngine.run(
            baseRequest(
                horizonMin = 60,
                bgMmol = 7.0,
                nDraws = 30,
                seed = 55L,
                history = historyWithBolus,
                scenario = ForecastScenarioSpec(
                    activities = listOf(
                        PlannedActivity(offsetMin = 5, durationMin = 20, kind = "walk", isfMultiplier = 2.4)
                    )
                )
            )
        )
        assertTrue(
            walk.summary.endBgP50Mmol < sit.summary.endBgP50Mmol - 0.5,
            "20m walk with 3.5U IOB should land lower than sitting (${walk.summary.endBgP50Mmol} vs ${sit.summary.endBgP50Mmol})"
        )
    }

    @Test
    fun `fresh pod warmup runs warmer initially and 200pct boost raises hypo risk`() {
        val mealAndBolus = ForecastScenarioSpec(
            meals = listOf(PlannedMeal(offsetMin = 10, grams = 30.0, speed = "mixed")),
            boluses = listOf(PlannedBolus(offsetMin = 5, units = 4.0))
        )
        val established = ForecastEngine.run(
            baseRequest(horizonMin = 180, bgMmol = 7.0, nDraws = 30, seed = 88L, scenario = mealAndBolus)
        )
        val freshPod = ForecastEngine.run(
            baseRequest(
                horizonMin = 180,
                bgMmol = 7.0,
                nDraws = 30,
                seed = 88L,
                scenario = mealAndBolus.copy(
                    podChanges = listOf(PlannedPodChange(offsetMin = 0))
                )
            )
        )
        val fresh90 = freshPod.steps.first { it.offsetMin == 90 }.bgP50Mmol
        val est90 = established.steps.first { it.offsetMin == 90 }.bgP50Mmol
        assertTrue(
            fresh90 > est90 + 0.3,
            "Fresh pod at +90m ($fresh90) should run warmer than established pod ($est90)"
        )

        val boost200 = ForecastEngine.run(
            baseRequest(
                horizonMin = 240,
                bgMmol = 7.0,
                nDraws = 30,
                seed = 88L,
                scenario = ForecastScenarioSpec(
                    podChanges = listOf(
                        PlannedPodChange(offsetMin = 0, profilePercent = 200, durationMin = 120)
                    )
                )
            )
        )
        val cleanPod = ForecastEngine.run(
            baseRequest(
                horizonMin = 240,
                bgMmol = 7.0,
                nDraws = 30,
                seed = 88L,
                scenario = ForecastScenarioSpec(
                    podChanges = listOf(PlannedPodChange(offsetMin = 0))
                )
            )
        )
        assertTrue(
            boost200.summary.nadirP50Mmol < cleanPod.summary.nadirP50Mmol,
            "200% pod boost should produce lower nadir (${boost200.summary.nadirP50Mmol} vs ${cleanPod.summary.nadirP50Mmol})"
        )
    }

    @Test
    fun `JSON single and batch entry points round-trip cleanly`() {
        val req = baseRequest(horizonMin = 60, nDraws = 10, seed = 7L, scenario = ForecastScenarioSpec())
            .copy(returnSampleTrajectories = 3)
        val outJson = ForecastEngine.runJson(json.encodeToString(req))
        val parsed = json.decodeFromString<ForecastResult>(outJson)
        assertEquals(13, parsed.steps.size)
        assertEquals(3, parsed.sampleTrajectoriesMmol.size)
        assertEquals(13, parsed.sampleTrajectoriesMmol.first().size)

        val batchOut = ForecastEngine.runBatchJson(
            json.encodeToString(listOf(req.copy(label = "sit"), req.copy(label = "walk", seed = 8L)))
        )
        val batch = json.decodeFromString<List<ForecastResult>>(batchOut)
        assertEquals(listOf("sit", "walk"), batch.map { it.label })
    }

    @Test
    fun `handles stale SGVs older than 10h without crashing`() {
        val staleHistory = ForecastHistorySpec(
            sgvs = listOf(
                ForecastSgv(baseStartMs - 14 * 3_600_000L, 120.0),
                ForecastSgv(baseStartMs - 13 * 3_600_000L, 122.0)
            )
        )
        val res = ForecastEngine.run(baseRequest(horizonMin = 60, nDraws = 10, history = staleHistory))
        assertEquals(13, res.steps.size)
    }

    @Test
    fun `pre-start 200pct profile switch carries excess basal insulin into the forecast plant`() {
        val normal = ForecastEngine.run(
            baseRequest(horizonMin = 90, bgMmol = 7.0, nDraws = 25, seed = 61L)
        )
        val boostedHistory = flatHistory(7.0).copy(
            profileSwitches = listOf(
                ForecastProfileSwitch(
                    timestampMs = baseStartMs - 120 * 60_000L,
                    percentage = 200,
                    durationMin = 120
                )
            )
        )
        val afterBoost = ForecastEngine.run(
            baseRequest(horizonMin = 90, bgMmol = 7.0, nDraws = 25, seed = 61L, history = boostedHistory)
        )
        assertTrue(
            afterBoost.summary.endBgP50Mmol < normal.summary.endBgP50Mmol - 0.3,
            "2h of 200% basal before start should pull BG lower (${afterBoost.summary.endBgP50Mmol} vs ${normal.summary.endBgP50Mmol})"
        )
    }
}
