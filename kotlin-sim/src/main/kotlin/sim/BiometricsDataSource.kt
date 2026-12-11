package sim

import java.io.File
import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
data class SleepStageSegment(
    val stage: String,
    val startMs: Long,
    val endMs: Long,
    val durationSec: Int
)

@Serializable
data class SleepSessionRecord(
    val recordKey: String = "",
    val startMs: Long,
    val endMs: Long,
    val durationSec: Int = max(0, ((endMs - startMs) / 1000L).toInt()),
    val stages: List<SleepStageSegment> = emptyList()
)

@Serializable
data class StepIntervalRecord(
    val startMs: Long,
    val endMs: Long,
    val count: Double
)

@Serializable
data class HeartRateSample(
    val timestampMs: Long,
    val bpm: Double
)

/**
 * Optional wearable / Android Health Connect biometrics data source for closed-loop simulation:
 * - Sleep sessions provide ground-truth awake vs asleep state (overriding fixed clock heuristics)
 *   and actual-sleep CGM scoring windows.
 * - 5m step intervals & watch HR provide movement and resting-HR signals per 5m simulation bin.
 */
data class BiometricsTimeline(
    val sleepSessions: List<SleepSessionRecord> = emptyList(),
    val stepIntervals: List<StepIntervalRecord> = emptyList(),
    val heartRateSamples: List<HeartRateSample> = emptyList()
) {
    private val sortedSleeps: List<SleepSessionRecord> = sleepSessions.sortedBy { it.startMs }
    private val sortedSteps: List<StepIntervalRecord> = stepIntervals.sortedBy { it.startMs }
    private val sortedHr: List<HeartRateSample> = heartRateSamples.sortedBy { it.timestampMs }

    val isEmpty: Boolean
        get() = sortedSleeps.isEmpty() && sortedSteps.isEmpty() && sortedHr.isEmpty()

    /** True if any recorded sleep session overlaps [startMs, endMs]. */
    fun hasSleepDataForWindow(startMs: Long, endMs: Long): Boolean =
        sortedSleeps.any { it.endMs >= startMs && it.startMs <= endMs }

    /**
     * Returns:
     * - `true` if [tsMs] falls inside any recorded sleep session,
     * - `false` if sleep tracking covers the surrounding night (+/- 10h) and [tsMs] is outside sleep,
     * - `null` if no sleep data exists near [tsMs] (signaling callers to fall back to clock heuristics).
     */
    fun isSleepingAt(tsMs: Long, coverageRadiusMs: Long = 10 * 3_600_000L): Boolean? {
        if (sortedSleeps.isEmpty()) return null
        if (sortedSleeps.any { tsMs in it.startMs..it.endMs }) return true
        val hasNearbyCoverage = sortedSleeps.any {
            it.endMs >= tsMs - coverageRadiusMs && it.startMs <= tsMs + coverageRadiusMs
        }
        return if (hasNearbyCoverage) false else null
    }

    /** Longest sleep session overlapping [eveningStartMs, endMs + 4h] (excludes short daytime naps). */
    fun primarySleepForNight(eveningStartMs: Long, endMs: Long): SleepSessionRecord? {
        val searchEnd = endMs + 4 * 3_600_000L
        return sortedSleeps
            .filter { it.endMs >= eveningStartMs + 3_600_000L && it.startMs <= searchEnd && it.endMs > it.startMs }
            .maxByOrNull { it.endMs - it.startMs }
    }

    /** Proportional step count overlapping [startMs, endMs). */
    fun stepsInWindow(startMs: Long, endMs: Long): Double {
        if (sortedSteps.isEmpty() || endMs <= startMs) return 0.0
        var total = 0.0
        for (s in sortedSteps) {
            if (s.endMs <= startMs) continue
            if (s.startMs >= endMs) break
            val span = s.endMs - s.startMs
            if (span <= 0L) continue
            val ovS = max(startMs, s.startMs)
            val ovE = min(endMs, s.endMs)
            if (ovE > ovS) {
                total += s.count * ((ovE - ovS).toDouble() / span.toDouble())
            }
        }
        return total
    }

    fun hasStepsForWindow(startMs: Long, endMs: Long): Boolean =
        sortedSteps.any { it.endMs >= startMs && it.startMs <= endMs }

    /** Mean HR (bpm) across [startMs, endMs], or null if no HR samples exist in window. */
    fun meanHeartRateInWindow(startMs: Long, endMs: Long): Double? {
        if (sortedHr.isEmpty() || endMs < startMs) return null
        var sum = 0.0
        var cnt = 0
        for (h in sortedHr) {
            if (h.timestampMs < startMs) continue
            if (h.timestampMs > endMs) break
            sum += h.bpm
            cnt++
        }
        return if (cnt > 0) sum / cnt else null
    }

    fun hasHrForWindow(startMs: Long, endMs: Long): Boolean =
        sortedHr.any { it.timestampMs in startMs..endMs }

    fun mergeWith(other: BiometricsTimeline): BiometricsTimeline {
        if (other.isEmpty) return this
        if (this.isEmpty) return other
        val sleepsByKey = LinkedHashMap<String, SleepSessionRecord>()
        for (s in this.sortedSleeps + other.sortedSleeps) {
            val k = s.recordKey.ifBlank { "${s.startMs}-${s.endMs}" }
            sleepsByKey[k] = s
        }
        val stepsByKey = LinkedHashMap<Pair<Long, Long>, StepIntervalRecord>()
        for (st in this.sortedSteps + other.sortedSteps) {
            stepsByKey[st.startMs to st.endMs] = st
        }
        val hrByTs = LinkedHashMap<Long, HeartRateSample>()
        for (h in this.sortedHr + other.sortedHr) {
            hrByTs[h.timestampMs] = h
        }
        return BiometricsTimeline(
            sleepSessions = sleepsByKey.values.sortedBy { it.startMs },
            stepIntervals = stepsByKey.values.sortedBy { it.startMs },
            heartRateSamples = hrByTs.values.sortedBy { it.timestampMs }
        )
    }
}

object BiometricsLoader {
    private val json = Json { ignoreUnknownKeys = true }

    private val stageCodeNames = mapOf(
        "1" to "awake",
        "2" to "sleeping",
        "3" to "out_of_bed",
        "4" to "light",
        "5" to "deep",
        "6" to "rem",
        "7" to "awake_in_bed"
    )

    private fun parseTsMs(obj: JsonObject, msKey: String, isoKey: String? = null): Long? {
        obj[msKey]?.jsonPrimitive?.longOrNull?.let { return it }
        if (isoKey != null) {
            val raw = obj[isoKey]?.jsonPrimitive?.content ?: return null
            return runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
        }
        return null
    }

    fun parseJsonObject(root: JsonObject): BiometricsTimeline {
        val sleepArr = root["sleepSessions"]?.jsonArray ?: root["sleep"]?.jsonArray
        val sleeps = sleepArr?.mapNotNull { el ->
            val o = el.jsonObject
            val sMs = parseTsMs(o, "startMs", "start_time") ?: parseTsMs(o, "start_ms") ?: return@mapNotNull null
            val eMs = parseTsMs(o, "endMs", "end_time") ?: parseTsMs(o, "end_ms") ?: return@mapNotNull null
            if (eMs <= sMs) return@mapNotNull null
            val durS = o["durationSec"]?.jsonPrimitive?.intOrNull
                ?: o["duration_s"]?.jsonPrimitive?.intOrNull
                ?: o["duration_seconds"]?.jsonPrimitive?.intOrNull
                ?: ((eMs - sMs) / 1000L).toInt()
            val key = o["recordKey"]?.jsonPrimitive?.content
                ?: o["record_key"]?.jsonPrimitive?.content
                ?: o["metadata"]?.jsonObject?.get("id")?.jsonPrimitive?.content
                ?: ""
            val stages = o["stages"]?.jsonArray?.mapNotNull { stEl ->
                val so = stEl.jsonObject
                val rawStage = so["stage"]?.jsonPrimitive?.content?.trim()?.lowercase() ?: return@mapNotNull null
                val stageName = stageCodeNames[rawStage] ?: rawStage
                val stS = parseTsMs(so, "startMs", "start_time") ?: sMs
                val stE = parseTsMs(so, "endMs", "end_time") ?: eMs
                val stDur = so["durationSec"]?.jsonPrimitive?.intOrNull
                    ?: so["duration_seconds"]?.jsonPrimitive?.intOrNull
                    ?: max(0, ((stE - stS) / 1000L).toInt())
                SleepStageSegment(stageName, stS, stE, stDur)
            } ?: emptyList()
            SleepSessionRecord(key, sMs, eMs, durS, stages)
        } ?: emptyList()

        val stepsArr = root["stepIntervals"]?.jsonArray ?: root["steps"]?.jsonArray
        val steps = stepsArr?.mapNotNull { el ->
            val o = el.jsonObject
            val sMs = parseTsMs(o, "startMs", "start_time") ?: parseTsMs(o, "start_ms") ?: return@mapNotNull null
            val eMs = parseTsMs(o, "endMs", "end_time") ?: parseTsMs(o, "end_ms") ?: return@mapNotNull null
            val cnt = o["count"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            val span = eMs - sMs
            if (span <= 0L || span > 60 * 60_000L || cnt <= 0.0) return@mapNotNull null
            StepIntervalRecord(sMs, eMs, cnt)
        } ?: emptyList()

        val hrArr = root["heartRateSamples"]?.jsonArray ?: root["heart_rate"]?.jsonArray
        val hrs = hrArr?.mapNotNull { el ->
            val o = el.jsonObject
            val ts = parseTsMs(o, "timestampMs", "time") ?: parseTsMs(o, "ts_ms") ?: return@mapNotNull null
            val bpm = o["bpm"]?.jsonPrimitive?.doubleOrNull ?: o["avg"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            if (bpm !in 30.0..220.0) return@mapNotNull null
            HeartRateSample(ts, bpm)
        } ?: emptyList()

        return BiometricsTimeline(
            sleepSessions = sleeps,
            stepIntervals = steps,
            heartRateSamples = hrs
        )
    }

    fun loadFromJsonFile(path: String): BiometricsTimeline {
        val f = File(path)
        if (!f.isFile) return BiometricsTimeline()
        val obj = json.parseToJsonElement(f.readText()).jsonObject
        val target = obj["biometrics"]?.jsonObject ?: obj
        return parseJsonObject(target)
    }
}
