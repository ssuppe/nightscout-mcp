# `kotlin-sim` — Standalone AAPS 4.0.0 Closed-Loop Simulator (JVM 21)

Standalone Kotlin/Gradle engine for faithful **AndroidAPS 4.0.0 (`DetermineBasalSMB` + DynISF 2.0 + Oref1 IOB/COB/TDD + Automations)** replay and Monte Carlo counterfactual policy screening. See [../docs/MONTE_CARLO_DESIGN.md](../docs/MONTE_CARLO_DESIGN.md) for the complete mathematical specification and stop-ship gates.

## Build & Test

```bash
cd kotlin-sim
./gradlew test
```

## Phase 1: Gate −1 Controller Twin Fidelity Replay

Evaluate both **Gate −1a** (diagnostic decision isolation, target `≥ 90%`) and **Gate −1b** (authoritative full-chain causal replay with zero peeking at `openaps.suggested`, target `≥ 95%`) against a local Nightscout replay export:

```bash
./gradlew run --args="gate-m1 /path/to/replay.json --out /path/to/report.json --since 2026-01-01T00:00:00Z"
```

## Phase 2: Body Identification & 4-Fold Leave-One-Week-Out Gate 0

Fit the non-circular body model (`ISF_true`, `CSF_true`, `S_G`, circadian drift `h̃(tod)`, exploratory `α_site`, residual-based historical rescue excision, and fitted bedtime manual-correction rule) and run 4-fold Leave-One-Week-Out cross-validation under baseline `P0`:

```bash
./gradlew run --args="gate-0 /path/to/replay.json --biometrics /path/to/biometrics.json --out /path/to/gate0.json --replicates 40"
```

## Phase 3: Two-Stage Counterfactual Policy Tournament & Daytime Check

Run paired CRN policy screening (`Stage A`) or confirmation (`Stage B`) across the Primary 6h-PEM posterior and the rescue-cleaned High-Sensitivity Stress Plant (using night-matched per-draw residual deconvolution `ResidualPairingMode.NIGHT_MATCHED`, dynamic `BolusWizardModel` recomputation, `180m` `eCarbs` plant expansion, and `AwakeTrendAwareRescuePolicy` by default). Optionally attach wearable / Android Health Connect biometrics (`sleepSessions`, `stepIntervals`, `heartRateSamples`) via `--biometrics <path>` or an embedded `"biometrics"` object in the replay JSON so awake/asleep rescue & manual-correction rules and `actualSleep*` scoring use real wearable sleep windows when available (falling back seamlessly to clock heuristics on older nights):

```bash
./gradlew run --args="tournament /path/to/replay.json --biometrics /path/to/biometrics.json --stage A --out /path/to/stage-a.json"
./gradlew run --args="daytime-check /path/to/replay.json --biometrics /path/to/biometrics.json --out /path/to/daytime.json"
```

## Live Forecasts: Generic `ForecastEngine` (`forecast` / `forecast-batch`)

Runs the real AAPS 4.0.0 `DetermineBasalSMB` controller + physiological plant from **any start time over any horizon** (1h, 4h, 8h, 24h; 5-min grid) as a Monte Carlo ensemble. Input is a single JSON `ForecastRequest` (or an array for batch sweeps); output is `ForecastResult` JSON with 5-min `p10/p25/p50/p75/p90` BG bands, IOB/COB/basal/SMB telemetry and summary risk probabilities.

```bash
./gradlew installDist
build/install/kotlin-sim/bin/kotlin-sim forecast request.json --out result.json
cat requests.json | build/install/kotlin-sim/bin/kotlin-sim forecast-batch -   # parallel sweep, one JVM
```

`ForecastRequest` sections (all generic — keep personal calibration in your own private config):
- `profile` — basal / CR / ISF (1 or 24 hourly values), targets, DIA, insulin peak, profile %.
- `controller` — AAPS SMB/UAM/DynISF preferences (`dynIsfAdjustSensitivity`, `maxIobSmb`, `smbMaxMinutes`, …), `profilePercentOverride`, `basalMultiplier`.
- `body` — plant parameters (true ISF/CSF, nonlinear DynISF, residual noise, fast/slow carb kernels, fresh-cannula warm-up depot).
- `history` — recent SGVs, boluses/SMBs, temp basals, carbs/eCarbs, profile switches, temp targets, TDDs, last pod change.
- `scenario` — planned meals (`fast` / `mixed` / `slow` / `two_wave`), boluses, walks/runs, pod changes, temp targets, profile switches, SMB-disable windows.
- `nDraws`, `seed` (deterministic), `horizonMinutes`, `returnSampleTrajectories`.

## Module Overview

- `app/aaps/plugins/aps/openAPSSMB/DetermineBasalSMB.kt`: Verbatim AAPS 4.0.0 controller decision math (only Metro DI annotations stripped).
- `app/aaps/core/...`: Minimal zero-Android type stubs (`OapsProfile`, `IobTotal`, `MealData`, `RoundUtil`, `ProfileUtil`).
- `sim/Philox32.kt`: Deterministic `Philox4x32-10` counter PRNG keyed by `(seed, scenarioId, nightId, streamId, innerIdx)` for Common Random Numbers (CRN).
- `sim/Phase1Contracts.kt`: Exponential insulin curve (`ICfg`), profile scaling, DynISF weighted-TDD math, causal temp-basal resolver, and `ControllerTwinFacade`.
- `sim/ReplayPipeline.kt`: Causal `ProfileTimeline`, `IsfForCarbsLookup`, `DynIsfSensitivityRatio`, `IobHistoryMath`, `Oref1CobReconstructor`, `CarbExpander`, `SafetyBasalConstraint`, and `GateM1Scorer`.
- `sim/TddAndTimelines.kt`: `O(log N)` 5-part TDD engine, `TempTargetTimeline`, and `SuggestedReasonParser`.
- `sim/AutomationSimulator.kt`: Faithful AAPS `AUTOMATION_EVENTS` JSON parser/evaluator (triggers incl. `TriggerPodChange`, built-in action preconditions, 5-minute cooldown, `ActionStopProcessing`, and `SceneLatchState`).
- `sim/BiometricsDataSource.kt`: Optional wearable / Android Health Connect biometrics data source (`BiometricsTimeline`, `BiometricsLoader`, `SleepSessionRecord`, `StepIntervalRecord`, `HeartRateSample`) loaded from `--biometrics <json>` or embedded `"biometrics"` in replay JSON, aligning sleep masks, 5m steps, and watch HR onto each `NightRecord` for ground-truth awake/asleep rescue & manual-correction gating and `actualSleep*` scoring.
- `sim/NightDataset.kt`: 28-night (`18:00 -> 07:30`) dataset builder, `bolusCalculatorResult` parser & meal/bolus pairing, treatment classifier, optional biometrics alignment, and clinical endpoint calculator (`L1`, `L2`, `TITR`, `actualSleepTitrPct`, half-hourly AGP).
- `sim/BodyIdentifier.kt`: Two-pass 6h trajectory PEM + Bayesian Ridge body identification (`ISF_ref(G)`, `CSF_fast`, `CSF_slow`, `S_G`, `α_site`, periodic Fourier drift), residual-based rescue excision on both Primary and Stress plants, and per-draw residual re-deconvolution (`deconvolveResidualsForParams`).
- `sim/UserBehaviorModel.kt`: Regularized logistic + ridge OLS bedtime manual-correction model, AAPS 4.0.0 `BolusWizardModel` (`#2561` unscaled IOB + counterfactual active profile `%` CR/COB/basalIOB recomputation), nocturnal `< 4.2 mmol/L` `SyntheticRescuePolicy`, and `AwakeTrendAwareRescuePolicy` (`07:00–23:30` preemptive `BG < 7.5 mmol/L && delta5m <= -0.9 mmol/L && netIob > 4.5 U` fast-carb rescue).
- `sim/ClosedLoopSimulator.kt`: Full 13.5h closed-loop evening rollout engine with causally truncated pre-18:00 history, `SafetyPlugin.floorTo(0.05)` temp-basal quantization, 15m-chunked `eCarbs` plant absorption, dynamic 5-part TDD, `+10s` off-tick Temp Target re-runs, and `PolicyConfig` counterfactual hooks.
- `sim/TournamentRunner.kt`: Two-stage paired cluster-bootstrap + Holm-Bonferroni policy tournament (`ResidualPairingMode.NIGHT_MATCHED` default, `CROSS_NIGHT_SHUFFLE` opt-in stress flag) and `DaytimeCheckRunner`.
- `sim/GateM1Runner.kt`, `sim/Gate0Runner.kt` & `sim/Main.kt`: CLI entrypoints for Gate `−1a` / `−1b`, 4-fold Gate `0`, `tournament`, and `daytime-check`.

## P0 Counterfactual Fidelity Upgrades (Implemented) & P1 Sunday Backlog

- **Implemented (`P0.1` – `P0.3`):**
  - **P0.1:** Night-matched per-draw residual deconvolution (`ResidualPairingMode.NIGHT_MATCHED` default in `TournamentRunner` and `DaytimeCheckRunner`) + unified unlogged hypo-rescue excision in `BodyIdentifier.fitStressPlantAt`.
  - **P0.2:** 15-minute `CarbExpander` expansion of extended `eCarbs` (`180m`) inside the physiological plant (`ClosedLoopSimulator.simulateEvening`), `SafetyPlugin.floorTo(0.05)` enacted temp-basal rounding, and strict causal truncation of straddling pre-`18:00` temp basals (`prepareNightContext`).
  - **P0.3:** Dynamic `BolusWizardModel` parsing Nightscout `bolusCalculatorResult` records (capturing `125%` profile CR shrinkage, `otherCOB` double-counting, negative `basalIOB` refunds, and causal backdated carb logging) + `AwakeTrendAwareRescuePolicy` (`07:00–23:30` awake trend rescue vs `23:30–07:00` sleep alarm latency).
- **Next Up (`P1` Sunday Engineering Backlog):**
  - **P1.1:** Two-regime biometric exercise plant driven by `health_connect.db` 5m steps + 1m wearable HR (multiplicative `Activity × active IOB` acute acceleration + GLUT4 uptake + high-HR hepatic glycogenolysis, plus daily HR-reserve `6–16h` overnight glycogen sensitivity curve).
  - **P1.2:** Native AAPS 4.0 Scene engine (`ActionRunScene` including the `isValid() == scene.isEnabled` rule-disabling safety catch, `SceneEndAction.ChainScene`, `TriggerTempTargetValue` / `TriggerHeartRate` / `TriggerStepsCount`) + Android Doze next-CGM-tick profile-revert latency and Omnipod BLE `CommandLoadProfile` temp-basal reset.
  - **P1.3:** Exogenous-bolus / instrumental-variable ISF anchor (mitigating closed-loop endogeneity attenuation) + mass-conserving 2-compartment `[0..+4h]` cannula warm-up depot replacing scalar `α_site`.
