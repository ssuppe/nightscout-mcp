# Closed-Loop T1D Monte Carlo Simulator — Specification v2.1

**Status:** Locked Consensus v2.1 (Verified Against AndroidAPS `OpenAPSSMBPlugin` & `DetermineBasalSMB`)  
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
  - `insulinDivisor = 55` when insulin `peak > 65 min` (`65` otherwise).
  - Weighted TDD (`OpenAPSSMBPlugin.kt`), updated dynamically inside counterfactual runs as simulated insulin is delivered:
    $$\text{TDD}_{\text{eff}} = \Big(0.33 \cdot 3(1.4\,\text{TDD}_{4\text{h}} + 0.6\,\text{TDD}_{8\to 4\text{h}}) + 0.34\,\text{TDD}_{7\text{d}} + 0.33\,\text{TDD}_{1\text{d}}\Big) \cdot \frac{\text{DynISFAdjust}}{100} \cdot \text{profilePct}$$
  - Separate `variableSensitivity` (prediction curves) and 3-branch `future_sens` (`DetermineBasalSMB.kt`, dosing `insulinReq`).
  - Unclamped `autosensResult.ratio = tddRatio / carbsRatio` multiplying `basal` when `dynisf_adjust_sensitivity == true` (vs. `1.0` when `false`, or clamped on Temp Target branches per `high_temptarget_raises_sensitivity`).
  - Pump bolus/basal quantization (e.g., `0.05 U` SMB increments) and SMB interval gating (`smbinterval`).
- **Event-Driven Cadence & `deliverAt` Deduplication:**
  - Nightscout `devicestatus` frequently contains duplicate uploader heartbeats sharing the same `openaps.suggested.deliverAt` (or `timestamp`). All Gate `−1` evaluations **must deduplicate `devicestatus` by `deliverAt || timestamp` first**.
  - Consistent with `LoopPlugin.kt`, the simulator evaluates on each CGM tick (~5 min) **and** schedules an off-tick evaluation (`+10s`) upon **`TempTargetChange`**.
- **Split Fidelity Gates:**
  - **Gate −1a (Diagnostic Decision Check):** Reconstructs `iob_data` while feeding `devicestatus`-logged `COB`, `sensitivityRatio`, `currenttemp`, and `reason`-parsed metrics (`ISF`, `Dev`, `BGI`) into `DetermineBasalSMB` $\rightarrow$ diagnostic target **$\ge 90\%$** (or replay exported local `APSResult` vectors if available).
  - **Gate −1b (Authoritative Full-Chain Gate):** Reconstructs `IOB` arrays (including `iobWithZeroTemp`), `COB`/deviations (`IobCobCalculator`), `delta`/`shortAvgDelta`/`longAvgDelta`, all 5 TDD windows, and Automation state strictly from raw `entries` + `treatments` $\rightarrow$ requires **$\ge 95\%$** match on deduplicated `deliverAt` runs (`±0.05 U/h` rate, `±0.05 U` SMB).

---

### 3. Phase 2 — Non-Circular Body Model & Rescue-Cleaned Residuals (`28` Nights)

Using a rolling **28-night window (4 full Mon–Sun weeks, `18:00 → 07:30`)**:

1. **State Equation (GEZI Glucose Effectiveness $S_G$, Merged Intercept, & Exploratory Site Factor $\alpha_{\text{site}}$):**
   $$\Delta G_t = -S_G\,G_t\,\Delta t - \text{ISF}_{\text{true}} \cdot a_{\text{ins}}^{\text{eff}}(t)\,\Delta t + \text{CSF}_{\text{true}} \cdot a_{\text{carb}}(t)\,\Delta t + \tilde{h}(\text{tod}_t)\,\Delta t + e_k(t)$$
   where the unidentifiable constant $S_G G_b$ is absorbed directly into the periodic drift curve $\tilde{h}(\text{tod}_t)$, and insulin delivered during `[0, 3h]` after a `Site Change` is scaled by $\alpha_{\text{site}}(\tau)$ *(reported as exploratory / low-confidence when `n < 10` site changes)*.
2. **Clean Identification Strategy & Prior-vs-Posterior Transparency:**
   - **Primary anchor for `(ISF_true, S_G, h̃(tod))`:** Rescue-free `01:00–06:00` fasting stretches across historical profile regimes, using a **weakly informative T1D GEZI (glucose effectiveness at zero insulin) prior** ($S_G \sim \text{HalfNormal}(\sigma = 0.008)\text{ min}^{-1}$ rather than tight IVGTT priors that conflate endogenous insulin). Report **prior vs. posterior** side-by-side and flag weak identifiability explicitly.
   - **Down-weight daytime `COB == 0` corrections** when unlogged rescue carbs are suspected.
   - **Excise historical rescue spikes:** Detect `CGM < 4.2 mmol/L` followed by rapid `0g`-logged rebounds (`> +2.5 mmol/L` within 60m) and subtract the fitted rescue impulse so $e_k(t)$ reflects physiological drift rather than historical rescue juice.
3. **Single-Counted Variability & Sensitivity Sweeps:**
   - Replay **intact whole-evening residual trajectories $e_k(18:00\dots 07:30)$** (preserving evening meal tails and dawn drift timing; evaluated directly in CGM space without double sensor-lag filtering).
   - **Synthetic Hypo Rescue:** Triggered on **simulated CGM `< 3.5 mmol/L`** after a nocturnal **wake-up latency** swept across `10 / 20 / 30 min` (`75%` unlogged `15g` fast-acting carb impulse).
   - **Per-Meal Random Carb Error:** Perturb declared evening carb input across $\sigma_{\text{carb}} \in \{10\%, 20\%, 30\%\}$ (zero mean bias, as constant bias is absorbed into baseline `CR`).
   - **Post-Exercise Sensitivity Sweep:** Stress-test nocturnal policies across an ISF multiplier sweep (`1.0× / 1.15× / 1.30×`) rather than overfitting tiny exercise subsamples.
4. **Gate 0 — 4-Fold Leave-One-Week-Out Cross-Validation:**
   - Fit `(ISF_true, CSF_true, S_G, h̃, α_site)` on 3 weeks and predict the held-out 4th week under baseline `P0` across all 4 folds.
   - Must match held-out **total insulin delivered (`18:00–07:30`)**, **SMB count**, **Automation trigger counts**, **half-hourly AGP median/IQR**, and **nadir timing** within out-of-sample bootstrap bands.

---

### 4. Clinical Endpoints, Two-Level Uncertainty & Policy Templates

#### Primary & Safety Endpoints (`00:00–07:30` Sleep Window)
- **Hard Safety Constraint (Level 2 Hypo, $\ge 15\text{ consecutive min} < 3.0\text{ mmol/L}$):** Non-inferiority rule — **90% upper credible bound of $\Delta \text{L2 rate} \le +1.0\text{ percentage point}$** vs. baseline `P0`.
- **Secondary Safety Metric (Level 1 Hypo, $\ge 15\text{ consecutive min} < 3.9\text{ mmol/L}$):** Target median rate **$\le 5\%$ of nights**, reporting **$P(\text{L1 harm}) = \Pr_{\text{outer}}(\text{L1}_{\text{policy}} > \text{L1}_{\text{ref}})$**.
- **Primary Efficacy Objective:** **Overnight Time in Tight Range (`3.9–7.8 mmol/L`, TITR %)** *(prevents rewarding policies that camp dangerously close to `3.9`)*.
- **Secondary Readouts:** `% Time in 5.0–6.0 mmol/L`, `07:00` Wake-Up BG `[P10, P50, P90]`, and Overnight CV%.

#### Two-Level Uncertainty Loop + Counter PRNG
- **Counter-Based PRNG:** Stateless hash PRNG `u = philox32(masterSeed, outerIdx, nightIdx, stepIdx, channelId)` — adding or removing a rescue event on Step 48 under Policy A **never** shifts random draws on Step 49 under Policy B.
- **Outer Loop ($B = 150$ epistemic draws):** Resamples 28 nights with replacement + draws `(ISF_true, CSF_true, S_G, α_site)` from the Phase 2 posterior.
- **Inner Loop ($M = 25$ aleatoric draws):** Randomizes per-meal carb error and nocturnal wake-up latency (~10× faster compute while preserving outer epistemic interval accuracy).

#### Standard Candidate Policy Families (`P0` – `P6`)

| Family | Policy Mechanism | Evaluation Role |
| :--- | :--- | :--- |
| **`P0`** | **Current Baseline Profile + Active Automations** | Calibration & reference anchor |
| **`P1`** | **Post-Site-Change Override Guardrail** *(time-of-day & IOB gate)* | Clinical/code safety guardrail *(sim effect tagged low-confidence when `n < 10`)* |
| **`P2`** | **Exercise-Night Sleep Scene** *(gentle `%` reduction + raised Temp Target)* | N-of-1 real-world latch *(stress-tested across `0 / +15% / +30%` ISF sweep)* |
| **`P3`** | **Evening Basal Ramp Sweep** *(`18:00–00:00` schedule grid)* | Screens for delayed `03:00–05:00` L1/L2 hypo risk |
| **`P4`** | **Nocturnal SMB / IOB Guardrail** *(bedtime SMB cutoff or nocturnal `max_iob` cap)* | Directly targets late-night bolus stacking |
| **`P5`** | **`dynisf_adjust_sensitivity = false` + Base Basal Multiplier Sweep (`×1.0 / ×1.1 / ×1.2`)** | Eliminates rolling TDD / unlogged-carb basal swings |
| **`P6`** | **Best Safe Combination** *(top non-inferior `P4`/`P5` + mildest needed `P3`)* | Candidate for 2–3 week real-world n-of-1 confirmation trial |
