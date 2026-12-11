# Closed-Loop T1D Monte Carlo Simulator — Specification v2.3

**Status:** Locked Consensus v2.3 (Verified Against AndroidAPS 4.0.0 `OpenAPSSMBPlugin`, `DetermineBasalSMB`, `BolusWizard`, & `SafetyPlugin`; v2.3 implements P0 counterfactual deconvolution, `eCarbs` plant expansion, `floorTo(0.05)` temp-basal quantization, dynamic `BolusWizardModel`, and `AwakeTrendAwareRescuePolicy`, and records the P1 biometric/scene backlog — see §5–§7)  
**Target Stack:** Standalone **Kotlin/JVM 21** simulation engine (`kotlin-sim/`) invoked as a batch subprocess by `nightscout-mcp` (`run_monte_carlo`), outputting declarative Apache ECharts specs.  
**Role of Simulator:** **Safety filter (`P(harm)`) & ranking screen**, not a precision oracle—used to rule out unsafe closed-loop parameter combinations before a 2–3 week real-world n-of-1 confirmation trial.

> **Medical Disclaimer:** For educational and self-reflection research only. Not a medical device and does not provide medical advice. Always review pump/loop adjustments with a qualified clinician.

---

## Part 1: Executive Mental Model (v2.1)

### 1. Don't Wait on a Simulator for Obvious Structural Safety Fixes
Before running simulations, deterministic bugs or obvious single-event guardrails visible directly in loop logs stand on their own:
- **Aggressive Profile-Percentage Overrides Under Dynamic ISF:** In AndroidAPS (`OpenAPSSMBPlugin.kt`), `profilePercentage` multiplies `dynIsfResult.tdd`. A `200%` override doubles scheduled basal **and** cuts Dynamic ISF roughly in half while inflating rolling `TDD_4h` / `TDD_24h`. Gating high-percentage overrides by time-of-day and active IOB is a direct code-level safety improvement.
- **Sparse Event Regimes (e.g., Occasional Exercise Days):** When only a handful of historical exercise nights exist (`n < 5`), no statistical fit can tightly identify the exercise effect. Native AAPS 4.0 `Enable Scene → Run Scene → Disable Scene` automation latches allow safe real-world n-of-1 testing while the simulator stress-tests candidate robustness across sensitivity sweeps.

### 2. What the Simulator *Is* For (and How v2.1 Keeps It Honest)
The simulator screens **closed-loop trade-offs** where intuition fails because changing one parameter alters downstream controller behavior: evening basal ramps (`P3`), nocturnal SMB/IOB caps (`P4`), and disabling unclamped `sensitivityRatio` basal scaling (`P5`, where `dynisf_adjust_sensitivity` multiplies scheduled basal by `tddRatio / carbsRatio`).

To prevent overconfident or biased numbers, v2.1 enforces **four design pillars**:
1. **Exact Kotlin Controller Twin + Two-Stage Fidelity Gate (`Gate −1a` & `−1b`):** Executes the actual Kotlin `DetermineBasalSMB` + `DynISF` (`insulinDivisor = 55` when `peak > 65m`, 5-part weighted TDD, 3-branch `future_sens`, and `+10s` off-tick re-evaluations on `TempTargetChange`) on OpenJDK 21, requiring **≥95% step-by-step agreement** (`Gate −1b`) with deduplicated `devicestatus` decisions before any counterfactual run.
2. **Non-Circular Personal Body Model:** Identifies steady-state `(ISF_true, CSF_true, S_G, h̃(tod))` primarily from rescue-free `01:00–06:00` fasting windows across distinct historical profile regimes (plus an exploratory `0–3h` post-site-change factor `α_site`), including **Glucose Effectiveness ($S_G$)** so 13.5-hour trajectories remain bounded.
3. **Count Variability Once (No Phantom Rebound Highs):** Excises unlogged historical hypo-rescue spikes out of the 28-night residual disturbance bank, replays intact `18:00–07:30` evenings so meal tails and dawn timing stay coupled, and triggers synthetic rescue carbs strictly on **simulated CGM** after a realistic nocturnal wake-up delay.
4. **Honest Uncertainty (`28` Nights ≠ `10,000` Nights):** Validates out-of-sample fit via **4-Fold Leave-One-Week-Out CV (`Gate 0`)** and separates outer epistemic uncertainty (`B = 150` night-block + parameter posterior draws) from inner aleatoric fuzziness (`M = 25` counter-based PRNG draws for carb-counting error and wake-up latency).

---

## Part 2: Engineering & Statistical Specification

### 1. Architecture & Execution Pipeline

```mermaid
flowchart LR
    subgraph GATE_M1["Phase 1: Kotlin Controller Twin (OpenJDK 21)"]
        AAPS["Pinned Kotlin Logic (DetermineBasalSMB + DynISF + Automations)"]
        G1A["Gate -1a: Replay Logged devicestatus Inputs (>=90% diagnostic)"]
        G1B["Gate -1b: Reconstruct IOB/COB/TDD/Deltas from Raw NS (>=95% match)"]
        AAPS --> G1A --> G1B
    end

    subgraph FIT["Phase 2: Personal Body Identification (28 Nights)"]
        CLEAN["Excise Rescue Spikes + Tag 0-3h Site Windows"]
        BAYES["Regularized / Bayesian Fit: ISF, CSF, S_G, Hepatic Curve + Site Factor"]
        G0["Gate 0: 4-Fold Leave-One-Week-Out CV (CGM + Insulin + SMB Counts)"]
        CLEAN --> BAYES --> G0
    end

    subgraph SIM["Phase 3: Two-Level Tournament (Safety Filter)"]
        OUTER["Outer Loop (B=150): Bootstrap 28 Intact Evenings + Posterior Draws"]
        INNER["Inner Loop (M=25): Counter-PRNG Carb & Wake-Latency Draws"]
        OUTER --> INNER --> REPORT["ECharts Risk-Reward Frontier + Non-Inferiority Table"]
    end

    G1B --> CLEAN
    G0 --> OUTER
```

---

### 2. Phase 1 — Exact Kotlin Controller Twin & Gate −1 (`−1a` / `−1b`)

- **Runtime:** Standalone Gradle/Kotlin JVM 21 CLI (`kotlin-sim/`) packaging pure AAPS calculation classes (`DetermineBasalSMB`, `GlucoseStatusCalculatorSMB`, `IobCob` exponential insulin curves, `DynISF` TDD/ratio logic, and stateless Automation trigger evaluation) while stubbing only `ProfileUtil` and `FabricPrivacy` (no Android/Room/UI runtime).
- **Exact `OpenAPSSMBPlugin` + `DetermineBasalSMB` Fidelity:**
  - `insulinDivisor = 55` when insulin `peak > 65 min` (rapid-acting), `65` when `50 < peak ≤ 65` (ultra-rapid), `75` when `peak ≤ 50` (Lyumjev-class).
  - Weighted TDD (`OpenAPSSMBPlugin.kt`), updated dynamically inside counterfactual runs as simulated insulin is delivered:
    $$\text{TDD}_{\text{eff}} = \Big(0.33 \cdot 3(1.4\,\text{TDD}_{4\text{h}} + 0.6\,\text{TDD}_{8\to 4\text{h}}) + 0.34\,\text{TDD}_{7\text{d}} + 0.33\,\text{TDD}_{1\text{d}}\Big) \cdot \frac{\text{DynISFAdjust}}{100} \cdot \text{profilePct}$$
  - Separate `variableSensitivity` (prediction curves) and 3-branch `future_sens` (`DetermineBasalSMB.kt`, dosing `insulinReq`).
  - Unclamped `autosensResult.ratio = tddRatio / carbsRatio` multiplying `basal` when `dynisf_adjust_sensitivity == true` (vs. `1.0` when `false`, or clamped on Temp Target branches per `high_temptarget_raises_sensitivity`).
  - Pump bolus/basal quantization (`0.05 U` SMB increments and `SafetyPlugin.floorTo(rate, 0.05)` enacted temp-basal flooring) and SMB interval gating (`smbinterval` with `#5362` `6 s` tolerance).
- **Event-Driven Cadence & `deliverAt` Deduplication:**
  - Nightscout `devicestatus` frequently contains duplicate uploader heartbeats sharing the same `openaps.suggested.deliverAt` (or `timestamp`). All Gate `−1` evaluations **must deduplicate `devicestatus` by `deliverAt || timestamp` first**.
  - Consistent with `LoopPlugin.kt`, the simulator evaluates on each CGM tick (~5 min) **and** schedules an off-tick evaluation (`+10s`) upon **`TempTargetChange`**.
- **Split Fidelity Gates:**
  - **Gate −1a (Diagnostic Decision Check):** Reconstructs `iob_data` while feeding `devicestatus`-logged `COB`, `sensitivityRatio`, `currenttemp`, and `reason`-parsed metrics (`ISF`, `Dev`, `BGI`) into `DetermineBasalSMB` $\rightarrow$ diagnostic target **$\ge 90\%$** (or replay exported local `APSResult` vectors if available).
  - **Gate −1b (Authoritative Full-Chain Gate):** Reconstructs `IOB` arrays (including `iobWithZeroTemp`), `COB`/deviations (`IobCobCalculator`), `delta`/`shortAvgDelta`/`longAvgDelta`, all 5 TDD windows, and Automation state strictly from raw `entries` + `treatments` $\rightarrow$ requires **$\ge 95\%$** match on deduplicated `deliverAt` runs (`±0.05 U/h` rate, `±0.05 U` SMB).
  - **Score decisions, not deliveries:** Both gates compare the twin against `openaps.suggested` (what the controller decided), **not** `enacted`, so pump-communication failures are not counted as twin errors. The plant and IOB/TDD reconstruction always use insulin actually **delivered** (`treatments`).

---

### 3. Phase 2 — Non-Circular Body Model & Rescue-Cleaned Residuals (`28` Nights)

Using a rolling **28-night window (4 full Mon–Sun weeks, `18:00 → 07:30`)**:

1. **State Equation (GEZI Glucose Effectiveness $S_G$, Merged Intercept, & Exploratory Site Factor $\alpha_{\text{site}}$):**
   $$\Delta G_t = -S_G\,G_t\,\Delta t - \text{ISF}_{\text{true}} \cdot a_{\text{ins}}^{\text{eff}}(t)\,\Delta t + \text{CSF}_{\text{true}} \cdot a_{\text{carb}}(t)\,\Delta t + \tilde{h}(\text{tod}_t)\,\Delta t + e_k(t)$$
   where the unidentifiable constant $S_G G_b$ is absorbed directly into the periodic drift curve $\tilde{h}(\text{tod}_t)$, and insulin delivered during `[0, 3h]` after a `Site Change` is scaled by $\alpha_{\text{site}}(\tau)$ *(reported as exploratory / low-confidence when `n < 10` site changes)*.
2. **Clean Identification Strategy & Prior-vs-Posterior Transparency:**
   - **Primary anchor for `(ISF_true, S_G, h̃(tod))`:** Rescue-free `01:00–06:00` fasting stretches across historical profile regimes, using a **weakly informative T1D GEZI (glucose effectiveness at zero insulin) prior** ($S_G \sim \text{HalfNormal}(\sigma = 0.008)\text{ min}^{-1}$ rather than tight IVGTT priors that conflate endogenous insulin). Report **prior vs. posterior** side-by-side and flag weak identifiability explicitly.
   - **Down-weight daytime `COB == 0` corrections** when unlogged rescue carbs are suspected.
   - **Excise historical rescue spikes (residual-based detection):** Detect rescues on the **model residual**, not raw CGM — a positive residual impulse (rise unexplained after insulin, including loop suspension, and declared carbs are accounted for) starting within `~30 min` of a nadir `< 4.2 mmol/L` with `0g` logged. A raw-CGM rule (e.g., `> +2.5 mmol/L within 60m`) also fires on loop-suspension rebounds, which the insulin term already explains. Subtract the fitted rescue impulse so $e_k(t)$ reflects physiological drift rather than historical rescue juice.
3. **Single-Counted Variability, Night-Matched Deconvolution & Sensitivity Sweeps:**
   - **Night-Matched Per-Draw Deconvolution (`ResidualPairingMode.NIGHT_MATCHED`, P0.1 default):** Pair Night $n$'s intact `18:00–07:30` initial context, meals, and boluses with Night $n$'s *own* rescue-cleaned residual $e_n^{(b)}(t)$ re-deconvolved under each outer posterior parameter draw $\theta^{(b)}$ (`BodyIdentifier.deconvolveResidualsForParams`). Both Primary (`fitPem`) and High-Sensitivity Stress (`fitStressPlantAt`) plants apply identical residual-based unlogged hypo-rescue excision before computing `cleanedResidualsByNight`. Cross-night residual shuffling (`CROSS_NIGHT_SHUFFLE`) is retained only as an explicit opt-in out-of-sample stress mode.
   - **Awake Trend-Aware + Nocturnal Alarm Hypo Rescue (`AwakeTrendAwareRescuePolicy`, P0.3):** During awake hours (`07:00–23:30 Europe/London`), triggers a preemptive `15g` fast-carb rescue (`2–5 min` latency, delivered on the next 5m step) when `BG < 7.5 mmol/L && delta5m <= -0.9 mmol/L && netIOB > 4.5 U` (modeling real-world `7.33 mmol/L DoubleDown` liquid-carb intervention), with prompt awake fallback below `4.2 mmol/L`. During sleep (`23:30–07:00`), delegates strictly to nocturnal xDrip `< 4.2 mmol/L` alarm rescue with `{10, 20, 30} min` wake-up latency (`25%` logged, `20% / 50%` starved-overeat `30g`).
   - **Per-Meal Random Carb Error:** Perturb declared evening carb input across $\sigma_{\text{carb}} \in \{10\%, 15\%, 20\%, 30\%\}$ (zero mean bias, coupled across controller `CarbExpander` chunks and `BolusWizardModel` carb inputs).
   - **Post-Exercise Sensitivity Sweep:** Stress-test nocturnal policies across a plant multiplier $\text{ISF}_{\text{true}} \times k$, $k \in \{1.0, 1.15, 1.30\}$ (i.e., **larger glucose drop per unit** = more sensitive), applied `00:00–07:30`, rather than overfitting tiny exercise subsamples.
   - **Plant Insulin Action Curve:** Default to the AAPS exponential curve with the configured insulin (`peak 75 min`, `DIA 9h`), with a sensitivity check at `peak 60` and `peak 90 min`. The controller always keeps its configured curve.
4. **Simulation Boundary Conditions (What the Plant vs. Controller See):**
   - **Carbs & `180m` `eCarbs` Expansion (P0.2):** Both the **plant** and the **controller** expand extended carbs (`durationMs > 0`, e.g., `180m` fat/protein `eCarbs`) into 15-minute integer chunks via `CarbExpander.expand` (`AppRepository.expandCarbs`), preventing instantaneous $t=0$ plant dumps. The plant receives exact historical grams plus Night $n$'s deconvolved residual $e_n^{(b)}(t)$; only the controller's declared carbs (and paired `BolusWizardModel` carb input) are perturbed by $\sigma_{\text{carb}}$.
   - **Pre-18:00 history is causally frozen (P0.2):** All insulin/carb history before `18:00` (`≥ 8–10h` back for IOB, `24h` for `TDD_1d`/`TDD_24h` & `IsfForCarbs`, `7d` for `TDD_7d`) is frozen at `startMs`, and any temp basal straddling `18:00` has `storedDurationMs` strictly truncated to `startMs - tb.startMs` (`enactedDurationMinAtStart = null`) so zero post-`18:00` historical cancellation timestamps leak into initial state.
5. **User-Behaviour Model (Manual Actions — Required for Honest `P0` & Counterfactual Calibration):**
   - **Dynamic Bolus Wizard Re-Evaluation (`BolusWizardModel`, P0.3):** Parses Nightscout `bolusCalculatorResult` treatments (auto-detecting AAPS 4.0.0 `#2561` unscaled IOB vs legacy pre-4.0 scaled IOB for zero-drift historical replay) and dynamically recomputes wizard meal/COB boluses from counterfactual active profile `ic` (capturing `125%` profile CR shrinkage `CR / 1.25`), simulated `BG` & 15m `shortAvgDelta`, `IsfForCarbs`, simulated prior `otherCOB`, live `bolusIOB` + `basalIOB` (including negative `basalIOB` refunds), `percentageCorrection`, and causal backdated carb logging (`mealStep < wizardStep`). Non-wizard meal boluses fall back gracefully to historical `mealBoluses`.
   - **Non-meal manual correction boluses:** **Not replayed verbatim** (a historical `10 U` bedtime correction replayed onto a simulated `6.0 mmol/L` night is unphysical). Replaced by a **fitted correction rule** estimated from the 28 nights — e.g., *after 21:00, correct with `dose = f(CGM − target, IOB)` when `CGM > X` and `IOB < Y`* — with `(X, Y, dose scale)` fit by logistic/regression on historical manual corrections, and swept (`fitted / 0.5× frequency / off`) as a sensitivity analysis. Essential because bedtime stacking is exactly what `P4` targets.
   - **Manual (non-automation) Temp Targets / Profile Switches:** Replayed as historical events at historical times (default) or dropped; the chosen option is recorded in every run's metadata.
   - **Rescue carbs:** Generated only by the synthetic rescue model (historical rescues are excised).
6. **Gate 0 — 4-Fold Leave-One-Week-Out Cross-Validation:**
   - Fit `(ISF_true, CSF_true, S_G, h̃, α_site, correction rule)` on 3 weeks and predict the held-out 4th week under baseline `P0` across all 4 folds.
   - **Metrics:** held-out **total insulin delivered (`18:00–07:30`)**, **SMB count**, **Automation trigger counts**, **half-hourly AGP median/IQR**, **nadir timing**, **overnight mean CGM**, and **L1 night rate**.
   - **Pass rule:** For each metric, the observed held-out weekly value must fall inside the simulated **10–90% predictive interval in ≥ 3 of 4 folds**; pooled night-level coverage of the 80% interval should be `~70–90%`.
   - **Fail path:** If any metric fails, **stop — do not run the Phase 3 tournament.** Report which metric(s) missed and in which direction (e.g., sim under-predicts insulin), revise the plant/behaviour model, and re-run Gate 0.

---

### 4. Clinical Endpoints, Two-Level Uncertainty & Policy Templates

#### Primary & Safety Endpoints (`00:00–07:30` Sleep Window)
- **Hard Safety Constraint (Level 2 Hypo, $\ge 15\text{ consecutive min} < 3.0\text{ mmol/L}$):** Non-inferiority rule — **90% upper credible bound of $\Delta \text{L2 rate} \le +1.0\text{ percentage point}$** vs. baseline `P0`.
- **Secondary Safety Metric (Level 1 Hypo, $\ge 15\text{ consecutive min} < 3.9\text{ mmol/L}$):** Target median rate **$\le 5\%$ of nights**, reporting **$P(\text{L1 harm}) = \Pr_{\text{outer}}(\text{L1}_{\text{policy}} > \text{L1}_{\text{ref}})$**.
- **Primary Efficacy Objective:** **Overnight Time in Tight Range (`3.9–7.8 mmol/L`, TITR %)** *(prevents rewarding policies that camp dangerously close to `3.9`)*.
- **Secondary Readouts:** `% Time in 5.0–6.0 mmol/L`, `07:00` Wake-Up BG `[P10, P50, P90]`, and Overnight CV%.

#### Two-Level Uncertainty Loop + Counter PRNG
- **Counter-Based PRNG:** Stateless hash PRNG `u = philox32(masterSeed, outerIdx, innerIdx, nightSlotIdx, stepIdx, channelId)` — adding or removing a rescue event on Step 48 under Policy A **never** shifts random draws on Step 49 under Policy B.
  - **`innerIdx` is mandatory** (without it all `M` inner draws are identical). **Policy ID must never be part of the key** (that is what makes draws common across policies).
  - **Required unit tests:** (a) same key ⇒ same draw across different policies; (b) different `innerIdx` ⇒ different draws; (c) inserting an extra draw on one `(step, channel)` changes no other draw.
- **Outer Loop ($B = 150$ epistemic draws):** Resamples 28 nights with replacement + draws `(ISF_true, CSF_true, S_G, α_site)` from the Phase 2 posterior.
- **Inner Loop ($M = 25$ aleatoric draws):** Randomizes per-meal carb error and nocturnal wake-up latency (~10× faster compute while preserving outer epistemic interval accuracy).

#### Standard Candidate Policy Families (`P0` – `P6`)

| Family | Policy Mechanism | Evaluation Role |
| :--- | :--- | :--- |
| **`P0`** | **Current Baseline Profile + Active Automations** | Calibration & reference anchor |
| **`P1`** | **Post-Site-Change Override Guardrail** *(time-of-day & IOB gate)* | Clinical/code safety guardrail *(sim effect tagged low-confidence when `n < 10`)* |
| **`P2`** | **Exercise-Night Sleep Scene** *(gentle `%` reduction + raised Temp Target)* | N-of-1 real-world latch *(stress-tested across `0 / +15% / +30%` ISF sweep)* |
| **`P3`** | **Evening Basal Ramp Sweep** *(`18:00–00:00` schedule grid)* | Screens for delayed `03:00–05:00` L1/L2 hypo risk |
| **`P4`** | **Nocturnal SMB / IOB Guardrail** *(`P4a`: after `23:00`, SMB-disabling high Temp Target when `BG ≤ 9.0` & `IOB ≥ 2.5 U`; `P4b`: IOB-triggered (`IOB ≥ 6–8 U`) SMB-disabling Temp Target — **not** a time-of-day `max_iob` change, which Automations likely cannot set; see §5)* | Directly targets late-night bolus stacking *(deployability contingent on `allowSMB_with_high_temptarget = false`)* |
| **`P5`** | **`dynisf_adjust_sensitivity = false` + Base Basal Multiplier Sweep (`×1.0 / ×1.1 / ×1.2`)** | Eliminates rolling TDD / unlogged-carb basal swings |
| **`P6`** | **Best Safe Combination** *(top non-inferior `P4`/`P5` + mildest needed `P3`)* | Candidate for 2–3 week real-world n-of-1 confirmation trial |

---

### 5. Phase 1 Verifications (All Resolved Against Source & Telemetry)

Each assumption was verified against the pinned AAPS source and empirically against Nightscout / preferences metadata:

| # | Question | Verified Resolution | Source / Empirical Evidence |
| :--- | :--- | :--- | :--- |
| V1 | **Automation evaluation cadence** | **Verified:** `AutomationRuntime.processActions()` runs after every finished calculation (`EventAutosensCalculationFinished`, post-BG and post-DB recalculation) plus a `150 s` background timer (stalls in deep sleep), with a **5-minute per-rule cooldown** (`lastRun <= now - 5 min`). | `AutomationRuntime.kt:365-375,417-420`, `PrepareGraphDataRunner.kt:717`, `AutomationEventObject.kt:169-170`; empirically Automation TT/PS events fire `~10 s` after SGV. |
| V2 | **Can an Automation change `max_iob` or toggle SMB?** | **Verified:** No action writes `max_iob`, **but `ActionSMBChange` (`BooleanKey.ApsUseSmb`) and `SceneAction.SmbToggle` exist**, taking effect on the next BG tick (`OpenAPSSMBPlugin.kt:297`). `P4b` can use `ActionSMBChange(false)` directly or a high Temp Target. | `ActionSMBChange.kt:35-38`, `SceneAction.kt:35`, `OpenAPSSMBPlugin.kt:297,526-529`. |
| V3 | **`enableSMB_with_high_temptarget` setting** | **Verified:** `enableSMB_with_high_temptarget = false` (and `enableSMB_with_temptarget = false`, `high_temptarget_raises_sensitivity = false`). High Temp Targets disable SMBs as expected. | Decrypted AAPS preferences (`enableSMB_with_high_temptarget: "false"`). |
| V4 | **Does a Profile Switch trigger an immediate loop re-run?** | **Verified No:** `EffectiveProfileSwitch` recalculates IOB/COB and calls `PostCalculationRunner.invokeLoop()`, which returns early when `bg.timestamp <= loop.lastBgTriggeredRun` (re-running `AutomationRuntime` only). Only `TempTargetChange` fires an off-tick `+10 s` loop run (`LoopPlugin.kt:209-221`). | `PostCalculationRunner.kt:109-121`, `LoopPlugin.kt:209-221`; empirically confirmed on standalone `Profile Switch` (`125%`) waiting `290 s` for next BG tick while `TT` changes re-ran in `11–21 s`. |
| V5 | **Gate −1a local `APSResult` export availability** | **Verified Unavailable:** `exportApsResult()` in `ImportExportPrefsImpl.kt:863-925` has no live callers (deleted in `12cc413db5`), and preferences backups omit the Room `APSResult` table. Keep **Gate −1a at `≥ 90%` diagnostic** and **Gate −1b at `≥ 95%` authoritative**. | `ImportExportPrefsImpl.kt:863-925`, `ReplayApsResultsTest.kt:775-798`, backup schema check. |
| V6 | **Scene latch & `ActionRunScene.isValid()` semantics** | **Verified (with AAPS 4.0 rule-disable caveat):** In `ActionRunScene.kt:87-90`, `isValid()` returns `scene.isEnabled`. If an automation fires `ActionRunScene` on a disabled scene, `AutomationRuntime.kt:624-633` permanently disables the automation rule itself (`event.isEnabled = false`)! Production AAPS 4.0 setups must keep scenes enabled and chain daytime-to-sleep transitions via `SceneEndAction.ChainScene` (`SceneAutomationApiImpl.kt:108-122`). | `ActionRunScene.kt:87-90`, `AutomationRuntime.kt:624-633`, `SceneAutomationApiImpl.kt:108-122`. |

---

### 6. CLI Runners & Two-Stage Tournament Execution (`kotlin-sim`)

All validation gates and counterfactual tournaments are implemented as deterministic CLI subcommands inside `kotlin-sim/`:

- **`gate-m1 <replay.json> [--out report.json] [--since ISO-8601]`** — Executes Gate −1a (diagnostic replay) and Gate −1b (full causal chain replay).
- **`gate-0 <replay.json> [--out report.json] [--replicates M]`** — Executes 4-fold Leave-One-Week-Out predictive calibration and `CenterAccuracyReport` checks over the 6h trajectory PEM fit.
- **`tournament <replay.json> [--stage A|B] [--outer-primary B] [--outer-stress Bs] [--inner M] [--threads 1..3] [--seed S] [--out report.json]`** — Runs two-stage CRN policy screening (`Stage A`) and fresh-seed confirmation (`Stage B`) across Primary and rebalanced High-Sensitivity Dual-Plant stress checks, Holm-Bonferroni family-wise adjustment, pure-sleep `00:00–05:30` isolation, and post-exercise `1.0× / 1.15× / 1.30×` sleep ISF sweeps.
- **`daytime-check <replay.json> [--out report.json]`** — Runs paired daytime (`06:00 → 19:30`, scoring `08:00 → 18:00`) counterfactual checks to verify overnight changes do not degrade daytime control.

---

### 7. Sunday `P1` / `P2` Structural Upgrade Backlog

With `P0.1`–`P0.3` complete, the next simulator fidelity tier (`P1` / `P2`) targets physiological exercise coupling, Android Doze/BLE runtime latency, and closed-loop ISF identifiability:

1. **`P1.1` — Two-Regime Biometric Exercise Plant (`health_connect.db` 5m Steps + 1m wearable HR):**
   - *Acute Regime (`0–60m`):* Multiplicative active-IOB washout & GLUT4 amplification $(1 + c_I A_t) I_{\text{eff},t}$ (capturing `-3.33 mmol/L / 15m` high-IOB walk plunges at `~88 bpm` + `14 U` IOB) + insulin-independent AMPK uptake $-c_G A_t G_t$ + high-HR (`>130 bpm`) sympathetic hepatic glycogenolysis $+c_{\text{hep}}\max(0, \text{HRR}_t - \theta)$ during fasted sprints.
   - *Delayed Regime (`6–16h`, `H3`):* Smooth overnight muscle glycogen replenishment sensitivity curve driven by daily cardiovascular HR-reserve load $\mathcal{E}_d$ rather than uniform all-night `{1.15×, 1.30×}` sweeps.
2. **`P1.2` — Native AAPS 4.0 Scene Engine + Android Doze / Omnipod BLE Profile-Revert Lag:**
   - Support `TriggerTempTargetValue`, `TriggerHeartRate`, `TriggerStepsCount`, `TriggerSceneActive`, `ActionRunScene` (including the `isValid()` rule-disable check), and `SceneEndAction.ChainScene` (`Ran today` → `Post-Run Sleep 90%`).
   - Model `ProfileSwitchScheduler` coroutine freeze under Android Doze (`0–5 min` expiry linger until next CGM tick) and Omnipod BLE `CommandLoadProfile` cancellation of active temp basals on profile switch start/revert.
3. **`P1.3` — Instrumental-Variable / Exogenous-Bolus ISF Anchor + Mass-Conserving `H2` Cannula Depot:**
   - Anchor `ISF_ref` identification on exogenous meal/correction boluses & profile switches to break closed-loop endogeneity attenuation (`ISF_ref ≈ 17.5 mg/dL/U`, $S_G$ pinned at `0.0036/min`).
   - Replace mass-destroying scalar `α_site = 0.57` with a mass-conserving 2-compartment `[0..+4h]` cannula warm-up depot (early `75m → 120m` peak lag followed by `+2h..+4.5h` pooled washout).
4. **`P2` — Gastric-Saturated Biphasic Fat/Protein Meal Kernels (`+3.5h` & `+5.5h` waves), Sub-`3.9 mmol/L` Counter-Regulation, and `~10m` Interstitial CGM Filter.**
