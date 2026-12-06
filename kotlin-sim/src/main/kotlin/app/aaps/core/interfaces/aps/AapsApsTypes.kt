package app.aaps.core.interfaces.aps

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable

interface APSResult {
    enum class Algorithm {
        UNKNOWN,
        AMA,
        SMB,
        AUTO_ISF
    }
}

@Serializable
data class AutosensResult(
    var ratio: Double = 1.0,
    var carbsAbsorbed: Double = 0.0,
    var sensResult: String = "autosens not available",
    var pastSensitivity: String = "",
    var ratioLimit: String = "",
    var ratioFromTdd: Double = 1.0,
    var ratioFromCarbs: Double = 1.0
)

@Serializable
data class CurrentTemp(
    var duration: Int,
    var rate: Double,
    var minutesrunning: Int? = null
)

interface GlucoseStatus {
    val glucose: Double
    val noise: Double
    val delta: Double
    val shortAvgDelta: Double
    val longAvgDelta: Double
    val date: Long
}

@Serializable
data class GlucoseStatusSMB(
    override val glucose: Double,
    override val noise: Double = 0.0,
    override val delta: Double,
    override val shortAvgDelta: Double,
    override val longAvgDelta: Double,
    override val date: Long
) : GlucoseStatus

@Serializable
data class IobTotal(
    val time: Long,
    var iob: Double = 0.0,
    var activity: Double = 0.0,
    var bolussnooze: Double = 0.0,
    var basaliob: Double = 0.0,
    var netbasalinsulin: Double = 0.0,
    var hightempinsulin: Double = 0.0,
    var lastBolusTime: Long = 0,
    var iobWithZeroTemp: IobTotal? = null,
    var netInsulin: Double = 0.0,
    var extendedBolusInsulin: Double = 0.0
) {
    fun plus(other: IobTotal): IobTotal {
        iob += other.iob
        activity += other.activity
        bolussnooze += other.bolussnooze
        basaliob += other.basaliob
        netbasalinsulin += other.netbasalinsulin
        hightempinsulin += other.hightempinsulin
        netInsulin += other.netInsulin
        extendedBolusInsulin += other.extendedBolusInsulin
        return this
    }

    fun round(): IobTotal {
        iob = RoundUtil.roundTo(iob, 0.001)
        activity = RoundUtil.roundTo(activity, 0.0001)
        bolussnooze = RoundUtil.roundTo(bolussnooze, 0.0001)
        basaliob = RoundUtil.roundTo(basaliob, 0.001)
        netbasalinsulin = RoundUtil.roundTo(netbasalinsulin, 0.001)
        hightempinsulin = RoundUtil.roundTo(hightempinsulin, 0.001)
        netInsulin = RoundUtil.roundTo(netInsulin, 0.001)
        extendedBolusInsulin = RoundUtil.roundTo(extendedBolusInsulin, 0.001)
        return this
    }

    companion object {
        fun combine(bolusIOB: IobTotal, basalIob: IobTotal): IobTotal {
            val result = IobTotal(bolusIOB.time)
            result.iob = bolusIOB.iob + basalIob.basaliob
            result.activity = bolusIOB.activity + basalIob.activity
            result.bolussnooze = bolusIOB.bolussnooze
            result.basaliob = bolusIOB.basaliob + basalIob.basaliob
            result.netbasalinsulin = bolusIOB.netbasalinsulin + basalIob.netbasalinsulin
            result.hightempinsulin = basalIob.hightempinsulin + bolusIOB.hightempinsulin
            result.netInsulin = basalIob.netInsulin + bolusIOB.netInsulin
            result.extendedBolusInsulin = basalIob.extendedBolusInsulin + bolusIOB.extendedBolusInsulin
            result.lastBolusTime = bolusIOB.lastBolusTime
            result.iobWithZeroTemp = basalIob.iobWithZeroTemp
            return result
        }
    }
}

@Serializable
data class MealData(
    var carbs: Double = 0.0,
    var mealCOB: Double = 0.0,
    var slopeFromMaxDeviation: Double = 0.0,
    var slopeFromMinDeviation: Double = 999.0,
    var lastBolusTime: Long = 0,
    var lastCarbTime: Long = 0L,
    var usedMinCarbsImpact: Double = 0.0
)

@Serializable
data class OapsProfile(
    var dia: Double = 0.0,
    var min_5m_carbimpact: Double = 0.0,
    var max_iob: Double,
    var max_daily_basal: Double,
    var max_basal: Double,
    var min_bg: Double,
    var max_bg: Double,
    var target_bg: Double,
    var carb_ratio: Double,
    var sens: Double,
    var autosens_adjust_targets: Boolean = false,
    var max_daily_safety_multiplier: Double = 3.0,
    var current_basal_safety_multiplier: Double = 4.0,
    var high_temptarget_raises_sensitivity: Boolean = false,
    var low_temptarget_lowers_sensitivity: Boolean = false,
    var sensitivity_raises_target: Boolean = false,
    var resistance_lowers_target: Boolean = false,
    var adv_target_adjustments: Boolean = false,
    var exercise_mode: Boolean = false,
    var half_basal_exercise_target: Int = 160,
    var maxCOB: Int = 120,
    var skip_neutral_temps: Boolean = false,
    var remainingCarbsCap: Int = 90,
    var enableUAM: Boolean = true,
    var A52_risk_enable: Boolean = false,
    var SMBInterval: Int = 3,
    var enableSMB_with_COB: Boolean = true,
    var enableSMB_with_temptarget: Boolean = false,
    var allowSMB_with_high_temptarget: Boolean = false,
    var enableSMB_always: Boolean = false,
    var enableSMB_after_carbs: Boolean = true,
    var maxSMBBasalMinutes: Int = 30,
    var maxUAMSMBBasalMinutes: Int = 30,
    var bolus_increment: Double = 0.05,
    var carbsReqThreshold: Int = 2,
    var current_basal: Double,
    var temptargetSet: Boolean = false,
    var autosens_max: Double = 1.2,
    var out_units: String = "mmol/L",
    var lgsThreshold: Int? = 67,
    var variable_sens: Double = 0.0,
    var insulinDivisor: Int = 55,
    var TDD: Double = 0.0
)

@Serializable
data class Predictions(
    var IOB: List<Int>? = null,
    var ZT: List<Int>? = null,
    var COB: List<Int>? = null,
    var aCOB: List<Int>? = null,
    var UAM: List<Int>? = null
)

data class RT(
    var algorithm: APSResult.Algorithm,
    var runningDynamicIsf: Boolean = false,
    var timestamp: Long? = null,
    var bg: Double? = null,
    var tick: String? = null,
    var eventualBG: Double? = null,
    var targetBG: Double? = null,
    var snoozeBG: Double? = null,
    var insulinReq: Double? = null,
    var carbsReq: Int? = null,
    var carbsReqWithin: Int? = null,
    var units: Double? = null,
    var deliverAt: Long? = null,
    var sensitivityRatio: Double? = null,
    var reason: StringBuilder = StringBuilder(),
    var duration: Int? = null,
    var rate: Double? = null,
    var predBGs: Predictions? = null,
    var COB: Double? = null,
    var IOB: Double? = null,
    var variable_sens: Double? = null,
    var isfMgdlForCarbs: Double? = null,
    var consoleLog: MutableList<String>? = null,
    var consoleError: MutableList<String>? = null
)

object SmbIntervalGate {
    const val TOLERANCE_MS = 6_000L

    fun tooSoon(lastBolusTime: Long, intervalMinutes: Int, now: Long): Boolean =
        lastBolusTime + intervalMinutes * 60_000L - TOLERANCE_MS > now
}

object RoundUtil {
    private const val MAX_EXACT = 1L shl 53

    fun roundTo(x: Double, step: Double): Double {
        if (x.isNaN() || !x.isFinite()) return x
        if (x == 0.0) return 0.0
        val n = (x / step).roundToLong()
        return exactTimes(n, step) ?: (n * step)
    }

    fun floorTo(x: Double, step: Double): Double {
        if (x == 0.0 || !x.isFinite()) return x
        val q = x / step
        val n = if (abs(q - q.roundToLong()) < 1e-9) q.roundToLong() else floor(q).toLong()
        return exactTimes(n, step) ?: (n * step).coerceAtMost(x)
    }

    fun ceilTo(x: Double, step: Double): Double {
        if (x == 0.0 || !x.isFinite()) return x
        val q = x / step
        val n = if (abs(q - q.roundToLong()) < 1e-9) q.roundToLong() else ceil(q).toLong()
        return exactTimes(n, step) ?: (n * step).coerceAtLeast(x)
    }

    private fun exactTimes(x: Long, step: Double): Double? {
        // Bit-for-bit identical fast paths for hot AAPS rounding steps (avoids Double.toString() & String allocations)
        when (step) {
            0.05 -> if (abs(x) <= MAX_EXACT / 5L) return (x * 5L) / 100.0
            0.001 -> if (abs(x) <= MAX_EXACT) return x / 1000.0
            0.0001 -> if (abs(x) <= MAX_EXACT) return x / 10000.0
            0.1 -> if (abs(x) <= MAX_EXACT) return x / 10.0
            0.01 -> if (abs(x) <= MAX_EXACT) return x / 100.0
            1.0 -> if (abs(x) <= MAX_EXACT) return x.toDouble()
            0.025 -> if (abs(x) <= MAX_EXACT / 25L) return (x * 25L) / 1000.0
        }
        val text = step.toString()
        val e = text.indexOf('E')
        val mantissa = if (e < 0) text else text.substring(0, e)
        val exponent = if (e < 0) 0 else text.substring(e + 1).toInt()
        val point = mantissa.indexOf('.')
        val unscaled = (if (point < 0) mantissa else mantissa.substring(0, point) + mantissa.substring(point + 1)).toLong()
        val scale = (if (point < 0) 0 else mantissa.length - point - 1) - exponent
        if (unscaled != 0L && abs(x) > MAX_EXACT / abs(unscaled)) return null
        val product = x * unscaled
        return if (scale >= 0) product / 10.0.pow(scale) else product * 10.0.pow(-scale)
    }
}
