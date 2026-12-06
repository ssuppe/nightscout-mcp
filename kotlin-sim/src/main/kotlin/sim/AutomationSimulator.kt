package sim

import app.aaps.core.data.configuration.Constants
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class AutomationEvalState(
    val nowMs: Long,
    val timezoneId: String = "Europe/London",
    val bgMgdl: Double?,
    val deltaMgdl: Double? = null,
    val shortAvgDeltaMgdl: Double? = null,
    val longAvgDeltaMgdl: Double? = null,
    val iobUnits: Double = 0.0,
    val cobGrams: Double? = 0.0,
    val hasActiveTempTarget: Boolean = false,
    val activeProfilePercent: Int? = 100,
    val cannulaAgeHours: Double? = null,
    val lastNormalBolusAgoMin: Int? = null,
    val lastPodChangeMs: Long? = null,
    val lastSettingsExportMs: Long? = null
)

enum class AapsCompare {
    IS_LESSER,
    IS_EQUAL_OR_LESSER,
    IS_EQUAL,
    IS_EQUAL_OR_GREATER,
    IS_GREATER,
    IS_NOT_AVAILABLE;

    fun <T : Comparable<T>> check(a: T, b: T): Boolean {
        val c = a.compareTo(b)
        return when (this) {
            IS_LESSER -> c < 0
            IS_EQUAL_OR_LESSER -> c <= 0
            IS_EQUAL -> c == 0
            IS_EQUAL_OR_GREATER -> c >= 0
            IS_GREATER -> c > 0
            IS_NOT_AVAILABLE -> false
        }
    }
}

enum class AapsConnectorType {
    AND, OR, XOR;

    fun apply(a: Boolean, b: Boolean): Boolean = when (this) {
        AND -> a && b
        OR -> a || b
        XOR -> a xor b
    }
}

enum class AapsDeltaType { DELTA, SHORT_AVERAGE, LONG_AVERAGE }

sealed interface AutomationTrigger {
    fun shouldRun(state: AutomationEvalState): Boolean

    data class Connector(val type: AapsConnectorType, val children: List<AutomationTrigger>) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            if (children.isEmpty()) return true
            var acc = children[0].shouldRun(state)
            for (i in 1 until children.size) {
                acc = type.apply(acc, children[i].shouldRun(state))
            }
            return acc
        }
    }

    data class Bg(val thresholdMgdl: Double, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val g = state.bgMgdl ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            // Per TriggerBg.kt:60: compares rounded integer mg/dL
            return compare.check(g.roundToInt(), thresholdMgdl.roundToInt())
        }
    }

    data class Delta(val thresholdMgdl: Double, val deltaType: AapsDeltaType, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val v = when (deltaType) {
                AapsDeltaType.DELTA -> state.deltaMgdl
                AapsDeltaType.SHORT_AVERAGE -> state.shortAvgDeltaMgdl
                AapsDeltaType.LONG_AVERAGE -> state.longAvgDeltaMgdl
            } ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            return compare.check(v, thresholdMgdl)
        }
    }

    data class Iob(val thresholdUnits: Double, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean =
            compare.check(state.iobUnits, thresholdUnits)
    }

    data class Cob(val thresholdGrams: Double, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val c = state.cobGrams ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            return compare.check(c, thresholdGrams)
        }
    }

    data class TimeRange(val startMin: Int, val endMin: Int) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val zone = runCatching { ZoneId.of(state.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
            val z = Instant.ofEpochMilli(state.nowMs).atZone(zone)
            val cur = z.hour * 60 + z.minute
            // Per TriggerTimeRange.kt:43-44: strict inequalities
            return when {
                startMin < endMin -> startMin < cur && cur < endMin
                startMin > endMin -> startMin < cur || cur < endMin
                else -> false
            }
        }
    }

    data class RecurringTime(val targetMin: Int, val daysOfWeek: Set<DayOfWeek>) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val zone = runCatching { ZoneId.of(state.timezoneId) }.getOrElse { ZoneId.of("Europe/London") }
            val z = Instant.ofEpochMilli(state.nowMs).atZone(zone)
            if (z.dayOfWeek !in daysOfWeek) return false
            val cur = z.hour * 60 + z.minute
            return cur >= targetMin && (cur - targetMin) < 5
        }
    }

    data class TempTargetExists(val mustExist: Boolean) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean =
            if (mustExist) state.hasActiveTempTarget else !state.hasActiveTempTarget
    }

    data class ProfilePercent(val targetPct: Int, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val p = state.activeProfilePercent ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            return compare.check(p, targetPct)
        }
    }

    data class CannulaAge(val hours: Double, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val age = state.cannulaAgeHours ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            return compare.check(age, hours)
        }
    }

    data class BolusAgo(val minutesAgo: Int, val compare: AapsCompare) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val ago = state.lastNormalBolusAgoMin ?: return compare == AapsCompare.IS_NOT_AVAILABLE
            return compare.check(ago, minutesAgo)
        }
    }

    data object PodChange : AutomationTrigger {
        // Per TriggerPodChange.kt:23: true when lastSettingsExport.timestamp < lastPodChange.timestamp
        override fun shouldRun(state: AutomationEvalState): Boolean {
            val pod = state.lastPodChangeMs ?: return false
            val exp = state.lastSettingsExportMs ?: return false
            return exp < pod
        }
    }

    data class Unknown(val typeName: String) : AutomationTrigger {
        override fun shouldRun(state: AutomationEvalState): Boolean = false
    }
}

sealed interface AutomationEffect {
    data class StartTempTarget(val targetMgdl: Double, val durationMin: Int) : AutomationEffect
    data class ProfileSwitchPercent(val percentage: Int, val durationMin: Int) : AutomationEffect
    data class SetSmbEnabled(val enabled: Boolean) : AutomationEffect
    data object SettingsExport : AutomationEffect
}

sealed interface AutomationActionSpec {
    fun precondition(): AutomationTrigger? = null
    fun toEffect(): AutomationEffect?

    data class StartTempTarget(val targetMgdl: Double, val durationMin: Int) : AutomationActionSpec {
        // Per ActionStartTempTarget.kt:54
        override fun precondition(): AutomationTrigger = AutomationTrigger.TempTargetExists(mustExist = false)
        override fun toEffect(): AutomationEffect = AutomationEffect.StartTempTarget(targetMgdl, durationMin)
    }

    data class ProfileSwitchPercent(val percentage: Int, val durationMin: Int) : AutomationActionSpec {
        // Per ActionProfileSwitchPercent.kt:40
        override fun precondition(): AutomationTrigger = AutomationTrigger.ProfilePercent(100, AapsCompare.IS_EQUAL)
        override fun toEffect(): AutomationEffect = AutomationEffect.ProfileSwitchPercent(percentage, durationMin)
    }

    data class SmbChange(val enabled: Boolean) : AutomationActionSpec {
        override fun toEffect(): AutomationEffect = AutomationEffect.SetSmbEnabled(enabled)
    }

    data object SettingsExport : AutomationActionSpec {
        override fun toEffect(): AutomationEffect = AutomationEffect.SettingsExport
    }

    data object StopProcessing : AutomationActionSpec {
        override fun toEffect(): AutomationEffect? = null
    }

    data class Unsupported(val typeName: String) : AutomationActionSpec {
        override fun toEffect(): AutomationEffect? = null
    }
}

data class AutomationRuleSpec(
    val id: String,
    val title: String,
    val enabled: Boolean,
    val userAction: Boolean,
    val trigger: AutomationTrigger,
    val actions: List<AutomationActionSpec>,
    var lastRunMs: Long = Long.MIN_VALUE / 4
) {
    fun hasStopProcessing(): Boolean = actions.any { it is AutomationActionSpec.StopProcessing }

    fun cooldownElapsed(nowMs: Long): Boolean = lastRunMs <= nowMs - 5 * 60_000L

    fun preconditionsMet(state: AutomationEvalState): Boolean =
        actions.mapNotNull { it.precondition() }.all { it.shouldRun(state) }
}

/**
 * Exact Scene latch semantics per SceneAutomationApiImpl.kt:
 * - [tryStart] returns false and does nothing if [enabled] is false.
 * - [setEnabled](false) only updates the enabled flag; it does NOT stop an already running scene.
 */
class SceneLatchState(
    val id: String,
    enabled: Boolean = false,
    var activeUntilMs: Long? = null
) {
    var isEnabled: Boolean = enabled
        private set

    fun setEnabled(value: Boolean) {
        isEnabled = value
    }

    fun tryStart(nowMs: Long, durationMin: Int): Boolean {
        if (!isEnabled || durationMin <= 0) return false
        activeUntilMs = nowMs + durationMin * 60_000L
        return true
    }

    fun isRunningAt(nowMs: Long): Boolean {
        val end = activeUntilMs ?: return false
        return nowMs < end
    }
}

/**
 * Faithful AAPS 4.0.0 Automation runtime & JSON parser (AutomationEventObject + AutomationRuntime).
 */
class AutomationSimulator(val rules: List<AutomationRuleSpec>) {

    fun evaluateTick(state: AutomationEvalState): List<AutomationEffect> {
        val effects = mutableListOf<AutomationEffect>()
        for (rule in rules) {
            if (!rule.enabled || rule.userAction) continue
            val triggerTrue = rule.trigger.shouldRun(state)
            val precondTrue = rule.preconditionsMet(state)
            var ran = false
            if (rule.cooldownElapsed(state.nowMs) && triggerTrue && precondTrue) {
                ran = true
                rule.lastRunMs = state.nowMs
                for (a in rule.actions) {
                    a.toEffect()?.let { effects.add(it) }
                }
            }
            // Per AutomationRuntime.kt:590: ActionStopProcessing stops downstream rules whenever
            // the rule ran OR its conditions + preconditions are currently true (even during cooldown).
            if (rule.hasStopProcessing() && (ran || (triggerTrue && precondTrue))) {
                break
            }
        }
        return effects
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        private fun parseJsonObj(raw: String): JsonObject =
            runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse { JsonObject(emptyMap()) }

        private fun toMgdl(value: Double, units: String?): Double =
            if (units != null && units.lowercase().contains("mmol")) value * Constants.MMOLL_TO_MGDL else value

        private fun parseCompare(raw: String?): AapsCompare =
            runCatching { AapsCompare.valueOf(raw ?: "") }.getOrElse { AapsCompare.IS_EQUAL }

        private fun parseTrigger(obj: JsonObject): AutomationTrigger {
            val type = obj["type"]?.jsonPrimitive?.content ?: return AutomationTrigger.Unknown("missing")
            val data = obj["data"] as? JsonObject ?: JsonObject(emptyMap())
            return when (type) {
                "TriggerConnector" -> {
                    val ct = runCatching {
                        AapsConnectorType.valueOf(data["connectorType"]?.jsonPrimitive?.content ?: "AND")
                    }.getOrElse { AapsConnectorType.AND }
                    val list = (data["triggerList"] as? JsonArray).orEmpty().mapNotNull { el ->
                        val childObj = when (el) {
                            is JsonPrimitive -> parseJsonObj(el.content)
                            is JsonObject -> el
                            else -> null
                        }
                        childObj?.let { parseTrigger(it) }
                    }
                    AutomationTrigger.Connector(ct, list)
                }
                "TriggerBg" -> AutomationTrigger.Bg(
                    thresholdMgdl = toMgdl(
                        data["bg"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                        data["units"]?.jsonPrimitive?.content
                    ),
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerDelta" -> AutomationTrigger.Delta(
                    thresholdMgdl = toMgdl(
                        data["value"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                        data["units"]?.jsonPrimitive?.content
                    ),
                    deltaType = runCatching {
                        AapsDeltaType.valueOf(data["deltaType"]?.jsonPrimitive?.content ?: "DELTA")
                    }.getOrElse { AapsDeltaType.DELTA },
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerIob" -> AutomationTrigger.Iob(
                    thresholdUnits = data["insulin"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerCOB" -> AutomationTrigger.Cob(
                    thresholdGrams = data["carbs"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerTimeRange" -> AutomationTrigger.TimeRange(
                    startMin = data["start"]?.jsonPrimitive?.intOrNull ?: 0,
                    endMin = data["end"]?.jsonPrimitive?.intOrNull ?: 0
                )
                "TriggerRecurringTime" -> {
                    val days = DayOfWeek.entries.filter { d ->
                        data[d.name]?.jsonPrimitive?.booleanOrNull == true
                    }.toSet()
                    val tMin = data["time"]?.jsonPrimitive?.intOrNull
                        ?: ((data["hour"]?.jsonPrimitive?.intOrNull ?: 0) * 60 + (data["minute"]?.jsonPrimitive?.intOrNull ?: 0))
                    AutomationTrigger.RecurringTime(tMin, days)
                }
                "TriggerTempTarget" -> AutomationTrigger.TempTargetExists(
                    mustExist = (data["comparator"]?.jsonPrimitive?.content ?: "EXISTS") == "EXISTS"
                )
                "TriggerProfilePercent" -> AutomationTrigger.ProfilePercent(
                    targetPct = (data["percentage"]?.jsonPrimitive?.doubleOrNull ?: 100.0).roundToInt(),
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerCannulaAge" -> AutomationTrigger.CannulaAge(
                    hours = data["cannulaAgeHours"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerBolusAgo" -> AutomationTrigger.BolusAgo(
                    minutesAgo = data["minutesAgo"]?.jsonPrimitive?.intOrNull ?: 0,
                    compare = parseCompare(data["comparator"]?.jsonPrimitive?.content)
                )
                "TriggerPodChange" -> AutomationTrigger.PodChange
                else -> AutomationTrigger.Unknown(type)
            }
        }

        private fun parseAction(obj: JsonObject): AutomationActionSpec {
            val type = obj["type"]?.jsonPrimitive?.content ?: return AutomationActionSpec.Unsupported("missing")
            val data = obj["data"] as? JsonObject ?: JsonObject(emptyMap())
            return when (type) {
                "ActionStartTempTarget" -> AutomationActionSpec.StartTempTarget(
                    targetMgdl = toMgdl(
                        data["value"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                        data["units"]?.jsonPrimitive?.content
                    ),
                    durationMin = data["durationInMinutes"]?.jsonPrimitive?.intOrNull ?: 30
                )
                "ActionProfileSwitchPercent" -> AutomationActionSpec.ProfileSwitchPercent(
                    percentage = (data["percentage"]?.jsonPrimitive?.doubleOrNull ?: 100.0).roundToInt(),
                    durationMin = data["durationInMinutes"]?.jsonPrimitive?.intOrNull ?: 30
                )
                "ActionSMBChange" -> AutomationActionSpec.SmbChange(
                    enabled = data["smbState"]?.jsonPrimitive?.booleanOrNull ?: true
                )
                "ActionSettingsExport" -> AutomationActionSpec.SettingsExport
                "ActionStopProcessing" -> AutomationActionSpec.StopProcessing
                else -> AutomationActionSpec.Unsupported(type)
            }
        }

        fun fromAapsJson(rawJson: String): AutomationSimulator {
            val arr = json.parseToJsonElement(rawJson).jsonArray
            val parsed = arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val trigEl = obj["trigger"]
                val trigObj = when (trigEl) {
                    is JsonPrimitive -> parseJsonObj(trigEl.content)
                    is JsonObject -> trigEl
                    else -> JsonObject(emptyMap())
                }
                val actions = (obj["actions"] as? JsonArray).orEmpty().mapNotNull { aEl ->
                    val aObj = when (aEl) {
                        is JsonPrimitive -> parseJsonObj(aEl.content)
                        is JsonObject -> aEl
                        else -> null
                    }
                    aObj?.let { parseAction(it) }
                }
                AutomationRuleSpec(
                    id = obj["id"]?.jsonPrimitive?.content ?: "",
                    title = obj["title"]?.jsonPrimitive?.content ?: "",
                    enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    userAction = obj["userAction"]?.jsonPrimitive?.booleanOrNull ?: false,
                    trigger = parseTrigger(trigObj),
                    actions = actions
                )
            }
            return AutomationSimulator(parsed)
        }
    }
}
