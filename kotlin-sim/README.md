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
./gradlew run --args="gate-0 /path/to/replay.json --out /path/to/gate0.json --replicates 40"
```

## Module Overview

- `app/aaps/plugins/aps/openAPSSMB/DetermineBasalSMB.kt`: Verbatim AAPS 4.0.0 controller decision math (only Metro DI annotations stripped).
- `app/aaps/core/...`: Minimal zero-Android type stubs (`OapsProfile`, `IobTotal`, `MealData`, `RoundUtil`, `ProfileUtil`).
- `sim/Philox32.kt`: Deterministic `Philox4x32-10` counter PRNG keyed by `(seed, scenarioId, nightId, streamId, innerIdx)` for Common Random Numbers (CRN).
- `sim/Phase1Contracts.kt`: Exponential insulin curve (`ICfg`), profile scaling, DynISF weighted-TDD math, causal temp-basal resolver, and `ControllerTwinFacade`.
- `sim/ReplayPipeline.kt`: Causal `ProfileTimeline`, `IsfForCarbsLookup`, `DynIsfSensitivityRatio`, `IobHistoryMath`, `Oref1CobReconstructor`, `CarbExpander`, `SafetyBasalConstraint`, and `GateM1Scorer`.
- `sim/TddAndTimelines.kt`: `O(log N)` 5-part TDD engine, `TempTargetTimeline`, and `SuggestedReasonParser`.
- `sim/AutomationSimulator.kt`: Faithful AAPS `AUTOMATION_EVENTS` JSON parser/evaluator (triggers incl. `TriggerPodChange`, built-in action preconditions, 5-minute cooldown, `ActionStopProcessing`, and `SceneLatchState`).
- `sim/NightDataset.kt`: 28-night (`18:00 -> 07:30`) dataset builder, treatment classifier, and clinical endpoint calculator (`L1`, `L2`, `TITR`, half-hourly AGP).
- `sim/BodyIdentifier.kt`: Two-pass Bayesian Ridge / MAP body identification (`ISF_true`, `CSF_true`, `S_G`, `α_site`, periodic Fourier drift), residual-based rescue excision, and correlated Laplace posterior sampling.
- `sim/UserBehaviorModel.kt`: Regularized logistic + ridge OLS bedtime manual-correction model and simulated-CGM `< 3.5 mmol/L` synthetic hypo rescue policy.
- `sim/ClosedLoopSimulator.kt`: Full 13.5h closed-loop evening rollout engine with frozen pre-18:00 history, dynamic 5-part TDD, `+10s` off-tick Temp Target re-runs, and `PolicyConfig` counterfactual hooks.
- `sim/GateM1Runner.kt`, `sim/Gate0Runner.kt` & `sim/Main.kt`: CLI entrypoints for Gate `−1a` / `−1b` and 4-fold Gate `0` validation.
