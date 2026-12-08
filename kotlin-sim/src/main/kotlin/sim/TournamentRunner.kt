package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.RoundUtil
import java.io.File
import java.util.concurrent.ForkJoinPool
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

enum class ResidualPairingMode {
    NIGHT_MATCHED,
    CROSS_NIGHT_SHUFFLE
}

@Serializable
data class BootstrapInterval(
    val mean: Double,
    val p05: Double,
    val p50: Double,
    val p95: Double,
    val twoSidedPValue: Double
)

@Serializable
data class N100PolicyTelemetry(
    val policyName: String,
    val plantLabel: String,
    val rollouts: Int,
    val elapsedSec: Double,
    val rolloutsPerSec: Double,
    val msPerRolloutWall: Double,
    val threadsCapped: Int,
    val heapUsedMb: Int,
    val heapMaxMb: Int,
    val cumulativeElapsedSec: Double
)

@Serializable
data class StressPlantCalibrationReport(
    val stressIsfRefMgdl: Double,
    val stressSgPerMin: Double,
    val stressCsfFast: Double,
    val stressCsfSlow: Double,
    val pem6hRmseMgdl: Double,
    val obsInsulinU: Double,
    val stressP0InsulinU: Double,
    val obsSmbCount: Double,
    val stressP0SmbCount: Double,
    val obsOvernightMedianMmol: Double,
    val stressP0OvernightMedianMmol: Double,
    val stressP0L1Pct: Double,
    val classification: String
)

@Serializable
data class PolicyAgpPoint(
    val timeLabel: String,
    val p10Mmol: Double,
    val p50Mmol: Double,
    val p90Mmol: Double
)

@Serializable
data class PolicyTournamentScore(
    val name: String,
    val description: String,
    val verdict: String,
    val holmAdjustedPValue: Double,
    // Absolute Primary Plant Means
    val titrPctMean: Double,
    val pureSleepTitrPctMean: Double,
    val l1RatePctMean: Double,
    val pureSleepL1RatePctMean: Double,
    val l2RatePctMean: Double,
    val pureSleepL2RatePctMean: Double,
    val xdripAlarm42PctMean: Double,
    val rescuesPerNightMean: Double,
    val band5to6PctMean: Double,
    val wakeup0700P10Mmol: Double,
    val wakeup0700P50Mmol: Double,
    val wakeup0700P90Mmol: Double,
    val overnightCvPctMean: Double,
    val totalInsulinUnitsMean: Double,
    val smbCountMean: Double,
    // Paired Deltas vs P0 on Primary Plant (with 90% Cluster-Bootstrap CI [p05, p95])
    val deltaTitrPp: BootstrapInterval,
    val deltaPureSleepTitrPp: BootstrapInterval,
    val deltaL1Pp: BootstrapInterval,
    val deltaPureSleepL1Pp: BootstrapInterval,
    val deltaL2Pp: BootstrapInterval,
    val deltaPureSleepL2Pp: BootstrapInterval,
    val deltaXdripAlarm42Pp: BootstrapInterval,
    val deltaBand5to6Pp: BootstrapInterval,
    val probL1HarmOver3Pp: Double,
    // Pod-change night subgroup paired deltas (nights with pod activity)
    val podSubgroupNights: Int,
    val podSubgroupDeltaTitrPp: Double,
    val podSubgroupDeltaL1Pp: Double,
    // High-Sensitivity Dual-Plant Stress Check Paired Deltas vs Stress-P0
    val stressTitrPctMean: Double,
    val stressL1RatePctMean: Double,
    val stressL2RatePctMean: Double,
    val stressDeltaTitrPp: BootstrapInterval,
    val stressDeltaL1Pp: BootstrapInterval,
    val stressDeltaL2Pp: BootstrapInterval,
    // Per-night paired delta waterfall & half-hourly AGP curve
    val nightPairedDeltaTitrPp: List<Double>,
    val nightPairedDeltaL1Pp: List<Double>,
    val halfHourlyAgp: List<PolicyAgpPoint>
)

@Serializable
data class ExerciseSweepRow(
    val policyName: String,
    val sleepIsfMultiplier: Double,
    val titrPctMean: Double,
    val l1RatePctMean: Double,
    val l2RatePctMean: Double,
    val xdripAlarm42PctMean: Double,
    val wakeupP50Mmol: Double
)

@Serializable
data class TournamentReport(
    val stage: String,
    val seed: Long,
    val numNights: Int,
    val outerDrawsPrimary: Int,
    val residualPairingMode: String = ResidualPairingMode.NIGHT_MATCHED.name,
    val outerDrawsStress: Int,
    val innerReplicates: Int,
    val threadsCapped: Int,
    val totalRollouts: Int,
    val totalElapsedSec: Double,
    val overallRolloutsPerSec: Double,
    val primaryBodyParams: BodyModelParams,
    val stressCalibration: StressPlantCalibrationReport,
    val scores: List<PolicyTournamentScore>,
    val exerciseSweep: List<ExerciseSweepRow>,
    val n100Telemetry: List<N100PolicyTelemetry>
)

object TournamentPolicyCatalog {
    private val json = Json { ignoreUnknownKeys = true }

    private fun parseElemToObj(el: JsonElement): JsonObject? = when (el) {
        is JsonObject -> el
        is JsonPrimitive -> runCatching { json.parseToJsonElement(el.content).jsonObject }.getOrNull()
        else -> null
    }

    private fun containsPodTrigger(trigObj: JsonObject): Boolean {
        val type = trigObj["type"]?.jsonPrimitive?.content ?: return false
        if (type == "TriggerPodChange") return true
        if (type == "TriggerConnector") {
            val list = trigObj["data"]?.jsonObject?.get("triggerList") as? JsonArray ?: return false
            return list.any { child -> parseElemToObj(child)?.let { containsPodTrigger(it) } == true }
        }
        return false
    }

    /**
     * Rewrites any enabled TriggerPodChange + ActionProfileSwitchPercent rule into:
     * 1. Daytime-only (06:00-20:00) ActionProfileSwitchPercent(pct, durMin)
     * 2. 24/7 ActionSettingsExport (so nighttime pod changes still export & disarm cleanly without 200% boost!)
     */
    fun buildDaytimePodRuleJson(rawJson: String, boostPct: Double, boostDurMin: Int): String {
        val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrElse { JsonArray(emptyList()) }
        val out = ArrayList<JsonElement>(arr.size + 2)
        for (el in arr) {
            val obj = el as? JsonObject
            if (obj == null) {
                out.add(el); continue
            }
            val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val trigObj = obj["trigger"]?.let { parseElemToObj(it) }
            val actionsArr = obj["actions"] as? JsonArray
            val hasPod = enabled && trigObj != null && containsPodTrigger(trigObj)
            val actionObjs = actionsArr?.mapNotNull { parseElemToObj(it) }.orEmpty()
            val hasProfileBoost = actionObjs.any { it["type"]?.jsonPrimitive?.content == "ActionProfileSwitchPercent" }

            if (hasPod && hasProfileBoost) {
                // Rule 1: Daytime-only (06:00..20:00 = 360..1200) profile boost (runs BEFORE SettingsExport disarms trigger!)
                val dayBoostRule = buildJsonObject {
                    put("title", "Pod Boost Daytime Only (${boostPct.toInt()}%/${boostDurMin}m)")
                    put("enabled", true)
                    put("userAction", false)
                    put("trigger", buildJsonObject {
                        put("type", "TriggerConnector")
                        put("data", buildJsonObject {
                            put("connectorType", "AND")
                            put("triggerList", buildJsonArray {
                                add(trigObj)
                                add(buildJsonObject {
                                    put("type", "TriggerTimeRange")
                                    put("data", buildJsonObject {
                                        put("start", 360)
                                        put("end", 1200)
                                    })
                                })
                            })
                        })
                    })
                    put("actions", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "ActionProfileSwitchPercent")
                            put("data", buildJsonObject {
                                put("percentage", boostPct)
                                put("durationInMinutes", boostDurMin)
                            })
                        })
                    })
                }
                out.add(dayBoostRule)

                // Rule 2: Keep any non-boost actions (e.g. ActionSettingsExport) active 24/7
                val nonBoostActions = actionObjs.filter { it["type"]?.jsonPrimitive?.content != "ActionProfileSwitchPercent" }
                if (nonBoostActions.isNotEmpty()) {
                    val exportRule = buildJsonObject {
                        put("title", "Pod Change Export 24/7")
                        put("enabled", true)
                        put("userAction", false)
                        put("trigger", trigObj)
                        put("actions", JsonArray(nonBoostActions))
                    }
                    out.add(exportRule)
                }
            } else {
                out.add(obj)
            }
        }
        return JsonArray(out).toString()
    }

    /**
     * P4a: Prepends broadened auto-expiring Temp-Target SMB brake (22:30-06:00, IOB >= 2.5 U, COB <= 20 g, BG <= 9.5 mmol/L -> 6.0 TT / 35m).
     */
    fun buildBroadenedTempTargetBrakeJson(rawJson: String, iobThreshold: Double = 2.5): String {
        val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrElse { JsonArray(emptyList()) }
        val brakeRule = buildJsonObject {
            put("title", "Broadened Overnight TT SMB Brake")
            put("enabled", true)
            put("userAction", false)
            put("trigger", buildJsonObject {
                put("type", "TriggerConnector")
                put("data", buildJsonObject {
                    put("connectorType", "AND")
                    put("triggerList", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "TriggerTimeRange")
                            put("data", buildJsonObject { put("start", 1350); put("end", 360) })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerIob")
                            put("data", buildJsonObject { put("insulin", iobThreshold); put("comparator", "IS_EQUAL_OR_GREATER") })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerCOB")
                            put("data", buildJsonObject { put("carbs", 20.0); put("comparator", "IS_EQUAL_OR_LESSER") })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerBg")
                            put("data", buildJsonObject { put("bg", 9.5); put("units", "mmol"); put("comparator", "IS_EQUAL_OR_LESSER") })
                        })
                    })
                })
            })
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "ActionStartTempTarget")
                    put("data", buildJsonObject { put("value", 6.0); put("units", "mmol"); put("durationInMinutes", 35) })
                })
            })
        }
        return JsonArray(listOf(brakeRule) + arr).toString()
    }

    /**
     * P4b: Hard ActionSMBChange(false) overnight brake (22:30-06:00, IOB >= 2.5, COB <= 20)
     * PAIRED WITH hysteresis re-enable (IOB <= 1.5 OR BG >= 10.0 mmol/L) AND morning safety restore (06:00-06:20).
     */
    fun buildHardSmbBrakeWithReenableJson(rawJson: String, iobOff: Double = 2.5, iobOn: Double = 1.5): String {
        val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrElse { JsonArray(emptyList()) }
        val disableRule = buildJsonObject {
            put("title", "Overnight Hard SMB Off (IOB >= $iobOff)")
            put("enabled", true)
            put("userAction", false)
            put("trigger", buildJsonObject {
                put("type", "TriggerConnector")
                put("data", buildJsonObject {
                    put("connectorType", "AND")
                    put("triggerList", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "TriggerTimeRange")
                            put("data", buildJsonObject { put("start", 1350); put("end", 360) })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerIob")
                            put("data", buildJsonObject { put("insulin", iobOff); put("comparator", "IS_EQUAL_OR_GREATER") })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerCOB")
                            put("data", buildJsonObject { put("carbs", 20.0); put("comparator", "IS_EQUAL_OR_LESSER") })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerBg")
                            put("data", buildJsonObject { put("bg", 9.8); put("units", "mmol"); put("comparator", "IS_LESSER") })
                        })
                    })
                })
            })
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "ActionSMBChange")
                    put("data", buildJsonObject { put("smbState", false) })
                })
            })
        }
        val hysteresisOnRule = buildJsonObject {
            put("title", "Overnight SMB Hysteresis Re-Enable")
            put("enabled", true)
            put("userAction", false)
            put("trigger", buildJsonObject {
                put("type", "TriggerConnector")
                put("data", buildJsonObject {
                    put("connectorType", "OR")
                    put("triggerList", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "TriggerIob")
                            put("data", buildJsonObject { put("insulin", iobOn); put("comparator", "IS_EQUAL_OR_LESSER") })
                        })
                        add(buildJsonObject {
                            put("type", "TriggerBg")
                            put("data", buildJsonObject { put("bg", 10.0); put("units", "mmol"); put("comparator", "IS_EQUAL_OR_GREATER") })
                        })
                    })
                })
            })
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "ActionSMBChange")
                    put("data", buildJsonObject { put("smbState", true) })
                })
            })
        }
        val morningRestoreRule = buildJsonObject {
            put("title", "Morning 06:00 SMB Safety Restore")
            put("enabled", true)
            put("userAction", false)
            put("trigger", buildJsonObject {
                put("type", "TriggerTimeRange")
                put("data", buildJsonObject { put("start", 360); put("end", 380) })
            })
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("type", "ActionSMBChange")
                    put("data", buildJsonObject { put("smbState", true) })
                })
            })
        }
        return JsonArray(listOf(morningRestoreRule, hysteresisOnRule, disableRule) + arr).toString()
    }

    /**
     * Ratified Candidate #2 (P1_clean): Strips ActionProfileSwitchPercent completely from any
     * TriggerPodChange rule while keeping ActionSettingsExport active 24/7.
     */
    fun buildExportOnlyPodRuleJson(rawJson: String): String {
        val arr = runCatching { json.parseToJsonElement(rawJson).jsonArray }.getOrElse { JsonArray(emptyList()) }
        val out = ArrayList<JsonElement>(arr.size)
        for (el in arr) {
            val obj = el as? JsonObject
            if (obj == null) {
                out.add(el); continue
            }
            val enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val trigObj = obj["trigger"]?.let { parseElemToObj(it) }
            val actionsArr = obj["actions"] as? JsonArray
            val hasPod = enabled && trigObj != null && containsPodTrigger(trigObj)
            val actionObjs = actionsArr?.mapNotNull { parseElemToObj(it) }.orEmpty()
            val hasProfileBoost = actionObjs.any { it["type"]?.jsonPrimitive?.content == "ActionProfileSwitchPercent" }

            if (hasPod && hasProfileBoost) {
                val nonBoostActions = actionObjs.filter { it["type"]?.jsonPrimitive?.content != "ActionProfileSwitchPercent" }
                if (nonBoostActions.isNotEmpty()) {
                    out.add(buildJsonObject {
                        put("title", "Pod Change Export Only (200% Boost Removed)")
                        put("enabled", true)
                        put("userAction", false)
                        put("trigger", trigObj)
                        put("actions", JsonArray(nonBoostActions))
                    })
                }
            } else {
                out.add(obj)
            }
        }
        return JsonArray(out).toString()
    }

    fun scaleHoursBasal(base: BaseProfileSchedule, hours: List<Int>, multiplier: Double): Map<Int, Double> {
        val out = LinkedHashMap<Int, Double>()
        for (h in hours) {
            val sec = h * 3600
            val orig = base.basalBlocks.lastOrNull { it.timeAsSeconds <= sec }?.value
                ?: base.basalBlocks.firstOrNull()?.value ?: 1.0
            out[h] = RoundUtil.roundTo(orig * multiplier, 0.05)
        }
        return out
    }

    val descriptions = mapOf(
        "P0" to "Status Quo (live profile, dynIsfAdjustSensitivity=ON, all 7 active automations)",
        "P1a" to "Pod-Change 200%/120m restricted to daytime 06:00-20:00 (24/7 export kept)",
        "P1b" to "Pod-Change reduced to 140%/90m daytime-only 06:00-20:00",
        "P2a" to "Run-Night Sleep Scene (23:30-06:00: 6.0 mmol/L TT + 85% profile)",
        "P2b" to "Gentle Sleep Scene (23:30-06:00: 6.0 mmol/L TT only @ 100% profile)",
        "P3a" to "Autotune Overnight Basal +15% (21:00-04:00 rounded to 0.05 U/h)",
        "P3b" to "Modest Overnight Basal +10% (21:00-04:00 rounded to 0.05 U/h)",
        "P3c" to "Overnight Basal Trim -10% (21:00-05:00 control check)",
        "P4a" to "Broadened Temp-Target SMB Brake (22:30-06:00, IOB>=2.5, BG<=9.5 -> 6.0 TT 35m)",
        "P4b" to "Hard SMB-Off (IOB>=2.5) + Hysteresis Re-Enable (IOB<=1.5 | BG>=10 | 06:00)",
        "P5a" to "Clean Isolation: dynIsfAdjustSensitivity=OFF (1.0x basal)",
        "P5b" to "dynIsfAdjustSensitivity=OFF + Modest Overnight Basal +10% (21:00-04:00)",
        "P1_clean" to "Candidate #2 Alone: Remove 200% Pod Boost Completely (Keep Export)",
        "P6" to "Ratified Everyday Bundle: SensRatio OFF + Remove 200% Pod Boost",
        "P6_plus5" to "P6 Bundle + Gentle +5% Basal (1.00 U/h, 21:00-03:00)",
        "P6_withP4b" to "P6 Bundle + P4b Hard SMB-Off (Redundancy Check)",
        "P6_run90" to "P6 + Light Run-Night Scene (23:30-06:00: 6.0 TT + 90% Profile)",
        "P6_run85" to "P6 + Full Run-Night Scene (23:30-06:00: 6.0 TT + 85% Profile)"
    )

    fun buildStageA(settings: ControllerSettings, baseSchedule: BaseProfileSchedule): List<PolicyConfig> {
        val rawAuto = settings.automationEventsJson
        val hours21to04 = listOf(21, 22, 23, 0, 1, 2, 3)
        val hours21to05 = listOf(21, 22, 23, 0, 1, 2, 3, 4)
        val tt60Mgdl = 6.0 * Constants.MMOLL_TO_MGDL
        return listOf(
            PolicyConfig(name = "P0"),
            PolicyConfig(
                name = "P1a",
                overrideAutomationEventsJson = buildDaytimePodRuleJson(rawAuto, boostPct = 200.0, boostDurMin = 120)
            ),
            PolicyConfig(
                name = "P1b",
                overrideAutomationEventsJson = buildDaytimePodRuleJson(rawAuto, boostPct = 140.0, boostDurMin = 90)
            ),
            PolicyConfig(
                name = "P2a",
                activeScene = SceneScheduleSpec("P2a", startStep = 66, durationMin = 390, profilePercent = 85, tempTargetMgdl = tt60Mgdl)
            ),
            PolicyConfig(
                name = "P2b",
                activeScene = SceneScheduleSpec("P2b", startStep = 66, durationMin = 390, profilePercent = null, tempTargetMgdl = tt60Mgdl)
            ),
            PolicyConfig(
                name = "P3a",
                eveningBasalOverrides = scaleHoursBasal(baseSchedule, hours21to04, 1.15)
            ),
            PolicyConfig(
                name = "P3b",
                eveningBasalOverrides = scaleHoursBasal(baseSchedule, hours21to04, 1.10)
            ),
            PolicyConfig(
                name = "P3c",
                eveningBasalOverrides = scaleHoursBasal(baseSchedule, hours21to05, 0.90)
            ),
            PolicyConfig(
                name = "P4a",
                overrideAutomationEventsJson = buildBroadenedTempTargetBrakeJson(rawAuto, iobThreshold = 2.5)
            ),
            PolicyConfig(
                name = "P4b",
                overrideAutomationEventsJson = buildHardSmbBrakeWithReenableJson(rawAuto, iobOff = 2.5, iobOn = 1.5)
            ),
            PolicyConfig(
                name = "P5a",
                overrideDynIsfAdjustSensitivity = false
            ),
            PolicyConfig(
                name = "P5b",
                overrideDynIsfAdjustSensitivity = false,
                eveningBasalOverrides = scaleHoursBasal(baseSchedule, hours21to04, 1.10)
            )
        )
    }

    fun buildStageB(settings: ControllerSettings, baseSchedule: BaseProfileSchedule): List<PolicyConfig> {
        val rawAuto = settings.automationEventsJson
        val cleanPodAuto = buildExportOnlyPodRuleJson(rawAuto)
        val cleanPodPlusP4b = buildHardSmbBrakeWithReenableJson(cleanPodAuto, iobOff = 2.5, iobOn = 1.5)
        val hours21to03 = listOf(21, 22, 23, 0, 1, 2)
        val tt60Mgdl = 6.0 * Constants.MMOLL_TO_MGDL
        return listOf(
            PolicyConfig(name = "P0"),
            PolicyConfig(name = "P5a", overrideDynIsfAdjustSensitivity = false),
            PolicyConfig(name = "P1_clean", overrideAutomationEventsJson = cleanPodAuto),
            PolicyConfig(
                name = "P6",
                overrideDynIsfAdjustSensitivity = false,
                overrideAutomationEventsJson = cleanPodAuto
            ),
            PolicyConfig(
                name = "P6_plus5",
                overrideDynIsfAdjustSensitivity = false,
                overrideAutomationEventsJson = cleanPodAuto,
                eveningBasalOverrides = scaleHoursBasal(baseSchedule, hours21to03, 1.05)
            ),
            PolicyConfig(
                name = "P6_withP4b",
                overrideDynIsfAdjustSensitivity = false,
                overrideAutomationEventsJson = cleanPodPlusP4b
            ),
            PolicyConfig(
                name = "P6_run90",
                overrideDynIsfAdjustSensitivity = false,
                overrideAutomationEventsJson = cleanPodAuto,
                activeScene = SceneScheduleSpec("P6_run90", startStep = 66, durationMin = 390, profilePercent = 90, tempTargetMgdl = tt60Mgdl)
            ),
            PolicyConfig(
                name = "P6_run85",
                overrideDynIsfAdjustSensitivity = false,
                overrideAutomationEventsJson = cleanPodAuto,
                activeScene = SceneScheduleSpec("P6_run85", startStep = 66, durationMin = 390, profilePercent = 85, tempTargetMgdl = tt60Mgdl)
            )
        )
    }
}

object TournamentScorer {
    private const val CH_BOOT_OUTER = 701
    private const val CH_BOOT_NIGHT = 702

    fun r2(v: Double): Double = if (v.isNaN()) Double.NaN else round(v * 100.0) / 100.0
    fun r4(v: Double): Double = if (v.isNaN()) Double.NaN else round(v * 10000.0) / 10000.0

    /**
     * Two-level paired cluster bootstrap over [outerCount x numNights] paired difference matrix:
     * Resamples nights with replacement (capturing 28-night sampling uncertainty) AND outer posterior draws.
     */
    fun pairedClusterBootstrap(
        policyMat: Array<DoubleArray>,
        p0Mat: Array<DoubleArray>,
        seed: Long,
        nBoot: Int = 2000
    ): BootstrapInterval {
        val bCount = policyMat.size
        val nCount = if (bCount > 0) policyMat[0].size else 0
        if (bCount == 0 || nCount == 0) return BootstrapInterval(0.0, 0.0, 0.0, 0.0, 1.0)

        val diffMat = Array(bCount) { b ->
            DoubleArray(nCount) { n ->
                val v1 = policyMat[b][n]
                val v0 = p0Mat[b][n]
                if (v1.isNaN() || v0.isNaN()) 0.0 else (v1 - v0)
            }
        }
        var rawSum = 0.0
        for (b in 0 until bCount) for (n in 0 until nCount) rawSum += diffMat[b][n]
        val exactMean = rawSum / (bCount * nCount).toDouble()

        val bootMeans = ArrayList<Double>(nBoot)
        val wB = IntArray(bCount)
        for (rep in 0 until nBoot) {
            wB.fill(0)
            for (i in 0 until bCount) {
                val bPick = (Philox32.uniform01(seed, rep, i, 0, 0, CH_BOOT_OUTER) * bCount).toInt().coerceIn(0, bCount - 1)
                wB[bPick]++
            }
            var acc = 0.0
            for (k in 0 until nCount) {
                val nPick = (Philox32.uniform01(seed, rep, 0, k, 0, CH_BOOT_NIGHT) * nCount).toInt().coerceIn(0, nCount - 1)
                var nightSum = 0.0
                for (b in 0 until bCount) {
                    val wb = wB[b]
                    if (wb > 0) nightSum += wb * diffMat[b][nPick]
                }
                acc += nightSum / bCount.toDouble()
            }
            bootMeans.add(acc / nCount.toDouble())
        }
        val p05 = Gate0Scorer.quantile(bootMeans, 0.05)
        val p50 = Gate0Scorer.quantile(bootMeans, 0.50)
        val p95 = Gate0Scorer.quantile(bootMeans, 0.95)
        val leZero = bootMeans.count { it <= 0.0 }.toDouble() / nBoot
        val geZero = bootMeans.count { it >= 0.0 }.toDouble() / nBoot
        val pTwo = (2.0 * min(leZero, geZero)).coerceIn(0.0, 1.0)
        return BootstrapInterval(
            mean = r2(exactMean),
            p05 = r2(p05),
            p50 = r2(p50),
            p95 = r2(p95),
            twoSidedPValue = r4(pTwo)
        )
    }

    /** Exact Holm-Bonferroni step-down family-wise error rate adjustment. */
    fun holmBonferroni(rawPValues: List<Double>): List<Double> {
        val m = rawPValues.size
        if (m == 0) return emptyList()
        val order = rawPValues.indices.sortedBy { rawPValues[it] }
        val adjusted = DoubleArray(m)
        var runningMax = 0.0
        for (rank in 0 until m) {
            val idx = order[rank]
            val mult = (m - rank).toDouble()
            val candidate = (rawPValues[idx] * mult).coerceIn(0.0, 1.0)
            runningMax = max(runningMax, candidate)
            adjusted[idx] = r4(runningMax)
        }
        return adjusted.toList()
    }

    fun classifyVerdict(
        primaryDeltaTitrPp: Double,
        primaryDeltaL2Upper90Pp: Double,
        primaryPureSleepDeltaL2Upper90Pp: Double,
        stressDeltaL2Upper90Pp: Double,
        stressDeltaL1MeanPp: Double,
        primaryDeltaL1MeanPp: Double = 0.0
    ): String {
        if (primaryDeltaL2Upper90Pp > 1.0 + 1e-6 || primaryPureSleepDeltaL2Upper90Pp > 1.0 + 1e-6) {
            return "FAIL_PRIMARY_SAFETY"
        }
        if (stressDeltaL2Upper90Pp > 1.5 + 1e-6 || stressDeltaL1MeanPp > 3.0 + 1e-6) {
            return "VETOED_BY_STRESS_PLANT"
        }
        return when {
            primaryDeltaTitrPp >= 1.0 && primaryDeltaL1MeanPp <= 1.0 -> "SAFE_CANDIDATE"
            primaryDeltaL1MeanPp <= -2.5 && primaryDeltaTitrPp >= -3.5 -> "SAFE_HYPO_CUTTER"
            primaryDeltaTitrPp <= -1.5 -> "SAFE_REGRESSION"
            else -> "SAFE_NEUTRAL"
        }
    }
}

object TournamentRunner {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private const val CH_TOURN_RESIDUAL = 601

    private fun heapStatsMb(): Pair<Int, Int> {
        val rt = Runtime.getRuntime()
        val used = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()
        val maxM = (rt.maxMemory() / (1024L * 1024L)).toInt()
        return used to maxM
    }

    fun runFromFile(
        replayPath: String,
        outPath: String?,
        stage: String = "A",
        outerDrawsPrimary: Int = 20,
        outerDrawsStress: Int = 10,
        innerReplicates: Int = 1,
        threads: Int = 3,
        seed: Long = 20261207L,
        selectedPolicyNames: Set<String>? = null,
        residualPairingMode: ResidualPairingMode = ResidualPairingMode.NIGHT_MATCHED,
        numNights: Int = 28,
        biometricsPath: String? = null
    ): TournamentReport {
        val tGlobal0 = System.nanoTime()
        val safeThreads = threads.coerceIn(1, 3)
        val pool = ForkJoinPool(safeThreads)

        try {
            println("[N100] Loading $numNights-night dataset & fitting frozen Phase 2b PEM + Stress Plant (capped at $safeThreads cores)...")
            val dataset = NightDatasetBuilder.loadFromReplayFile(
                replayPath,
                numNights = numNights,
                biometricsPath = biometricsPath
            )
            val nights = dataset.nights

            val allFeatures = pool.submit<List<BodyNightFeatures>> {
                IntStream.range(0, nights.size).parallel().mapToObj { idx ->
                    PlantKernels.buildNightFeatures(nights[idx], dataset)
                }.toList().sortedBy { it.nightIndex }
            }.get()

            val allContexts = pool.submit<List<PreparedNightContext>> {
                IntStream.range(0, nights.size).parallel().mapToObj { idx ->
                    ClosedLoopSimulator.prepareNightContext(nights[idx], dataset)
                }.toList().sortedBy { it.night.nightIndex }
            }.get()

            val sampleProf = dataset.profileTimeline.resolveAt(nights.last().sleepStartMs)
            val tdd7dList = nights.mapNotNull { dataset.tddEngine.computeFivePartAt(it.sleepStartMs)?.tdd7d }.filter { it > 10.0 }
            val medianTdd = if (tdd7dList.isNotEmpty()) Gate0Scorer.quantile(tdd7dList, 0.50) else 50.0
            val nomIsf = if (dataset.settings.useDynamicSensitivity) (1800.0 / medianTdd).coerceIn(18.0, 90.0) else (sampleProf?.isfMgdl ?: 45.0)
            val nomCsf = if (sampleProf != null && sampleProf.icGramsPerU > 0.0) (nomIsf / sampleProf.icGramsPerU).coerceIn(2.5, 12.0) else 5.5

            val primaryFit = BodyIdentifier.fitPem(allFeatures, nominalIsfMgdl = nomIsf, nominalCsfMgdlPerG = nomCsf)
            val stressFit = BodyIdentifier.fitStressPlantAt(
                nights = allFeatures,
                targetIsfMgdl = 26.5,
                targetSgPerMin = 0.0016,
                primaryParams = primaryFit.params
            )
            val manualCorrModel = ManualCorrectionModel.fit(ManualCorrectionModel.extractTrainingRows(nights, dataset))
            val rescuePolicy: RescuePolicy = AwakeTrendAwareRescuePolicy.default()

            fun eveningCarbs(n: NightRecord): Double =
                n.mealEvents.filter { it.timestampMs < n.sleepStartMs }.sumOf { it.carbsGrams }
            val medianEveCarbs = Gate0Scorer.quantile(nights.map { eveningCarbs(it) }, 0.50)

            fun buildResidualPools(fit: BodyFitResult): Pair<List<DoubleArray>, List<DoubleArray>> {
                val allR = nights.indices.map { fit.cleanedResidualsByNight[it]!! }
                val heavy = nights.indices.filter { eveningCarbs(nights[it]) > medianEveCarbs }.map { fit.cleanedResidualsByNight[it]!! }.ifEmpty { allR }
                val light = nights.indices.filter { eveningCarbs(nights[it]) <= medianEveCarbs }.map { fit.cleanedResidualsByNight[it]!! }.ifEmpty { allR }
                return heavy to light
            }

            val (priHeavyRes, priLightRes) = buildResidualPools(primaryFit)
            val (strHeavyRes, strLightRes) = buildResidualPools(stressFit)

            val baseSchedule = dataset.allProfileSwitches.lastOrNull()?.baseSchedule
                ?: error("Missing base profile schedule in replay dataset")
            val catalogPolicies = if (stage.equals("B", ignoreCase = true)) {
                TournamentPolicyCatalog.buildStageB(dataset.settings, baseSchedule)
            } else {
                TournamentPolicyCatalog.buildStageA(dataset.settings, baseSchedule)
            }
            val policies = if (selectedPolicyNames != null) {
                catalogPolicies.filter { it.name in selectedPolicyNames || it.name == "P0" }
            } else {
                catalogPolicies
            }

            val podNightIndices = nights.indices.filter { idx ->
                val n = nights[idx]
                n.siteChangesInEveningMs.isNotEmpty() || n.inPostPodWindow.any { it }
            }

            val telemetry = mutableListOf<N100PolicyTelemetry>()
            var totalRolloutsRun = 0

            data class PolicyPlantRun(
                val titrMat: Array<DoubleArray>,
                val pureTitrMat: Array<DoubleArray>,
                val l1Mat: Array<DoubleArray>,
                val pureL1Mat: Array<DoubleArray>,
                val l2Mat: Array<DoubleArray>,
                val pureL2Mat: Array<DoubleArray>,
                val alarm42Mat: Array<DoubleArray>,
                val rescueCntMat: Array<DoubleArray>,
                val band56Mat: Array<DoubleArray>,
                val wakeupMmolList: List<Double>,
                val cvMat: Array<DoubleArray>,
                val insMat: Array<DoubleArray>,
                val smbMat: Array<DoubleArray>,
                val agpSlotsMmol: Array<MutableList<Double>>
            )

            // Pre-draw outer body parameters UP FRONT (strict CRN: zero policy-dependent PRNG desync!)
            val priBodyDraws = Array(outerDrawsPrimary) { b -> primaryFit.samplePosterior(seed, b) }
            val strBodyDraws = Array(outerDrawsStress) { stressFit.params }
            val priDrawResiduals = Array(priBodyDraws.size) { b ->
                BodyIdentifier.deconvolveResidualsForParams(allFeatures, priBodyDraws[b], primaryFit.adjustedDeltasByNight)
            }
            val strDrawResiduals = Array(strBodyDraws.size) { b ->
                BodyIdentifier.deconvolveResidualsForParams(allFeatures, strBodyDraws[b], stressFit.adjustedDeltasByNight)
            }

            fun executePolicyOnPlant(
                policy: PolicyConfig,
                plantLabel: String,
                bodyDraws: Array<BodyModelParams>,
                drawResiduals: Array<Map<Int, DoubleArray>>,
                heavyRes: List<DoubleArray>,
                lightRes: List<DoubleArray>,
                plantSeedOffset: Long
            ): PolicyPlantRun {
                val bCount = bodyDraws.size
                val mCount = innerReplicates.coerceAtLeast(1)
                val nCount = nights.size
                val nTasks = bCount * nCount
                val t0 = System.nanoTime()
                val effSeed = seed + plantSeedOffset

                data class CellOut(
                    val b: Int,
                    val n: Int,
                    val titr: Double,
                    val pureTitr: Double,
                    val l1: Double,
                    val pureL1: Double,
                    val l2: Double,
                    val pureL2: Double,
                    val alarm42: Double,
                    val rescues: Double,
                    val band56: Double,
                    val wakeupsMmol: DoubleArray,
                    val cv: Double,
                    val ins: Double,
                    val smb: Double,
                    val agpMmol: List<DoubleArray>
                )

                val cells = pool.submit<List<CellOut>> {
                    IntStream.range(0, nTasks).parallel().mapToObj { taskIdx ->
                        val b = taskIdx / nCount
                        val n = taskIdx % nCount
                        val ctx = allContexts[n]
                        val resPool = if (eveningCarbs(ctx.night) > medianEveCarbs) heavyRes else lightRes
                        var titrAcc = 0.0; var pureTitrAcc = 0.0
                        var l1Acc = 0.0; var pureL1Acc = 0.0
                        var l2Acc = 0.0; var pureL2Acc = 0.0
                        var alAcc = 0.0; var rescAcc = 0.0
                        var b56Acc = 0.0; var cvAcc = 0.0
                        var insAcc = 0.0; var smbAcc = 0.0
                        val wakes = DoubleArray(mCount)
                        val agps = ArrayList<DoubleArray>(mCount)

                        for (m in 0 until mCount) {
                            val matchedTraj = if (residualPairingMode == ResidualPairingMode.NIGHT_MATCHED) {
                                drawResiduals[b][ctx.night.nightIndex]
                            } else null
                            val resTraj = matchedTraj ?: run {
                                val uRes = Philox32.uniform01(effSeed, b, m, n, 0, CH_TOURN_RESIDUAL)
                                val rIdx = (uRes * resPool.size).toInt().coerceIn(0, resPool.size - 1)
                                resPool[rIdx]
                            }
                            val roll = ClosedLoopSimulator.simulateEvening(
                                ctx = ctx,
                                bodyParams = bodyDraws[b],
                                residualTrajectory = resTraj,
                                manualCorrModel = manualCorrModel,
                                rescuePolicy = rescuePolicy,
                                policy = policy,
                                seed = effSeed,
                                outerIdx = b,
                                innerIdx = m,
                                nightSlot = n,
                                carbErrorSigma = 0.15
                            )
                            val met = roll.metrics
                            titrAcc += met.titrPct
                            pureTitrAcc += met.pureSleepTitrPct
                            l1Acc += if (met.hasL1Hypo) 100.0 else 0.0
                            pureL1Acc += if (met.pureSleepHasL1Hypo) 100.0 else 0.0
                            l2Acc += if (met.hasL2Hypo) 100.0 else 0.0
                            pureL2Acc += if (met.pureSleepHasL2Hypo) 100.0 else 0.0
                            alAcc += if (met.hasXdripAlarm42) 100.0 else 0.0
                            rescAcc += roll.syntheticRescueCount.toDouble()
                            b56Acc += met.band5to6Pct
                            wakes[m] = met.wakeupBgMgdl / Constants.MMOLL_TO_MGDL
                            cvAcc += met.overnightCvPct
                            insAcc += met.totalInsulinUnits
                            smbAcc += met.smbCount.toDouble()
                            agps.add(DoubleArray(16) { k -> met.halfHourlyAgpMgdl[k] / Constants.MMOLL_TO_MGDL })
                        }
                        val invM = 1.0 / mCount.toDouble()
                        CellOut(
                            b = b, n = n,
                            titr = titrAcc * invM, pureTitr = pureTitrAcc * invM,
                            l1 = l1Acc * invM, pureL1 = pureL1Acc * invM,
                            l2 = l2Acc * invM, pureL2 = pureL2Acc * invM,
                            alarm42 = alAcc * invM, rescues = rescAcc * invM,
                            band56 = b56Acc * invM, wakeupsMmol = wakes,
                            cv = cvAcc * invM, ins = insAcc * invM, smb = smbAcc * invM,
                            agpMmol = agps
                        )
                    }.toList()
                }.get()

                val rolloutsThisRun = nTasks * mCount
                totalRolloutsRun += rolloutsThisRun
                val elapsed = (System.nanoTime() - t0) / 1e9
                val rps = rolloutsThisRun / elapsed.coerceAtLeast(1e-6)
                val cumSec = (System.nanoTime() - tGlobal0) / 1e9
                val (usedMb, maxMb) = heapStatsMb()
                val rec = N100PolicyTelemetry(
                    policyName = policy.name,
                    plantLabel = plantLabel,
                    rollouts = rolloutsThisRun,
                    elapsedSec = TournamentScorer.r2(elapsed),
                    rolloutsPerSec = TournamentScorer.r2(rps),
                    msPerRolloutWall = TournamentScorer.r2(elapsed * 1000.0 / rolloutsThisRun),
                    threadsCapped = safeThreads,
                    heapUsedMb = usedMb,
                    heapMaxMb = maxMb,
                    cumulativeElapsedSec = TournamentScorer.r2(cumSec)
                )
                telemetry.add(rec)
                println("[N100] ${policy.name.padEnd(4)} | ${plantLabel.padEnd(7)} | $rolloutsThisRun rollouts in ${"%.1f".format(elapsed)}s = ${"%.1f".format(rps)} r/s (${"%.1f".format(rec.msPerRolloutWall)} ms/r) | Heap ${usedMb}/${maxMb} MB | Elapsed ${"%.0f".format(cumSec)}s")

                val titrMat = Array(bCount) { DoubleArray(nCount) }
                val pureTitrMat = Array(bCount) { DoubleArray(nCount) }
                val l1Mat = Array(bCount) { DoubleArray(nCount) }
                val pureL1Mat = Array(bCount) { DoubleArray(nCount) }
                val l2Mat = Array(bCount) { DoubleArray(nCount) }
                val pureL2Mat = Array(bCount) { DoubleArray(nCount) }
                val alMat = Array(bCount) { DoubleArray(nCount) }
                val rescMat = Array(bCount) { DoubleArray(nCount) }
                val b56Mat = Array(bCount) { DoubleArray(nCount) }
                val cvMat = Array(bCount) { DoubleArray(nCount) }
                val insMat = Array(bCount) { DoubleArray(nCount) }
                val smbMat = Array(bCount) { DoubleArray(nCount) }
                val wakeList = ArrayList<Double>(rolloutsThisRun)
                val agpSlots = Array<MutableList<Double>>(16) { ArrayList(rolloutsThisRun) }

                for (c in cells) {
                    titrMat[c.b][c.n] = c.titr
                    pureTitrMat[c.b][c.n] = c.pureTitr
                    l1Mat[c.b][c.n] = c.l1
                    pureL1Mat[c.b][c.n] = c.pureL1
                    l2Mat[c.b][c.n] = c.l2
                    pureL2Mat[c.b][c.n] = c.pureL2
                    alMat[c.b][c.n] = c.alarm42
                    rescMat[c.b][c.n] = c.rescues
                    b56Mat[c.b][c.n] = c.band56
                    cvMat[c.b][c.n] = c.cv
                    insMat[c.b][c.n] = c.ins
                    smbMat[c.b][c.n] = c.smb
                    for (w in c.wakeupsMmol) if (!w.isNaN()) wakeList.add(w)
                    for (arr in c.agpMmol) {
                        for (k in 0..15) if (!arr[k].isNaN()) agpSlots[k].add(arr[k])
                    }
                }
                return PolicyPlantRun(
                    titrMat, pureTitrMat, l1Mat, pureL1Mat, l2Mat, pureL2Mat,
                    alMat, rescMat, b56Mat, wakeList, cvMat, insMat, smbMat, agpSlots
                )
            }

            // Execute Primary & Stress runs for all policies (P0 first!)
            val priRuns = LinkedHashMap<String, PolicyPlantRun>()
            val strRuns = LinkedHashMap<String, PolicyPlantRun>()
            for (pol in policies) {
                priRuns[pol.name] = executePolicyOnPlant(pol, "Primary", priBodyDraws, priDrawResiduals, priHeavyRes, priLightRes, plantSeedOffset = 0L)
                strRuns[pol.name] = executePolicyOnPlant(pol, "Stress", strBodyDraws, strDrawResiduals, strHeavyRes, strLightRes, plantSeedOffset = 500_000L)
            }

            // Evaluate Stress Plant P0 Calibration Sanity Check (Claude #3!)
            val strP0 = strRuns["P0"]!!
            val obsInsMean = nights.map { it.observedMetrics.totalInsulinUnits }.average()
            val obsSmbMean = nights.map { it.observedMetrics.smbCount.toDouble() }.average()
            val obsAgpMed = nights.flatMap { it.observedMetrics.halfHourlyAgpMgdl }.filter { !it.isNaN() }
                .let { Gate0Scorer.quantile(it, 0.50) / Constants.MMOLL_TO_MGDL }
            val strP0Ins = strP0.insMat.flatMap { it.toList() }.average()
            val strP0Smb = strP0.smbMat.flatMap { it.toList() }.average()
            val strP0AgpAll = strP0.agpSlotsMmol.flatMap { it }
            val strP0Med = Gate0Scorer.quantile(strP0AgpAll, 0.50)
            val strP0L1 = strP0.l1Mat.flatMap { it.toList() }.average()
            val insRelDiff = abs(strP0Ins - obsInsMean) / obsInsMean.coerceAtLeast(1.0)
            val medDiff = abs(strP0Med - obsAgpMed)
            val stressClass = if (insRelDiff <= 0.15 && medDiff <= 0.80) {
                "CALIBRATED_ALTERNATE_TWIN"
            } else {
                "CONSERVATIVE_HIGH_SENS_BOUND"
            }
            val stressCal = StressPlantCalibrationReport(
                stressIsfRefMgdl = stressFit.params.isfTrueMgdlPerU,
                stressSgPerMin = stressFit.params.sgPerMin,
                stressCsfFast = TournamentScorer.r2(stressFit.params.csfTrueMgdlPerG),
                stressCsfSlow = TournamentScorer.r2(stressFit.params.csfSlowMgdlPerG),
                pem6hRmseMgdl = TournamentScorer.r2(stressFit.pem6hRmseMgdl),
                obsInsulinU = TournamentScorer.r2(obsInsMean),
                stressP0InsulinU = TournamentScorer.r2(strP0Ins),
                obsSmbCount = TournamentScorer.r2(obsSmbMean),
                stressP0SmbCount = TournamentScorer.r2(strP0Smb),
                obsOvernightMedianMmol = TournamentScorer.r2(obsAgpMed),
                stressP0OvernightMedianMmol = TournamentScorer.r2(strP0Med),
                stressP0L1Pct = TournamentScorer.r2(strP0L1),
                classification = stressClass
            )

            // Post-exercise sleep ISF sensitivity sweep (1.15x and 1.30x)
            val exerciseSweep = mutableListOf<ExerciseSweepRow>()
            val exBodies = Array(min(16, outerDrawsPrimary)) { b -> priBodyDraws[b] }
            val exResiduals = Array(exBodies.size) { b -> priDrawResiduals[b] }
            val exCandidates = if (stage.equals("B", ignoreCase = true)) {
                listOf("P0", "P6", "P6_run90", "P6_run85")
            } else {
                listOf("P0", "P2a", "P2b")
            }
            for (pName in exCandidates) {
                val basePol = policies.find { it.name == pName } ?: continue
                // Add 1.0x from already-computed primary run
                val baseRun = priRuns[pName]!!
                exerciseSweep.add(
                    ExerciseSweepRow(
                        policyName = pName,
                        sleepIsfMultiplier = 1.0,
                        titrPctMean = TournamentScorer.r2(baseRun.titrMat.flatMap { it.toList() }.average()),
                        l1RatePctMean = TournamentScorer.r2(baseRun.l1Mat.flatMap { it.toList() }.average()),
                        l2RatePctMean = TournamentScorer.r2(baseRun.l2Mat.flatMap { it.toList() }.average()),
                        xdripAlarm42PctMean = TournamentScorer.r2(baseRun.alarm42Mat.flatMap { it.toList() }.average()),
                        wakeupP50Mmol = TournamentScorer.r2(Gate0Scorer.quantile(baseRun.wakeupMmolList, 0.50))
                    )
                )
                for (mult in listOf(1.15, 1.30)) {
                    val exPol = basePol.copy(name = "${pName}@${mult}x", sleepIsfMultiplier = mult)
                    val exRun = executePolicyOnPlant(exPol, "Ex${mult}x", exBodies, exResiduals, priHeavyRes, priLightRes, plantSeedOffset = 800_000L)
                    exerciseSweep.add(
                        ExerciseSweepRow(
                            policyName = pName,
                            sleepIsfMultiplier = mult,
                            titrPctMean = TournamentScorer.r2(exRun.titrMat.flatMap { it.toList() }.average()),
                            l1RatePctMean = TournamentScorer.r2(exRun.l1Mat.flatMap { it.toList() }.average()),
                            l2RatePctMean = TournamentScorer.r2(exRun.l2Mat.flatMap { it.toList() }.average()),
                            xdripAlarm42PctMean = TournamentScorer.r2(exRun.alarm42Mat.flatMap { it.toList() }.average()),
                            wakeupP50Mmol = TournamentScorer.r2(Gate0Scorer.quantile(exRun.wakeupMmolList, 0.50))
                        )
                    )
                }
            }

            // Score all policies vs P0 + Holm-Bonferroni correction across non-P0 contestants
            val priP0 = priRuns["P0"]!!
            val timeLabels = (0..15).map { k ->
                val totMin = k * 30
                "${(totMin / 60).toString().padStart(2, '0')}:${(totMin % 60).toString().padStart(2, '0')}"
            }

            val prelimScores = policies.mapIndexed { idx, pol ->
                val pr = priRuns[pol.name]!!
                val sr = strRuns[pol.name]!!
                val bootSeed = seed + idx * 1000L

                val dTitr = TournamentScorer.pairedClusterBootstrap(pr.titrMat, priP0.titrMat, bootSeed + 1)
                val dPureTitr = TournamentScorer.pairedClusterBootstrap(pr.pureTitrMat, priP0.pureTitrMat, bootSeed + 2)
                val dL1 = TournamentScorer.pairedClusterBootstrap(pr.l1Mat, priP0.l1Mat, bootSeed + 3)
                val dPureL1 = TournamentScorer.pairedClusterBootstrap(pr.pureL1Mat, priP0.pureL1Mat, bootSeed + 4)
                val dL2 = TournamentScorer.pairedClusterBootstrap(pr.l2Mat, priP0.l2Mat, bootSeed + 5)
                val dPureL2 = TournamentScorer.pairedClusterBootstrap(pr.pureL2Mat, priP0.pureL2Mat, bootSeed + 6)
                val dAl42 = TournamentScorer.pairedClusterBootstrap(pr.alarm42Mat, priP0.alarm42Mat, bootSeed + 7)
                val dB56 = TournamentScorer.pairedClusterBootstrap(pr.band56Mat, priP0.band56Mat, bootSeed + 8)

                val sdTitr = TournamentScorer.pairedClusterBootstrap(sr.titrMat, strP0.titrMat, bootSeed + 11)
                val sdL1 = TournamentScorer.pairedClusterBootstrap(sr.l1Mat, strP0.l1Mat, bootSeed + 12)
                val sdL2 = TournamentScorer.pairedClusterBootstrap(sr.l2Mat, strP0.l2Mat, bootSeed + 13)

                // Probability that ΔL1 > +3.0 pp (pre-specified MCID!) across outer draws
                val bDrawsL1Diff = pr.l1Mat.indices.map { b ->
                    pr.l1Mat[b].average() - priP0.l1Mat[b].average()
                }
                val probHarm3 = bDrawsL1Diff.count { it > 3.0 }.toDouble() / bDrawsL1Diff.size.coerceAtLeast(1)

                val nightDeltaTitr = nights.indices.map { n ->
                    val pMean = pr.titrMat.indices.map { b -> pr.titrMat[b][n] }.average()
                    val p0Mean = priP0.titrMat.indices.map { b -> priP0.titrMat[b][n] }.average()
                    TournamentScorer.r2(pMean - p0Mean)
                }
                val nightDeltaL1 = nights.indices.map { n ->
                    val pMean = pr.l1Mat.indices.map { b -> pr.l1Mat[b][n] }.average()
                    val p0Mean = priP0.l1Mat.indices.map { b -> priP0.l1Mat[b][n] }.average()
                    TournamentScorer.r2(pMean - p0Mean)
                }

                val podTitrDelta = if (podNightIndices.isNotEmpty()) {
                    TournamentScorer.r2(podNightIndices.map { nightDeltaTitr[it] }.average())
                } else 0.0
                val podL1Delta = if (podNightIndices.isNotEmpty()) {
                    TournamentScorer.r2(podNightIndices.map { nightDeltaL1[it] }.average())
                } else 0.0

                val agpCurve = (0..15).map { k ->
                    PolicyAgpPoint(
                        timeLabel = timeLabels[k],
                        p10Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.agpSlotsMmol[k], 0.10)),
                        p50Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.agpSlotsMmol[k], 0.50)),
                        p90Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.agpSlotsMmol[k], 0.90))
                    )
                }

                val verdict = if (pol.name == "P0") "BASELINE" else TournamentScorer.classifyVerdict(
                    primaryDeltaTitrPp = dTitr.mean,
                    primaryDeltaL2Upper90Pp = dL2.p95,
                    primaryPureSleepDeltaL2Upper90Pp = dPureL2.p95,
                    stressDeltaL2Upper90Pp = sdL2.p95,
                    stressDeltaL1MeanPp = sdL1.mean,
                    primaryDeltaL1MeanPp = dL1.mean
                )

                PolicyTournamentScore(
                    name = pol.name,
                    description = TournamentPolicyCatalog.descriptions[pol.name] ?: pol.name,
                    verdict = verdict,
                    holmAdjustedPValue = if (pol.name == "P0") 1.0 else dTitr.twoSidedPValue,
                    titrPctMean = TournamentScorer.r2(pr.titrMat.flatMap { it.toList() }.average()),
                    pureSleepTitrPctMean = TournamentScorer.r2(pr.pureTitrMat.flatMap { it.toList() }.average()),
                    l1RatePctMean = TournamentScorer.r2(pr.l1Mat.flatMap { it.toList() }.average()),
                    pureSleepL1RatePctMean = TournamentScorer.r2(pr.pureL1Mat.flatMap { it.toList() }.average()),
                    l2RatePctMean = TournamentScorer.r2(pr.l2Mat.flatMap { it.toList() }.average()),
                    pureSleepL2RatePctMean = TournamentScorer.r2(pr.pureL2Mat.flatMap { it.toList() }.average()),
                    xdripAlarm42PctMean = TournamentScorer.r2(pr.alarm42Mat.flatMap { it.toList() }.average()),
                    rescuesPerNightMean = TournamentScorer.r2(pr.rescueCntMat.flatMap { it.toList() }.average()),
                    band5to6PctMean = TournamentScorer.r2(pr.band56Mat.flatMap { it.toList() }.average()),
                    wakeup0700P10Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.wakeupMmolList, 0.10)),
                    wakeup0700P50Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.wakeupMmolList, 0.50)),
                    wakeup0700P90Mmol = TournamentScorer.r2(Gate0Scorer.quantile(pr.wakeupMmolList, 0.90)),
                    overnightCvPctMean = TournamentScorer.r2(pr.cvMat.flatMap { it.toList() }.average()),
                    totalInsulinUnitsMean = TournamentScorer.r2(pr.insMat.flatMap { it.toList() }.average()),
                    smbCountMean = TournamentScorer.r2(pr.smbMat.flatMap { it.toList() }.average()),
                    deltaTitrPp = dTitr,
                    deltaPureSleepTitrPp = dPureTitr,
                    deltaL1Pp = dL1,
                    deltaPureSleepL1Pp = dPureL1,
                    deltaL2Pp = dL2,
                    deltaPureSleepL2Pp = dPureL2,
                    deltaXdripAlarm42Pp = dAl42,
                    deltaBand5to6Pp = dB56,
                    probL1HarmOver3Pp = TournamentScorer.r2(probHarm3),
                    podSubgroupNights = podNightIndices.size,
                    podSubgroupDeltaTitrPp = podTitrDelta,
                    podSubgroupDeltaL1Pp = podL1Delta,
                    stressTitrPctMean = TournamentScorer.r2(sr.titrMat.flatMap { it.toList() }.average()),
                    stressL1RatePctMean = TournamentScorer.r2(sr.l1Mat.flatMap { it.toList() }.average()),
                    stressL2RatePctMean = TournamentScorer.r2(sr.l2Mat.flatMap { it.toList() }.average()),
                    stressDeltaTitrPp = sdTitr,
                    stressDeltaL1Pp = sdL1,
                    stressDeltaL2Pp = sdL2,
                    nightPairedDeltaTitrPp = nightDeltaTitr,
                    nightPairedDeltaL1Pp = nightDeltaL1,
                    halfHourlyAgp = agpCurve
                )
            }

            // Apply Holm-Bonferroni across all non-P0 contestants
            val nonP0Indices = prelimScores.indices.filter { prelimScores[it].name != "P0" }
            val holmP = TournamentScorer.holmBonferroni(nonP0Indices.map { prelimScores[it].deltaTitrPp.twoSidedPValue })
            val finalScores = prelimScores.toMutableList()
            for (k in nonP0Indices.indices) {
                val idx = nonP0Indices[k]
                finalScores[idx] = finalScores[idx].copy(holmAdjustedPValue = holmP[k])
            }

            val totalElapsedSec = (System.nanoTime() - tGlobal0) / 1e9
            val overallRps = totalRolloutsRun / totalElapsedSec.coerceAtLeast(1e-6)
            val report = TournamentReport(
                stage = stage,
                seed = seed,
                numNights = nights.size,
                outerDrawsPrimary = outerDrawsPrimary,
                residualPairingMode = residualPairingMode.name,
                outerDrawsStress = outerDrawsStress,
                innerReplicates = innerReplicates,
                threadsCapped = safeThreads,
                totalRollouts = totalRolloutsRun,
                totalElapsedSec = TournamentScorer.r2(totalElapsedSec),
                overallRolloutsPerSec = TournamentScorer.r2(overallRps),
                primaryBodyParams = primaryFit.params,
                stressCalibration = stressCal,
                scores = finalScores,
                exerciseSweep = exerciseSweep,
                n100Telemetry = telemetry
            )
            if (outPath != null) {
                val outFile = File(outPath)
                outFile.parentFile?.mkdirs()
                outFile.writeText(json.encodeToString(report))
            }
            return report
        } finally {
            pool.shutdown()
        }
    }
}

@Serializable
data class DaytimeSliceMetrics(
    val meanMmol: Double,
    val tirPct: Double,
    val titrPct: Double,
    val timeAbove10Pct: Double,
    val hasL1Hypo: Boolean,
    val hasL2Hypo: Boolean,
    val hasXdripAlarm42: Boolean
)

@Serializable
data class DaytimePolicyReport(
    val numDays: Int,
    val outerDraws: Int,
    val elapsedSec: Double,
    val rolloutsPerSec: Double,
    // Calibration check: Actual Observed 08:00-18:00 vs Simulated P0
    val obsMeanMmol: Double,
    val simP0MeanMmol: Double,
    val simP5aMeanMmol: Double,
    val obsTirPct: Double,
    val simP0TirPct: Double,
    val simP5aTirPct: Double,
    val obsTitrPct: Double,
    val simP0TitrPct: Double,
    val simP5aTitrPct: Double,
    val obsTimeAbove10Pct: Double,
    val simP0TimeAbove10Pct: Double,
    val simP5aTimeAbove10Pct: Double,
    val obsL1DaysPct: Double,
    val simP0L1DaysPct: Double,
    val simP5aL1DaysPct: Double,
    val obsAlarm42DaysPct: Double,
    val simP0Alarm42DaysPct: Double,
    val simP5aAlarm42DaysPct: Double,
    val obsTotalInsulinU: Double,
    val simP0TotalInsulinU: Double,
    val simP5aTotalInsulinU: Double,
    // Paired Deltas (P5a - P0) with 90% Cluster-Bootstrap CI
    val deltaTirPp: BootstrapInterval,
    val deltaTitrPp: BootstrapInterval,
    val deltaTimeAbove10Pp: BootstrapInterval,
    val deltaL1DaysPp: BootstrapInterval,
    val deltaAlarm42DaysPp: BootstrapInterval,
    val hourlyMedianP0Mmol: List<Double>,
    val hourlyMedianP5aMmol: List<Double>,
    val hourlyMedianObsMmol: List<Double>
)

object DaytimeCheckRunner {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private const val DAY_START_STEP = 24 // 08:00 (2h warmup after 06:00 start!)
    private const val DAY_END_STEP = 144  // 18:00 (10h daytime window)
    private const val HIGH_10_MGDL = 10.0 * Constants.MMOLL_TO_MGDL
    private const val CH_DAY_RES = 801

    fun summarizeDaytime08to18(cgmGridMgdl: DoubleArray): DaytimeSliceMetrics {
        val slice = cgmGridMgdl.copyOfRange(DAY_START_STEP, min(cgmGridMgdl.size, DAY_END_STEP + 1))
        val valid = slice.filter { !it.isNaN() }
        val meanMmol = if (valid.isNotEmpty()) valid.average() / Constants.MMOLL_TO_MGDL else Double.NaN
        val tir = if (valid.isNotEmpty()) 100.0 * valid.count { it in NightMetricsCalculator.L1_MGDL..HIGH_10_MGDL } / valid.size else Double.NaN
        val titr = if (valid.isNotEmpty()) 100.0 * valid.count { it in NightMetricsCalculator.L1_MGDL..NightMetricsCalculator.TITR_HIGH_MGDL } / valid.size else Double.NaN
        val above10 = if (valid.isNotEmpty()) 100.0 * valid.count { it > HIGH_10_MGDL } / valid.size else Double.NaN
        val hasL1 = NightMetricsCalculator.hasSustainedHypo(slice, NightMetricsCalculator.L1_MGDL, 3)
        val hasL2 = NightMetricsCalculator.hasSustainedHypo(slice, NightMetricsCalculator.L2_MGDL, 3)
        val hasAl42 = valid.any { it < NightMetricsCalculator.XDRIP_ALARM_42_MGDL }
        return DaytimeSliceMetrics(meanMmol, tir, titr, above10, hasL1, hasL2, hasAl42)
    }

    fun runP0vsP5aDaytime(
        replayPath: String,
        outPath: String?,
        outerDraws: Int = 16,
        threads: Int = 3,
        seed: Long = 20261220L,
        residualPairingMode: ResidualPairingMode = ResidualPairingMode.NIGHT_MATCHED,
        biometricsPath: String? = null
    ): DaytimePolicyReport {
        val t0 = System.nanoTime()
        val safeThreads = threads.coerceIn(1, 3)
        val pool = ForkJoinPool(safeThreads)
        try {
            val dataset = NightDatasetBuilder.loadFromReplayFile(
                replayPath,
                numNights = 28,
                startHourLocal = 6,
                biometricsPath = biometricsPath
            )
            val days = dataset.nights
            val features = pool.submit<List<BodyNightFeatures>> {
                IntStream.range(0, days.size).parallel().mapToObj { PlantKernels.buildNightFeatures(days[it], dataset) }.toList().sortedBy { it.nightIndex }
            }.get()
            val contexts = pool.submit<List<PreparedNightContext>> {
                IntStream.range(0, days.size).parallel().mapToObj { ClosedLoopSimulator.prepareNightContext(days[it], dataset) }.toList().sortedBy { it.night.nightIndex }
            }.get()

            val tdd7dList = days.mapNotNull { dataset.tddEngine.computeFivePartAt(it.startMs)?.tdd7d }.filter { it > 10.0 }
            val medianTdd = if (tdd7dList.isNotEmpty()) Gate0Scorer.quantile(tdd7dList, 0.50) else 50.0
            val nomIsf = (1800.0 / medianTdd).coerceIn(18.0, 90.0)
            val sampleProf = dataset.profileTimeline.resolveAt(days.last().startMs)
            val nomCsf = if (sampleProf != null && sampleProf.icGramsPerU > 0.0) (nomIsf / sampleProf.icGramsPerU).coerceIn(2.5, 12.0) else 5.5

            val bodyFit = BodyIdentifier.fitPem(features, nominalIsfMgdl = nomIsf, nominalCsfMgdlPerG = nomCsf)
            val corrModel = ManualCorrectionModel.fit(ManualCorrectionModel.extractTrainingRows(days, dataset))
            val rescuePolicy: RescuePolicy = AwakeTrendAwareRescuePolicy.default()
            val allRes = days.indices.map { bodyFit.cleanedResidualsByNight[it]!! }
            val bodyDraws = Array(outerDraws) { b -> bodyFit.samplePosterior(seed, b) }
            val drawResiduals = Array(outerDraws) { b ->
                BodyIdentifier.deconvolveResidualsForParams(features, bodyDraws[b], bodyFit.adjustedDeltasByNight)
            }

            data class DayRunOut(
                val tirMat: Array<DoubleArray>,
                val titrMat: Array<DoubleArray>,
                val hi10Mat: Array<DoubleArray>,
                val l1Mat: Array<DoubleArray>,
                val al42Mat: Array<DoubleArray>,
                val meanMat: Array<DoubleArray>,
                val insMat: Array<DoubleArray>,
                val hourlyMedians: List<Double>
            )

            fun runPol(pol: PolicyConfig): DayRunOut {
                val nTasks = outerDraws * days.size
                val cells = pool.submit<List<Triple<Int, Int, EveningRolloutResult>>> {
                    IntStream.range(0, nTasks).parallel().mapToObj { idx ->
                        val b = idx / days.size
                        val d = idx % days.size
                        val resTraj = if (residualPairingMode == ResidualPairingMode.NIGHT_MATCHED) {
                            drawResiduals[b][contexts[d].night.nightIndex] ?: allRes[d]
                        } else {
                            val uRes = Philox32.uniform01(seed, b, 0, d, 0, CH_DAY_RES)
                            val rIdx = (uRes * allRes.size).toInt().coerceIn(0, allRes.size - 1)
                            allRes[rIdx]
                        }
                        val roll = ClosedLoopSimulator.simulateEvening(
                            ctx = contexts[d],
                            bodyParams = bodyDraws[b],
                            residualTrajectory = resTraj,
                            manualCorrModel = corrModel,
                            rescuePolicy = rescuePolicy,
                            policy = pol,
                            seed = seed,
                            outerIdx = b,
                            innerIdx = 0,
                            nightSlot = d,
                            carbErrorSigma = 0.15
                        )
                        Triple(b, d, roll)
                    }.toList()
                }.get()

                val tirMat = Array(outerDraws) { DoubleArray(days.size) }
                val titrMat = Array(outerDraws) { DoubleArray(days.size) }
                val hi10Mat = Array(outerDraws) { DoubleArray(days.size) }
                val l1Mat = Array(outerDraws) { DoubleArray(days.size) }
                val al42Mat = Array(outerDraws) { DoubleArray(days.size) }
                val meanMat = Array(outerDraws) { DoubleArray(days.size) }
                val insMat = Array(outerDraws) { DoubleArray(days.size) }
                // 11 hourly points 08:00, 09:00, ..., 18:00 (steps 24, 36, ..., 144)
                val hrSlots = Array<MutableList<Double>>(11) { ArrayList(nTasks) }

                for ((b, d, roll) in cells) {
                    val dm = summarizeDaytime08to18(roll.simCgmMgdl)
                    tirMat[b][d] = dm.tirPct
                    titrMat[b][d] = dm.titrPct
                    hi10Mat[b][d] = dm.timeAbove10Pct
                    l1Mat[b][d] = if (dm.hasL1Hypo) 100.0 else 0.0
                    al42Mat[b][d] = if (dm.hasXdripAlarm42) 100.0 else 0.0
                    meanMat[b][d] = dm.meanMmol
                    insMat[b][d] = roll.metrics.totalInsulinUnits
                    for (h in 0..10) {
                        val v = roll.simCgmMgdl[DAY_START_STEP + h * 12] / Constants.MMOLL_TO_MGDL
                        if (!v.isNaN()) hrSlots[h].add(v)
                    }
                }
                val hrMed = (0..10).map { h -> TournamentScorer.r2(Gate0Scorer.quantile(hrSlots[h], 0.50)) }
                return DayRunOut(tirMat, titrMat, hi10Mat, l1Mat, al42Mat, meanMat, insMat, hrMed)
            }

            val p0Out = runPol(PolicyConfig("P0"))
            val p5aOut = runPol(PolicyConfig("P5a", overrideDynIsfAdjustSensitivity = false))

            val obsSlices = days.map { summarizeDaytime08to18(it.cgmGridMgdl) }
            val obsHrMed = (0..10).map { h ->
                val step = DAY_START_STEP + h * 12
                val pts = days.map { it.cgmGridMgdl[step] / Constants.MMOLL_TO_MGDL }.filter { !it.isNaN() }
                TournamentScorer.r2(Gate0Scorer.quantile(pts, 0.50))
            }

            val elapsed = (System.nanoTime() - t0) / 1e9
            val totRoll = outerDraws * days.size * 2
            val report = DaytimePolicyReport(
                numDays = days.size,
                outerDraws = outerDraws,
                elapsedSec = TournamentScorer.r2(elapsed),
                rolloutsPerSec = TournamentScorer.r2(totRoll / elapsed.coerceAtLeast(1e-6)),
                obsMeanMmol = TournamentScorer.r2(obsSlices.map { it.meanMmol }.filter { !it.isNaN() }.average()),
                simP0MeanMmol = TournamentScorer.r2(p0Out.meanMat.flatMap { it.toList() }.average()),
                simP5aMeanMmol = TournamentScorer.r2(p5aOut.meanMat.flatMap { it.toList() }.average()),
                obsTirPct = TournamentScorer.r2(obsSlices.map { it.tirPct }.filter { !it.isNaN() }.average()),
                simP0TirPct = TournamentScorer.r2(p0Out.tirMat.flatMap { it.toList() }.average()),
                simP5aTirPct = TournamentScorer.r2(p5aOut.tirMat.flatMap { it.toList() }.average()),
                obsTitrPct = TournamentScorer.r2(obsSlices.map { it.titrPct }.filter { !it.isNaN() }.average()),
                simP0TitrPct = TournamentScorer.r2(p0Out.titrMat.flatMap { it.toList() }.average()),
                simP5aTitrPct = TournamentScorer.r2(p5aOut.titrMat.flatMap { it.toList() }.average()),
                obsTimeAbove10Pct = TournamentScorer.r2(obsSlices.map { it.timeAbove10Pct }.filter { !it.isNaN() }.average()),
                simP0TimeAbove10Pct = TournamentScorer.r2(p0Out.hi10Mat.flatMap { it.toList() }.average()),
                simP5aTimeAbove10Pct = TournamentScorer.r2(p5aOut.hi10Mat.flatMap { it.toList() }.average()),
                obsL1DaysPct = TournamentScorer.r2(100.0 * obsSlices.count { it.hasL1Hypo } / obsSlices.size),
                simP0L1DaysPct = TournamentScorer.r2(p0Out.l1Mat.flatMap { it.toList() }.average()),
                simP5aL1DaysPct = TournamentScorer.r2(p5aOut.l1Mat.flatMap { it.toList() }.average()),
                obsAlarm42DaysPct = TournamentScorer.r2(100.0 * obsSlices.count { it.hasXdripAlarm42 } / obsSlices.size),
                simP0Alarm42DaysPct = TournamentScorer.r2(p0Out.al42Mat.flatMap { it.toList() }.average()),
                simP5aAlarm42DaysPct = TournamentScorer.r2(p5aOut.al42Mat.flatMap { it.toList() }.average()),
                obsTotalInsulinU = TournamentScorer.r2(days.map { it.observedMetrics.totalInsulinUnits }.average()),
                simP0TotalInsulinU = TournamentScorer.r2(p0Out.insMat.flatMap { it.toList() }.average()),
                simP5aTotalInsulinU = TournamentScorer.r2(p5aOut.insMat.flatMap { it.toList() }.average()),
                deltaTirPp = TournamentScorer.pairedClusterBootstrap(p5aOut.tirMat, p0Out.tirMat, seed + 1),
                deltaTitrPp = TournamentScorer.pairedClusterBootstrap(p5aOut.titrMat, p0Out.titrMat, seed + 2),
                deltaTimeAbove10Pp = TournamentScorer.pairedClusterBootstrap(p5aOut.hi10Mat, p0Out.hi10Mat, seed + 3),
                deltaL1DaysPp = TournamentScorer.pairedClusterBootstrap(p5aOut.l1Mat, p0Out.l1Mat, seed + 4),
                deltaAlarm42DaysPp = TournamentScorer.pairedClusterBootstrap(p5aOut.al42Mat, p0Out.al42Mat, seed + 5),
                hourlyMedianP0Mmol = p0Out.hourlyMedians,
                hourlyMedianP5aMmol = p5aOut.hourlyMedians,
                hourlyMedianObsMmol = obsHrMed
            )
            if (outPath != null) {
                File(outPath).apply { parentFile?.mkdirs(); writeText(json.encodeToString(report)) }
            }
            return report
        } finally {
            pool.shutdown()
        }
    }
}
