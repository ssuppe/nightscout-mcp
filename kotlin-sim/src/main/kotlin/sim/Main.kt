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
            val t0 = System.currentTimeMillis()
            val report = Gate0Runner.runFromFile(replayPath, outPath, numNights = 28, replicatesPerFold = reps)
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
        else -> {
            System.err.println("Unknown subcommand: ${args[0]}")
            kotlin.system.exitProcess(2)
        }
    }
}
