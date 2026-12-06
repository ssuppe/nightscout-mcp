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
        else -> {
            System.err.println("Unknown subcommand: ${args[0]}")
            kotlin.system.exitProcess(2)
        }
    }
}
