package sim

import java.time.ZonedDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ClosedLoopSimulatorTest {

    private fun syntheticDataset(): Pair<LoadedReplayDataset, BodyModelParams> {
        val startZdt = ZonedDateTime.parse("2026-01-15T18:00:00Z")
        val startMs = startZdt.toInstant().toEpochMilli()
        val sched = BaseProfileSchedule(
            name = "Synthetic Profile",
            isMmol = true,
            timezoneId = "Europe/London",
            diaHours = 9.0,
            peakMinutes = 75,
            basalBlocks = listOf(TimedBlock(0, 1.0)),
            isfBlocks = listOf(TimedBlock(0, 2.5)), // 45 mg/dL/U
            icBlocks = listOf(TimedBlock(0, 6.5)),
            targetBlocks = listOf(TimedTargetBlock(0, 5.2, 5.8))
        )
        val ps = listOf(ProfileSwitchEvent(startMs - 10 * 86_400_000L, sched, 100, 0L))
        val profileTimeline = ProfileTimeline(ps)

        // 8 days of pre-18:00 SGVs (flat 125 mg/dL) + 18:00->07:30 SGVs
        val sgvs = mutableListOf<SgvSample>()
        var t = startMs - 8 * 86_400_000L
        while (t <= startMs + 14 * 3_600_000L) {
            sgvs.add(SgvSample(t, 125.0))
            t += 300_000L
        }
        // Prior 7 days of realistic daily boluses (~30U/day + 24U basal = 54U TDD)
        val boluses = mutableListOf<BolusSample>()
        val carbs = mutableListOf<CarbSample>()
        for (d in 1..8) {
            val dayBase = startMs - d * 86_400_000L
            boluses.add(BolusSample(dayBase + 2 * 3_600_000L, 10.0, false))
            boluses.add(BolusSample(dayBase + 8 * 3_600_000L, 10.0, false))
            boluses.add(BolusSample(dayBase + 14 * 3_600_000L, 10.0, false))
            carbs.add(CarbSample(dayBase + 2 * 3_600_000L, 60.0))
            carbs.add(CarbSample(dayBase + 8 * 3_600_000L, 60.0))
            carbs.add(CarbSample(dayBase + 14 * 3_600_000L, 60.0))
        }
        // Dinner at 19:00 on target evening: 45g carbs + 5.0U bolus
        val dinnerMs = startMs + 60 * 60_000L
        carbs.add(CarbSample(dinnerMs, 45.0))
        boluses.add(BolusSample(dinnerMs, 5.0, false))
        boluses.sortBy { it.timestampMs }
        carbs.sortBy { it.timestampMs }

        val tddEngine = TddCalculatorEngine(
            startMs = sgvs.first().timestampMs,
            endMs = sgvs.last().timestampMs + 600_000L,
            boluses = boluses,
            tempBasals = emptyList(),
            carbs = carbs,
            profileTimeline = profileTimeline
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
            profileTimeline = profileTimeline
        )
        val autoJson = """
            [
              {
                "id": "low-guard",
                "title": "Low Guard",
                "enabled": true,
                "userAction": false,
                "trigger": "{\"type\":\"TriggerConnector\",\"data\":{\"connectorType\":\"AND\",\"triggerList\":[\"{\\\"type\\\":\\\"TriggerBg\\\",\\\"data\\\":{\\\"bg\\\":4.4,\\\"units\\\":\\\"mmol\\\",\\\"comparator\\\":\\\"IS_EQUAL_OR_LESSER\\\"}}\"]}}",
                "actions": [
                  "{\"type\":\"ActionStartTempTarget\",\"data\":{\"value\":7.0,\"units\":\"mmol\",\"durationInMinutes\":30}}"
                ]
              }
            ]
        """.trimIndent()
        val settings = ControllerSettings(automationEventsJson = autoJson)
        val dataset = LoadedReplayDataset(
            settings = settings,
            timezoneId = "Europe/London",
            allSgvs = sgvs,
            allBoluses = boluses,
            allCarbs = carbs,
            allTempBasals = emptyList(),
            allTempTargets = emptyList(),
            allProfileSwitches = ps,
            allSiteChangesMs = emptyList(),
            allSettingsExportsMs = emptyList(),
            profileTimeline = profileTimeline,
            tddEngine = tddEngine,
            nights = listOf(night)
        )
        val body = BodyModelParams(
            isfTrueMgdlPerU = 42.0,
            csfTrueMgdlPerG = 6.5,
            sgPerMin = 0.002,
            isfPodMgdlPerU = 42.0,
            alphaSite = 1.0,
            driftFourierCoeffs = listOf(4.6, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        )
        return dataset to body
    }

    @Test
    fun `closedLoopSimulator runs full 13_5h rollout deterministically with CRN and responds to policy changes`() {
        val (dataset, body) = syntheticDataset()
        val night = dataset.nights[0]
        val context = ClosedLoopSimulator.prepareNightContext(night, dataset)
        val zeroResiduals = DoubleArray(162) { 0.0 }
        val noManual = ManualCorrectionModel.fit(emptyList())
        val rescue = SyntheticRescuePolicy()

        val p0 = PolicyConfig(name = "P0")
        val run1 = ClosedLoopSimulator.simulateEvening(
            ctx = context,
            bodyParams = body,
            residualTrajectory = zeroResiduals,
            manualCorrModel = noManual,
            rescuePolicy = rescue,
            policy = p0,
            seed = 12345L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            carbErrorSigma = 0.15
        )
        val run2 = ClosedLoopSimulator.simulateEvening(
            ctx = context,
            bodyParams = body,
            residualTrajectory = zeroResiduals,
            manualCorrModel = noManual,
            rescuePolicy = rescue,
            policy = p0,
            seed = 12345L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            carbErrorSigma = 0.15
        )

        // Exact determinism
        assertEquals(163, run1.simCgmMgdl.size)
        assertEquals(run1.metrics.totalInsulinUnits, run2.metrics.totalInsulinUnits, 1e-9)
        assertEquals(run1.metrics.overnightMeanMgdl, run2.metrics.overnightMeanMgdl, 1e-9)
        assertEquals(run1.metrics.smbCount, run2.metrics.smbCount)

        // Physiological boundedness & real insulin delivery
        assertTrue(run1.metrics.totalInsulinUnits in 5.0..40.0, "Unexpected insulin: ${run1.metrics.totalInsulinUnits}")
        assertTrue(run1.metrics.overnightMeanMgdl in 65.0..260.0, "Unexpected mean BG: ${run1.metrics.overnightMeanMgdl}")

        // Counterfactual check: raising basal x1.4 delivers strictly more insulin or lowers overnight mean BG
        val pHighBasal = PolicyConfig(name = "P_HighBasal", baseBasalMultiplier = 1.4)
        val runHigh = ClosedLoopSimulator.simulateEvening(
            ctx = context,
            bodyParams = body,
            residualTrajectory = zeroResiduals,
            manualCorrModel = noManual,
            rescuePolicy = rescue,
            policy = pHighBasal,
            seed = 12345L,
            outerIdx = 0,
            innerIdx = 0,
            nightSlot = 0,
            carbErrorSigma = 0.15
        )
        assertTrue(
            runHigh.metrics.overnightMeanMgdl < run1.metrics.overnightMeanMgdl ||
                runHigh.metrics.totalInsulinUnits > run1.metrics.totalInsulinUnits,
            "Higher basal should either lower overnight mean BG or deliver more insulin"
        )
    }
}
