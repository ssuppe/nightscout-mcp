package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.GlucoseStatusSMB
import app.aaps.core.interfaces.aps.IobTotal
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.RoundUtil
import app.aaps.core.interfaces.profile.SimProfileUtil
import app.aaps.core.interfaces.utils.fabric.NoopFabricPrivacy
import app.aaps.plugins.aps.openAPSSMB.DetermineBasalSMB
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

data class IobContrib(val iob: Double, val activity: Double)

data class InsulinCurveParams(
    val td: Double,
    val tau: Double,
    val a: Double,
    val s: Double,
    val sOverTauSq: Double,
    val sOneMinusA: Double,
    val invTauTdOneMinusA: Double,
    val invTau: Double,
    val invTd: Double,
    val stepDecay5m: Double
) {
    fun activityAt(amount: Double, minutesAgo: Double, expTerm: Double): Double =
        amount * sOverTauSq * minutesAgo * (1.0 - minutesAgo * invTd) * expTerm

    fun iobAt(amount: Double, minutesAgo: Double, expTerm: Double): Double =
        amount * (1.0 - sOneMinusA * ((minutesAgo * minutesAgo * invTauTdOneMinusA - minutesAgo * invTau - 1.0) * expTerm + 1.0))
}

/** Exact AndroidAPS ICfg.iobCalcForTreatment exponential insulin curve. */
object InsulinCurve {
    private const val MIN_DIA_MINUTES = 300.0
    private const val MIN_PEAK_MINUTES = 1.0
    private val cache = ConcurrentHashMap<Long, InsulinCurveParams>()

    fun paramsFor(peakMinutes: Int = 75, diaHours: Double = 9.0): InsulinCurveParams {
        val td = (diaHours * 60.0).coerceAtLeast(MIN_DIA_MINUTES)
        val tp = peakMinutes.toDouble().coerceIn(MIN_PEAK_MINUTES, td / 2.0 - 1.0)
        val key = (tp.toBits() xor (td.toBits() * 31L))
        return cache.computeIfAbsent(key) {
            val tau = tp * (1.0 - tp / td) / (1.0 - 2.0 * tp / td)
            val a = 2.0 * tau / td
            val s = 1.0 / (1.0 - a + (1.0 + a) * exp(-td / tau))
            InsulinCurveParams(
                td = td,
                tau = tau,
                a = a,
                s = s,
                sOverTauSq = s / (tau * tau),
                sOneMinusA = s * (1.0 - a),
                invTauTdOneMinusA = 1.0 / (tau * td * (1.0 - a)),
                invTau = 1.0 / tau,
                invTd = 1.0 / td,
                stepDecay5m = exp(-5.0 / tau)
            )
        }
    }

    fun calc(amount: Double, minutesAgo: Double, peakMinutes: Int = 75, diaHours: Double = 9.0): IobContrib {
        if (amount == 0.0 || minutesAgo < 0.0) return IobContrib(0.0, 0.0)
        val p = paramsFor(peakMinutes, diaHours)
        if (minutesAgo >= p.td) return IobContrib(0.0, 0.0)
        val expTerm = exp(-minutesAgo * p.invTau)
        return IobContrib(
            iob = p.iobAt(amount, minutesAgo, expTerm),
            activity = p.activityAt(amount, minutesAgo, expTerm)
        )
    }
}

data class ScaledProfileValues(
    val basalUhr: Double,
    val isfMgdl: Double,
    val icGramsPerU: Double,
    val targetLowMgdl: Double,
    val targetHighMgdl: Double
)

/** Exact AndroidAPS ProfileSealed percentage & mmol/mgdL scaling. */
object ProfileScaler {
    const val MMOLL_TO_MGDL = Constants.MMOLL_TO_MGDL

    fun toMgdl(raw: Double, isMmol: Boolean): Double =
        if (isMmol) raw * MMOLL_TO_MGDL else raw

    fun scaleValues(
        baseBasalUhr: Double,
        baseIsfRaw: Double,
        baseIcGramsPerU: Double,
        baseTargetLowRaw: Double,
        baseTargetHighRaw: Double,
        isMmol: Boolean,
        percentage: Int
    ): ScaledProfileValues {
        val pct = percentage.coerceAtLeast(1)
        val basal = baseBasalUhr * pct / 100.0
        val isfScaledRaw = baseIsfRaw * 100.0 / pct
        val icScaled = baseIcGramsPerU * 100.0 / pct
        return ScaledProfileValues(
            basalUhr = basal,
            isfMgdl = toMgdl(isfScaledRaw, isMmol),
            icGramsPerU = icScaled,
            targetLowMgdl = toMgdl(baseTargetLowRaw, isMmol),
            targetHighMgdl = toMgdl(baseTargetHighRaw, isMmol)
        )
    }
}

/** Exact OpenAPSSMBPlugin.calculateRawDynIsf equations. */
object DynIsfMath {
    fun insulinDivisor(peakMinutes: Int): Int = when {
        peakMinutes > 65 -> 55
        peakMinutes > 50 -> 65
        else -> 75
    }

    fun weightedTdd(
        tddLast4h: Double,
        tddLast8to4h: Double,
        tdd1d: Double,
        tdd7d: Double,
        dynIsfAdjustPct: Double,
        profilePercentage: Int
    ): Double {
        val tddWeightedFromLast8H = ((1.4 * tddLast4h) + (0.6 * tddLast8to4h)) * 3.0
        val multiplier = profilePercentage / 100.0
        return ((tddWeightedFromLast8H * 0.33) + (tdd7d * 0.34) + (tdd1d * 0.33)) * (dynIsfAdjustPct / 100.0) * multiplier
    }

    fun variableIsfMgdl(weightedTdd: Double, bgMgdl: Double, peakMinutes: Int): Double {
        val divisor = insulinDivisor(peakMinutes).toDouble()
        return 1800.0 / (weightedTdd * ln((bgMgdl / divisor) + 1.0))
    }

    fun variableIsfRoundedMgdl(weightedTdd: Double, bgMgdl: Double, peakMinutes: Int): Double =
        RoundUtil.roundTo(variableIsfMgdl(weightedTdd, bgMgdl, peakMinutes), 0.1)
}

data class RawTempBasalRecord(
    val startMs: Long,
    val rateUhr: Double,
    val storedDurationMs: Long,
    val enactedDurationMinAtStart: Int? = null
)

data class ActiveTempSnapshot(
    val rateUhr: Double,
    val remainingMinutes: Double,
    val projectedFutureNetBasalUnits: Double,
    val runningMinutes: Int = 0,
    val isActive: Boolean = false
)

/**
 * Resolves the active Temp Basal causally at [nowMs] without leaking future Nightscout truncations.
 */
object CausalTempBasalResolver {
    fun resolveAt(
        records: List<RawTempBasalRecord>,
        scheduledBasalUhr: Double,
        nowMs: Long,
        fallbackPlannedDurationMin: Int? = null
    ): ActiveTempSnapshot {
        var latest: RawTempBasalRecord? = null
        for (i in records.indices) {
            val r = records[i]
            if (r.startMs <= nowMs) {
                if (latest == null || r.startMs >= latest.startMs) {
                    latest = r
                }
            }
        }
        if (latest == null) {
            return ActiveTempSnapshot(rateUhr = 0.0, remainingMinutes = 0.0, projectedFutureNetBasalUnits = 0.0)
        }
        // A duration == 0 or enactedDurationMinAtStart == -1 cancels temp basal
        if (latest.enactedDurationMinAtStart != null && latest.enactedDurationMinAtStart <= 0) {
            return ActiveTempSnapshot(rateUhr = 0.0, remainingMinutes = 0.0, projectedFutureNetBasalUnits = 0.0)
        }
        if (latest.storedDurationMs < 5_000L) {
            return ActiveTempSnapshot(rateUhr = 0.0, remainingMinutes = 0.0, projectedFutureNetBasalUnits = 0.0)
        }

        // Did Nightscout truncate storedDurationMs AFTER nowMs (meaning a future record after nowMs cut it short)?
        val hasFutureReplacementAfterNow = records.any {
            it.startMs > nowMs && kotlin.math.abs(it.startMs - (latest.startMs + latest.storedDurationMs)) <= 15_000L
        }
        val plannedDurationMs = when {
            latest.enactedDurationMinAtStart != null && latest.enactedDurationMinAtStart > 0 ->
                latest.enactedDurationMinAtStart * 60_000L
            hasFutureReplacementAfterNow && fallbackPlannedDurationMin != null && fallbackPlannedDurationMin > 0 ->
                fallbackPlannedDurationMin * 60_000L
            hasFutureReplacementAfterNow -> {
                val min30Blocks = max(1, ceil((latest.storedDurationMs / 60_000.0) / 30.0).toInt())
                min30Blocks * 30L * 60_000L
            }
            else -> latest.storedDurationMs
        }

        val plannedEndMs = latest.startMs + plannedDurationMs
        if (plannedEndMs <= nowMs) {
            return ActiveTempSnapshot(rateUhr = 0.0, remainingMinutes = 0.0, projectedFutureNetBasalUnits = 0.0)
        }

        val remainingMin = (plannedEndMs - nowMs) / 60_000.0
        val runningMin = ((nowMs - latest.startMs) / 60_000.0).toInt().coerceAtLeast(0)
        val futureNetUnits = (latest.rateUhr - scheduledBasalUhr) * (remainingMin / 60.0)
        return ActiveTempSnapshot(
            rateUhr = latest.rateUhr,
            remainingMinutes = remainingMin,
            projectedFutureNetBasalUnits = futureNetUnits,
            runningMinutes = runningMin,
            isActive = true
        )
    }
}

data class SyntheticSmbScenario(
    val bgMgdl: Double,
    val deltaMgdl: Double,
    val cobGrams: Double,
    val currentIobUnits: Double,
    val scheduledBasalUhr: Double = 1.0,
    val profileIsfMgdl: Double = 45.0,
    val profileIc: Double = 6.5,
    val targetBgMgdl: Double = 99.0,
    val isTempTargetActive: Boolean = false,
    val enableSmbWithHighTempTarget: Boolean = false,
    val minutesSinceLastBolus: Double = 20.0,
    val smbIntervalMinutes: Int = 3
)

data class TwinDecision(
    val rateUhr: Double?,
    val durationMin: Int?,
    val smbUnits: Double,
    val reason: String
)

object ControllerTwinFacade {
    private val determineBasal = DetermineBasalSMB(SimProfileUtil(useMmol = true), NoopFabricPrivacy)

    fun evaluateSyntheticScenario(scenario: SyntheticSmbScenario): TwinDecision {
        val nowMs = 1_700_000_000_000L
        val lastBolusMs = nowMs - (scenario.minutesSinceLastBolus * 60_000.0).toLong()
        val gs = GlucoseStatusSMB(
            glucose = scenario.bgMgdl,
            noise = 0.0,
            delta = scenario.deltaMgdl,
            shortAvgDelta = scenario.deltaMgdl,
            longAvgDelta = scenario.deltaMgdl * 0.8,
            date = nowMs
        )
        val iobArr = Array(48) { idx ->
            val dtMin = idx * 5.0
            val c = InsulinCurve.calc(scenario.currentIobUnits, minutesAgo = 30.0 + dtMin, peakMinutes = 75, diaHours = 9.0)
            // Scale so index 0 matches currentIobUnits
            val c0 = InsulinCurve.calc(scenario.currentIobUnits, minutesAgo = 30.0, peakMinutes = 75, diaHours = 9.0)
            val scale = if (c0.iob > 0) scenario.currentIobUnits / c0.iob else 1.0
            val baseIob = IobTotal(
                time = nowMs + idx * 300_000L,
                iob = RoundUtil.roundTo(c.iob * scale, 0.001),
                activity = RoundUtil.roundTo(c.activity * scale, 0.0001),
                lastBolusTime = lastBolusMs
            )
            // Zero-temp subtracts scheduled basal after now + 1m
            val ztPenalty = if (idx == 0) 0.0 else scenario.scheduledBasalUhr * (min(dtMin, 240.0) / 60.0) * 0.75
            baseIob.iobWithZeroTemp = baseIob.copy(iob = RoundUtil.roundTo(baseIob.iob - ztPenalty, 0.001))
            baseIob
        }
        val profile = OapsProfile(
            max_iob = 15.0,
            max_daily_basal = scenario.scheduledBasalUhr,
            max_basal = 6.0,
            min_bg = scenario.targetBgMgdl,
            max_bg = scenario.targetBgMgdl,
            target_bg = scenario.targetBgMgdl,
            carb_ratio = scenario.profileIc,
            sens = scenario.profileIsfMgdl,
            current_basal = scenario.scheduledBasalUhr,
            temptargetSet = scenario.isTempTargetActive,
            allowSMB_with_high_temptarget = scenario.enableSmbWithHighTempTarget,
            SMBInterval = scenario.smbIntervalMinutes,
            bolus_increment = 0.05,
            variable_sens = scenario.profileIsfMgdl,
            insulinDivisor = 55,
            TDD = 45.0
        )
        val meal = MealData(
            carbs = scenario.cobGrams,
            mealCOB = scenario.cobGrams,
            lastBolusTime = lastBolusMs,
            lastCarbTime = if (scenario.cobGrams > 0) nowMs - 15 * 60_000L else 0L
        )
        val rt = determineBasal.determine_basal(
            glucose_status = gs,
            currenttemp = CurrentTemp(duration = 0, rate = 0.0),
            iob_data_array = iobArr,
            profile = profile,
            autosens_data = AutosensResult(ratio = 1.0),
            meal_data = meal,
            microBolusAllowed = true,
            currentTime = nowMs,
            flatBGsDetected = false,
            dynIsfMode = true
        )
        return TwinDecision(
            rateUhr = rt.rate,
            durationMin = rt.duration,
            smbUnits = rt.units ?: 0.0,
            reason = rt.reason.toString()
        )
    }
}

data class SimSceneDef(
    val name: String,
    var enabled: Boolean,
    val durationMinutes: Int,
    val profilePercentage: Int? = null,
    val tempTargetMgdl: Double? = null,
    val smbEnabledOverride: Boolean? = null
)

data class RunningSimScene(
    val defSnapshot: SimSceneDef,
    val startMs: Long,
    val endMs: Long
)

/**
 * Backing state machine for AndroidAPS AutomationRuntime + SceneAutomationApiImpl:
 * - 5-minute per-rule cooldown (AutomationEventObject.shouldRun: lastRun <= now - 5 min)
 * - ActionSMBChange (toggles BooleanKey.ApsUseSmb)
 * - Scene latch: runScene returns false when disabled; setEnabled(false) clears flag without stopping active scene.
 */
class AutomationTestHarness(scenes: List<SimSceneDef> = emptyList()) {
    private val sceneMap = scenes.associateBy { it.name }.toMutableMap()
    private val ruleLastRunMs = mutableMapOf<String, Long>()
    private var activeScene: RunningSimScene? = null
    private var smbEnabled: Boolean = true

    companion object {
        const val RULE_COOLDOWN_MS = 5 * 60_000L
    }

    fun setSceneEnabled(name: String, enabled: Boolean) {
        sceneMap[name]?.enabled = enabled
    }

    fun runScene(name: String, nowMs: Long): Boolean {
        val def = sceneMap[name] ?: return false
        if (!def.enabled) return false // SceneDisabled no-op per SceneAutomationApiImpl.kt
        activeScene = RunningSimScene(
            defSnapshot = def.copy(),
            startMs = nowMs,
            endMs = nowMs + def.durationMinutes * 60_000L
        )
        def.smbEnabledOverride?.let { smbEnabled = it }
        return true
    }

    fun activeSceneAt(nowMs: Long): RunningSimScene? {
        val cur = activeScene ?: return null
        return if (nowMs in cur.startMs until cur.endMs) cur else null
    }

    fun activeSceneNameAt(nowMs: Long): String? = activeSceneAt(nowMs)?.defSnapshot?.name

    fun fireRuleWith5MinCooldown(
        ruleId: String,
        nowMs: Long,
        smbToggleTo: Boolean? = null
    ): Boolean {
        val last = ruleLastRunMs[ruleId]
        if (last != null && last > nowMs - RULE_COOLDOWN_MS) {
            return false
        }
        smbToggleTo?.let { smbEnabled = it }
        ruleLastRunMs[ruleId] = nowMs
        return true
    }

    fun isSmbEnabled(): Boolean = smbEnabled
}
