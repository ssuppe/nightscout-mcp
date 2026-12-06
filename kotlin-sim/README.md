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

## Module Overview

- `app/aaps/plugins/aps/openAPSSMB/DetermineBasalSMB.kt`: Verbatim AAPS 4.0.0 controller decision math (only Metro DI annotations stripped).
- `app/aaps/core/...`: Minimal zero-Android type stubs (`OapsProfile`, `IobTotal`, `MealData`, `RoundUtil`, `ProfileUtil`).
- `sim/Philox32.kt`: Deterministic `Philox4x32-10` counter PRNG keyed by `(seed, scenarioId, nightId, streamId, innerIdx)` for Common Random Numbers (CRN).
- `sim/Phase1Contracts.kt`: Exponential insulin curve (`ICfg`), profile scaling, DynISF weighted-TDD math, causal temp-basal resolver, and `ControllerTwinFacade`.
- `sim/ReplayPipeline.kt`: Causal `ProfileTimeline`, `IsfForCarbsLookup`, `DynIsfSensitivityRatio`, `IobHistoryMath`, `Oref1CobReconstructor`, `CarbExpander`, `SafetyBasalConstraint`, and `GateM1Scorer`.
- `sim/TddAndTimelines.kt`: `O(log N)` 5-part TDD engine, `TempTargetTimeline`, and `SuggestedReasonParser`.
- `sim/AutomationSimulator.kt`: Faithful AAPS `AUTOMATION_EVENTS` JSON parser/evaluator (triggers, built-in action preconditions, 5-minute cooldown, `ActionStopProcessing`, and `SceneLatchState`).
- `sim/GateM1Runner.kt` & `sim/Main.kt`: CLI entrypoint for Gate `−1a` / `−1b` validation.
