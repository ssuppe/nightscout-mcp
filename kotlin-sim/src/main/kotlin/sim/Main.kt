package sim

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("Usage: kotlin-sim gate-m1 <replayJsonPath> [--out <reportJsonPath>] [--since <ISO-8601>]")
        kotlin.system.exitProcess(2)
    }
    when (args[0]) {
        "gate-m1" -> {
            if (args.size < 2) {
                System.err.println("Missing replayJsonPath")
                kotlin.system.exitProcess(2)
            }
            val replayPath = args[1]
            val outIdx = args.indexOf("--out")
            val outPath = if (outIdx >= 0 && outIdx + 1 < args.size) args[outIdx + 1] else null
            val sinceIdx = args.indexOf("--since")
            val sinceIso = if (sinceIdx >= 0 && sinceIdx + 1 < args.size) args[sinceIdx + 1] else null
            val t0 = System.currentTimeMillis()
            val report = GateM1Runner.runFromFile(replayPath, outPath, sinceIso)
            val elapsedMs = System.currentTimeMillis() - t0
            println("=== Gate -1 Fidelity Report (${report.totalDedupedRuns} deduped runs, ${elapsedMs}ms) ===")
            println("\n[Gate -1a: Diagnostic Decision Replay (target >= 90%)]")
            for ((_, m) in report.gateM1a) {
                println("  ${m.label}: full=${m.fullMatchPct}% (rate=${m.rateMatchPct}%, smb=${m.smbMatchPct}%) n=${m.evaluatedRuns} | MAE: rate=${m.rateMaeUhr} U/h, smb=${m.smbMaeUnits} U, iob=${m.iobMaeUnits} U | ${m.mismatchTaxonomy}")
            }
            println("\n[Gate -1b: Authoritative Full-Chain Causal Replay (target >= 95%)]")
            for ((_, m) in report.gateM1b) {
                println("  ${m.label}: full=${m.fullMatchPct}% (rate=${m.rateMatchPct}%, smb=${m.smbMatchPct}%) n=${m.evaluatedRuns} | MAE: rate=${m.rateMaeUhr} U/h, smb=${m.smbMaeUnits} U, iob=${m.iobMaeUnits} U, cob=${m.cobMaeGrams} g, varSens=${m.varSensMaeMgdl} mg/dL, ratio=${m.sensRatioMae} | ${m.mismatchTaxonomy}")
            }
        }
        "gate-0" -> {
            if (args.size < 2) {
                System.err.println("Missing replayJsonPath")
                kotlin.system.exitProcess(2)
            }
            val replayPath = args[1]
            val outIdx = args.indexOf("--out")
            val outPath = if (outIdx >= 0 && outIdx + 1 < args.size) args[outIdx + 1] else null
            val repIdx = args.indexOf("--replicates")
            val reps = if (repIdx >= 0 && repIdx + 1 < args.size) args[repIdx + 1].toIntOrNull() ?: 40 else 40
            val bioIdx = args.indexOf("--biometrics")
            val bioPath = if (bioIdx >= 0 && bioIdx + 1 < args.size) args[bioIdx + 1] else null
            val t0 = System.currentTimeMillis()
            val report = Gate0Runner.runFromFile(replayPath, outPath, numNights = 28, replicatesPerFold = reps, biometricsPath = bioPath)
            val elapsedMs = System.currentTimeMillis() - t0
            println("=== Gate 0: 4-Fold Leave-One-Week-Out CV (${report.numNights} nights, M=${report.replicatesPerFold}, ${elapsedMs}ms) ===")
            println("Overall Gate 0 Verdict: ${if (report.overallPassed) "PASS" else "FAIL (STOP — revise plant/behaviour model before Phase 3)"}")
            println("\n[Full 28-Night Body Identification: Prior vs Posterior]")
            for (p in report.identifiability) {
                println("  ${p.name}: prior=${"%.4f".format(p.priorMean)}±${"%.4f".format(p.priorSd)} -> post=${"%.4f".format(p.posteriorMean)}±${"%.4f".format(p.posteriorSd)} (sdRatio=${"%.2f".format(p.sdRatio)}, ${p.note})")
            }
            println("  Excised unlogged historical rescues: ${report.excisedRescuesCount} | Residual SD=${report.residualSdMgdlPer5m} mg/dL/5m | Lag-1 autocorr=${report.residualLag1Autocorr}")
            println("  Manual correction model: nEvents=${report.manualCorrectionModel.nPositiveEvents} | logit=(${"%.2f".format(report.manualCorrectionModel.logitIntercept)}, bg=${"%.2f".format(report.manualCorrectionModel.logitSlopeExcessBgMmol)}, iob=${"%.2f".format(report.manualCorrectionModel.logitSlopeIob)}, awake=${"%.2f".format(report.manualCorrectionModel.logitSlopeAwake)})")
            println("\n[4-Fold Held-Out Weekly Predictive Checks (Pass >= 3/4 folds inside 10-90% PI)]")
            for (m in report.metricSummaries) {
                val foldStr = m.folds.joinToString(" | ") { f ->
                    val mark = if (f.isInside()) "OK" else "MISS"
                    "W${f.foldIndex + 1}:${f.observed}[${f.simP10},${f.simP90}]($mark)"
                }
                println("  ${m.metric}: ${m.foldsInside10to90}/${m.totalFolds} ${if (m.passed) "PASS" else "FAIL"} (${m.missDirection}) | obs=${m.pooledObservedMean} vs simP50=${m.pooledSimP50Mean} | $foldStr")
            }
            println("\n[Pooled Night-Level 80% PI Coverage (target ~70-90%)]")
            println("  overnightMean=${report.nightLevelCoverage.overnightMeanCoveragePct}% | totalInsulin=${report.nightLevelCoverage.totalInsulinCoveragePct}% | smbCount=${report.nightLevelCoverage.smbCountCoveragePct}%")
            val ca = report.centerAccuracy
            println("\n[Center-Accuracy Checks (tight P50 calibration, 6h PEM RMSE=${report.pem6hRmseMgdl} mg/dL)]")
            println("  insulinBias=${ca.insulinBiasPct}% (${if (ca.insulinBiasOk) "OK" else "MISS"}) | meanBgBias=${ca.meanBgBiasMmol} mmol/L (${if (ca.meanBgBiasOk) "OK" else "MISS"}) | maxAgpErr=${ca.maxAgpMedianErrMmol} mmol/L (${if (ca.maxAgpMedianErrOk) "OK" else "MISS"}) | l1Bias=${ca.l1BiasPp} pp (${if (ca.l1BiasOk) "OK" else "MISS"}) | isfOffClamp=${ca.isfOffClampOk}")
        }
        "tournament" -> {
            if (args.size < 2) {
                System.err.println("Missing replayJsonPath")
                kotlin.system.exitProcess(2)
            }
            val replayPath = args[1]
            fun argVal(flag: String): String? {
                val idx = args.indexOf(flag)
                return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
            }
            val outPath = argVal("--out")
            val stage = argVal("--stage") ?: "A"
            val bPri = argVal("--outer-primary")?.toIntOrNull() ?: 20
            val bStr = argVal("--outer-stress")?.toIntOrNull() ?: 10
            val mIn = argVal("--inner")?.toIntOrNull() ?: 1
            val threads = (argVal("--threads")?.toIntOrNull() ?: 3).coerceIn(1, 3)
            val seed = argVal("--seed")?.toLongOrNull() ?: if (stage == "B") 20270101L else 20261207L
            val policiesFilter = argVal("--policies")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
            val bioPath = argVal("--biometrics")

            val report = TournamentRunner.runFromFile(
                replayPath = replayPath,
                outPath = outPath,
                stage = stage,
                outerDrawsPrimary = bPri,
                outerDrawsStress = bStr,
                innerReplicates = mIn,
                threads = threads,
                seed = seed,
                selectedPolicyNames = policiesFilter,
                biometricsPath = bioPath
            )
            println("\n=== Phase 3 Stage ${report.stage} Counterfactual Tournament (${report.totalRollouts} rollouts in ${report.totalElapsedSec}s = ${report.overallRolloutsPerSec} r/s, ${report.threadsCapped} cores) ===")
            val sc = report.stressCalibration
            println("[Stress Plant Check] ISF=${sc.stressIsfRefMgdl}, S_G=${sc.stressSgPerMin} -> P0 Ins=${sc.stressP0InsulinU}U (obs ${sc.obsInsulinU}U), SMB=${sc.stressP0SmbCount} (obs ${sc.obsSmbCount}), Med=${sc.stressP0OvernightMedianMmol} mmol/L (obs ${sc.obsOvernightMedianMmol}) => ${sc.classification}")
            println("\nPolicy | Verdict                  | TITR%  | ΔTITR [90% CI]      | Holm-p | L1%   | ΔL1    | L2%  | ΔL2_P95 | xDrip<4.2 | Stress ΔTITR / ΔL1 / ΔL2_P95")
            for (s in report.scores) {
                println(
                    "${s.name.padEnd(6)} | ${s.verdict.padEnd(24)} | ${"%5.1f".format(s.titrPctMean)}% | " +
                        "${"%+5.2f".format(s.deltaTitrPp.mean)} [${"%+5.2f".format(s.deltaTitrPp.p05)},${"%+5.2f".format(s.deltaTitrPp.p95)}] | " +
                        "${"%6.4f".format(s.holmAdjustedPValue)} | ${"%5.1f".format(s.l1RatePctMean)}% | ${"%+5.2f".format(s.deltaL1Pp.mean)} | " +
                        "${"%4.1f".format(s.l2RatePctMean)}% | ${"%+6.2f".format(s.deltaL2Pp.p95)}  | " +
                        "${"%5.1f".format(s.xdripAlarm42PctMean)}% (${"%+5.2f".format(s.deltaXdripAlarm42Pp.mean)}) | " +
                        "${"%+5.2f".format(s.stressDeltaTitrPp.mean)} / ${"%+5.2f".format(s.stressDeltaL1Pp.mean)} / ${"%+5.2f".format(s.stressDeltaL2Pp.p95)}"
                )
            }
        }
        "daytime-check" -> {
            val replayPath = args[1]
            val outIdx = args.indexOf("--out")
            val outPath = if (outIdx >= 0 && outIdx + 1 < args.size) args[outIdx + 1] else null
            val bioIdx = args.indexOf("--biometrics")
            val bioPath = if (bioIdx >= 0 && bioIdx + 1 < args.size) args[bioIdx + 1] else null
            val rep = DaytimeCheckRunner.runP0vsP5aDaytime(replayPath, outPath, outerDraws = 16, threads = 3, biometricsPath = bioPath)
            println("=== Daytime (08:00-18:00) Counterfactual Check: P0 (ON) vs P5a (OFF) (${rep.numDays} days x ${rep.outerDraws} draws in ${rep.elapsedSec}s = ${rep.rolloutsPerSec} r/s) ===")
            println("Metric                 | Observed | Sim P0 (ON) | Sim P5a (OFF) | Paired Δ (P5a - P0) [90% CI]")
            println("Mean BG (mmol/L)       | ${"%8.2f".format(rep.obsMeanMmol)} | ${"%11.2f".format(rep.simP0MeanMmol)} | ${"%13.2f".format(rep.simP5aMeanMmol)} | ${"%+.2f".format(rep.simP5aMeanMmol - rep.simP0MeanMmol)}")
            println("Standard TIR 3.9-10.0% | ${"%7.1f".format(rep.obsTirPct)}% | ${"%10.1f".format(rep.simP0TirPct)}% | ${"%12.1f".format(rep.simP5aTirPct)}% | ${"%+.2f".format(rep.deltaTirPp.mean)} [${"%+.2f".format(rep.deltaTirPp.p05)}, ${"%+.2f".format(rep.deltaTirPp.p95)}] pp")
            println("Tight TITR 3.9-7.8%    | ${"%7.1f".format(rep.obsTitrPct)}% | ${"%10.1f".format(rep.simP0TitrPct)}% | ${"%12.1f".format(rep.simP5aTitrPct)}% | ${"%+.2f".format(rep.deltaTitrPp.mean)} [${"%+.2f".format(rep.deltaTitrPp.p05)}, ${"%+.2f".format(rep.deltaTitrPp.p95)}] pp")
            println("Time > 10.0 mmol/L %   | ${"%7.1f".format(rep.obsTimeAbove10Pct)}% | ${"%10.1f".format(rep.simP0TimeAbove10Pct)}% | ${"%12.1f".format(rep.simP5aTimeAbove10Pct)}% | ${"%+.2f".format(rep.deltaTimeAbove10Pp.mean)} [${"%+.2f".format(rep.deltaTimeAbove10Pp.p05)}, ${"%+.2f".format(rep.deltaTimeAbove10Pp.p95)}] pp")
            println("Days w/ <3.9 Hypo %    | ${"%7.1f".format(rep.obsL1DaysPct)}% | ${"%10.1f".format(rep.simP0L1DaysPct)}% | ${"%12.1f".format(rep.simP5aL1DaysPct)}% | ${"%+.2f".format(rep.deltaL1DaysPp.mean)} [${"%+.2f".format(rep.deltaL1DaysPp.p05)}, ${"%+.2f".format(rep.deltaL1DaysPp.p95)}] pp")
            println("Days w/ <4.2 Alarm %   | ${"%7.1f".format(rep.obsAlarm42DaysPct)}% | ${"%10.1f".format(rep.simP0Alarm42DaysPct)}% | ${"%12.1f".format(rep.simP5aAlarm42DaysPct)}% | ${"%+.2f".format(rep.deltaAlarm42DaysPp.mean)} [${"%+.2f".format(rep.deltaAlarm42DaysPp.p05)}, ${"%+.2f".format(rep.deltaAlarm42DaysPp.p95)}] pp")
            println("06:00-19:30 Insulin U  | ${"%7.2f".format(rep.obsTotalInsulinU)}U | ${"%10.2f".format(rep.simP0TotalInsulinU)}U | ${"%12.2f".format(rep.simP5aTotalInsulinU)}U | ${"%+.2f".format(rep.simP5aTotalInsulinU - rep.simP0TotalInsulinU)} U")
        }
        "forecast", "forecast-batch" -> {
            if (args.size < 2) {
                System.err.println("Usage: kotlin-sim ${args[0]} <requestJsonPath | -> [--out <resultJsonPath>]")
                kotlin.system.exitProcess(2)
            }
            val inPath = args[1]
            val inputJson = if (inPath == "-") {
                System.`in`.bufferedReader().readText()
            } else {
                java.io.File(inPath).readText()
            }
            val outIdx = args.indexOf("--out")
            val outPath = if (outIdx >= 0 && outIdx + 1 < args.size) args[outIdx + 1] else null
            val outJson = if (args[0] == "forecast-batch") {
                ForecastEngine.runBatchJson(inputJson)
            } else {
                ForecastEngine.runJson(inputJson)
            }
            if (outPath != null) {
                val f = java.io.File(outPath)
                f.parentFile?.mkdirs()
                f.writeText(outJson)
            } else {
                println(outJson)
            }
        }
        else -> {
            System.err.println("Unknown subcommand: ${args[0]}")
            kotlin.system.exitProcess(2)
        }
    }
}
