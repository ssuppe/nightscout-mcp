package sim

import app.aaps.core.interfaces.aps.RoundUtil
import java.time.Instant
import java.time.ZoneId
import kotlin.math.min

data class TddIntervalSummary(
    val basalAmount: Double,
    val bolusAmount: Double,
    val totalAmount: Double,
    val carbs: Double
)

data class FivePartTdd(
    val tdd1d: Double,
    val tdd7d: Double,
    val tddLast24h: Double,
    val tddLast4h: Double,
    val tddLast8to4h: Double,
    val tddLast24hCarbs: Double,
    val tdd7dAvgCarbs: Double,
    val tdd7dAllDaysHaveCarbs: Boolean
)

/**
 * Exact O(log N) equivalent of AndroidAPS TddCalculatorImpl.
 *
 * Precomputes 5-minute delivered basal prefix sums across [startMs, endMs] using causal
 * Temp Basal intervals (each 5-minute step t < endTimeAligned <= nowMs depends only on
 * treatments starting at or before t).
 */
class TddCalculatorEngine(
    startMs: Long,
    endMs: Long,
    boluses: List<BolusSample>,
    tempBasals: List<RawTempBasalRecord>,
    carbs: List<CarbSample>,
    profileTimeline: ProfileTimeline,
    private val zoneId: ZoneId = ZoneId.of("Europe/London")
) {
    private val stepMs = 300_000L
    private val gridStartMs: Long = startMs - (startMs % stepMs)
    private val numSlots: Int = (((endMs - gridStartMs) / stepMs) + 2L).toInt().coerceAtLeast(1)
    private val basalPrefix = DoubleArray(numSlots + 1)

    private val sortedBoluses = boluses.sortedBy { it.timestampMs }
    private val bolusTimes = LongArray(sortedBoluses.size) { sortedBoluses[it].timestampMs }
    private val bolusPrefix = DoubleArray(sortedBoluses.size + 1).also { p ->
        for (i in sortedBoluses.indices) p[i + 1] = p[i] + sortedBoluses[i].units
    }

    private val sortedCarbs = carbs.sortedBy { it.timestampMs }
    private val carbTimes = LongArray(sortedCarbs.size) { sortedCarbs[it].timestampMs }
    private val carbPrefix = DoubleArray(sortedCarbs.size + 1).also { p ->
        for (i in sortedCarbs.indices) p[i + 1] = p[i] + sortedCarbs[i].grams
    }

    init {
        val sortedTb = tempBasals.filter { it.storedDurationMs > 0L }.sortedBy { it.startMs }
        // Build actual non-overlapping delivered intervals [start, actualEnd)
        val tbStarts = LongArray(sortedTb.size)
        val tbEnds = LongArray(sortedTb.size)
        val tbRates = DoubleArray(sortedTb.size)
        for (i in sortedTb.indices) {
            val tb = sortedTb[i]
            val nextStart = if (i + 1 < sortedTb.size) sortedTb[i + 1].startMs else Long.MAX_VALUE
            tbStarts[i] = tb.startMs
            tbEnds[i] = min(tb.startMs + tb.storedDurationMs, nextStart)
            tbRates[i] = tb.rateUhr
        }
        var tbPtr = 0
        for (slot in 0 until numSlots) {
            val t = gridStartMs + slot * stepMs
            while (tbPtr < sortedTb.size && tbEnds[tbPtr] <= t) tbPtr++
            val rate = if (tbPtr < sortedTb.size && tbStarts[tbPtr] <= t && t < tbEnds[tbPtr]) {
                tbRates[tbPtr]
            } else {
                val p = profileTimeline.resolveAt(t)
                if (p != null) RoundUtil.roundTo(p.currentBasalUhr, 0.05) else 0.0
            }
            basalPrefix[slot + 1] = basalPrefix[slot] + (rate / 60.0 * 5.0)
        }
    }

    private fun lowerBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    fun sumInterval(fromMs: Long, toMs: Long): TddIntervalSummary {
        if (toMs <= fromMs) return TddIntervalSummary(0.0, 0.0, 0.0, 0.0)
        val startAligned = fromMs - (fromMs % stepMs)
        val endAligned = toMs - (toMs % stepMs)
        val sIdx = ((startAligned - gridStartMs) / stepMs).toInt().coerceIn(0, numSlots)
        val eIdx = ((endAligned - gridStartMs) / stepMs).toInt().coerceIn(sIdx, numSlots)
        val basal = basalPrefix[eIdx] - basalPrefix[sIdx]

        val bLo = lowerBound(bolusTimes, fromMs)
        val bHi = upperBound(bolusTimes, toMs)
        val bolus = bolusPrefix[bHi] - bolusPrefix[bLo]

        val cLo = lowerBound(carbTimes, fromMs)
        val cHi = upperBound(carbTimes, toMs)
        val carbSum = carbPrefix[cHi] - carbPrefix[cLo]

        return TddIntervalSummary(
            basalAmount = basal,
            bolusAmount = bolus,
            totalAmount = basal + bolus,
            carbs = carbSum
        )
    }

    private fun midnightDaysBack(timestampMs: Long, daysBack: Long): Long {
        val localDate = Instant.ofEpochMilli(timestampMs).atZone(zoneId).toLocalDate()
        return localDate.minusDays(daysBack).atStartOfDay(zoneId).toInstant().toEpochMilli()
    }

    fun computeFivePartAt(nowMs: Long): FivePartTdd? {
        // 1-day completed calendar day (yesterday midnight .. today midnight)
        val todayMidnight = midnightDaysBack(nowMs, 0)
        val d1Start = midnightDaysBack(nowMs, 1)
        if (d1Start < gridStartMs) return null
        val tdd1dSummary = sumInterval(d1Start, todayMidnight)
        if (tdd1dSummary.totalAmount <= 0.0) return null

        // 7 completed calendar days (7 days ago midnight .. today midnight)
        var sum7Total = 0.0
        var sum7Carbs = 0.0
        var allDaysHaveCarbs = true
        for (d in 7L downTo 1L) {
            val dayStart = midnightDaysBack(nowMs, d)
            val dayEnd = midnightDaysBack(nowMs, d - 1L)
            if (dayStart < gridStartMs) return null
            val s = sumInterval(dayStart, dayEnd)
            if (s.totalAmount <= 0.0) return null
            sum7Total += s.totalAmount
            sum7Carbs += s.carbs
            if (s.carbs == 0.0) allDaysHaveCarbs = false
        }
        val tdd7d = sum7Total / 7.0
        val tdd7dAvgCarbs = sum7Carbs / 7.0

        val last24 = sumInterval(nowMs - 24 * 3_600_000L, nowMs)
        val last4 = sumInterval(nowMs - 4 * 3_600_000L, nowMs)
        val last8to4 = sumInterval(nowMs - 8 * 3_600_000L, nowMs - 4 * 3_600_000L)

        if (last24.totalAmount <= 0.0) return null
        return FivePartTdd(
            tdd1d = tdd1dSummary.totalAmount,
            tdd7d = tdd7d,
            tddLast24h = last24.totalAmount,
            tddLast4h = last4.totalAmount,
            tddLast8to4h = last8to4.totalAmount,
            tddLast24hCarbs = last24.carbs,
            tdd7dAvgCarbs = tdd7dAvgCarbs,
            tdd7dAllDaysHaveCarbs = allDaysHaveCarbs
        )
    }
}

data class TempTargetEvent(
    val timestampMs: Long,
    val durationMs: Long,
    val targetLowMgdl: Double,
    val targetHighMgdl: Double
)

data class ActiveTempTarget(
    val lowMgdl: Double,
    val highMgdl: Double
) {
    val midMgdl: Double get() = (lowMgdl + highMgdl) / 2.0
}

class TempTargetTimeline(events: List<TempTargetEvent>) {
    private val sorted = events.sortedBy { it.timestampMs }

    fun resolveAt(nowMs: Long): ActiveTempTarget? {
        var lo = 0
        var hi = sorted.size - 1
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (sorted[mid].timestampMs <= nowMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return null
        val ev = sorted[idx]
        if (ev.durationMs <= 0L) return null
        if (nowMs >= ev.timestampMs + ev.durationMs) return null
        if (ev.targetLowMgdl <= 0.0 && ev.targetHighMgdl <= 0.0) return null
        return ActiveTempTarget(ev.targetLowMgdl, ev.targetHighMgdl)
    }
}

data class ParsedSuggestedReason(
    val cobGrams: Double?,
    val isfMmolOrMgdl: Double?,
    val dosingSensitivityMgdl: Double?
)

object SuggestedReasonParser {
    private val cobRegex = Regex("""COB:\s*(-?\d+(?:\.\d+)?)""")
    private val isfRegex = Regex("""ISF:\s*(-?\d+(?:\.\d+)?)""")
    private val dosingRegex = Regex("""Dosing sensitivity:\s*(-?\d+(?:\.\d+)?)""")

    fun parse(reason: String?): ParsedSuggestedReason {
        if (reason.isNullOrBlank()) return ParsedSuggestedReason(null, null, null)
        return ParsedSuggestedReason(
            cobGrams = cobRegex.find(reason)?.groupValues?.get(1)?.toDoubleOrNull(),
            isfMmolOrMgdl = isfRegex.find(reason)?.groupValues?.get(1)?.toDoubleOrNull(),
            dosingSensitivityMgdl = dosingRegex.find(reason)?.groupValues?.get(1)?.toDoubleOrNull()
        )
    }
}
