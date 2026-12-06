package sim

import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.AutosensResult
import app.aaps.core.interfaces.aps.CurrentTemp
import app.aaps.core.interfaces.aps.MealData
import app.aaps.core.interfaces.aps.OapsProfile
import app.aaps.core.interfaces.aps.RoundUtil
import app.aaps.core.interfaces.profile.SimProfileUtil
import app.aaps.core.interfaces.utils.fabric.NoopFabricPrivacy
import app.aaps.plugins.aps.openAPSSMB.DetermineBasalSMB
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Serializable
data class WindowMetrics(
    val label: String,
    val evaluatedRuns: Int,
    val fullMatchPct: Double,
    val rateMatchPct: Double,
    val smbMatchPct: Double,
    val rateMaeUhr: Double,
    val smbMaeUnits: Double,
    val iobMaeUnits: Double,
    val cobMaeGrams: Double,
    val varSensMaeMgdl: Double,
    val sensRatioMae: Double,
    val mismatchTaxonomy: Map<String, Int>
)

@Serializable
data class MismatchSample(
    val deliverAt: String,
    val category: String,
    val bgMgdl: Double,
    val sugRate: Double?,
    val twinRate: Double?,
    val sugSmb: Double,
    val twinSmb: Double,
    val sugIob: Double?,
    val twinIob: Double,
    val sugCob: Double?,
    val twinCob: Double,
    val sugVarSens: Double?,
    val twinVarSens: Double,
    val sugSensRatio: Double?,
    val twinSensRatio: Double,
    val currentTempRate: Double,
    val currentTempDur: Int,
    val sugReasonSnippet: String,
    val twinReasonSnippet: String
)

@Serializable
data class GateM1Report(
    val totalDedupedRuns: Int,
    val gateM1a: Map<String, WindowMetrics>,
    val gateM1b: Map<String, WindowMetrics>,
    val topMismatchesGateM1b: List<MismatchSample>
)

object GateM1Runner {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private fun parseProfileJson(
        profileJsonStr: String,
        fallbackName: String,
        defaultPeakMin: Int,
        defaultDiaHours: Double
    ): BaseProfileSchedule? {
        val obj = runCatching { json.parseToJsonElement(profileJsonStr).jsonObject }.getOrNull() ?: return null
        val units = obj["units"]?.jsonPrimitive?.content ?: "mmol"
        val isMmol = units.lowercase().contains("mmol")
        val tz = obj["timezone"]?.jsonPrimitive?.content ?: "Europe/London"
        val icfg = obj["iCfg"]?.jsonObject
        val diaH = icfg?.get("insulinEndTime")?.jsonPrimitive?.longOrNull?.let { it / 3_600_000.0 }
            ?: obj["dia"]?.jsonPrimitive?.doubleOrNull
            ?: defaultDiaHours
        val peakM = icfg?.get("insulinPeakTime")?.jsonPrimitive?.longOrNull?.let { (it / 60_000L).toInt() }
            ?: defaultPeakMin

        fun parseBlocks(key: String): List<TimedBlock> {
            val arr = obj[key]?.jsonArray ?: return emptyList()
            return arr.mapNotNull { el ->
                val o = el.jsonObject
                val sec = o["timeAsSeconds"]?.jsonPrimitive?.intOrNull ?: parseTimeSec(o["time"]?.jsonPrimitive?.content)
                val v = o["value"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                TimedBlock(sec, v)
            }.sortedBy { it.timeAsSeconds }
        }

        val lowBlocks = parseBlocks("target_low")
        val highBlocks = parseBlocks("target_high")
        val targetBlocks = lowBlocks.mapIndexed { idx, lb ->
            val hb = highBlocks.getOrNull(idx) ?: lb
            TimedTargetBlock(lb.timeAsSeconds, lb.value, hb.value)
        }
        return BaseProfileSchedule(
            name = fallbackName,
            isMmol = isMmol,
            timezoneId = tz,
            diaHours = diaH,
            peakMinutes = peakM,
            basalBlocks = parseBlocks("basal"),
            isfBlocks = parseBlocks("sens"),
            icBlocks = parseBlocks("carbratio"),
            targetBlocks = targetBlocks
        )
    }

    private fun parseTimeSec(t: String?): Int {
        if (t.isNullOrBlank()) return 0
        val parts = t.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return h * 3600 + m * 60
    }

    private fun parseIsoMs(iso: String?): Long? =
        if (iso.isNullOrBlank()) null else runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()

    private class MetricsAccumulator(val label: String) {
        var count = 0
        var fullOk = 0
        var rateOk = 0
        var smbOk = 0
        var sumRateErr = 0.0
        var rateErrCount = 0
        var sumSmbErr = 0.0
        var sumIobErr = 0.0
        var iobErrCount = 0
        var sumCobErr = 0.0
        var cobErrCount = 0
        var sumVarSensErr = 0.0
        var varSensErrCount = 0
        var sumRatioErr = 0.0
        var ratioErrCount = 0
        val taxonomy = mutableMapOf<String, Int>()

        fun add(
            comp: DecisionComparison,
            sugIob: Double?, twinIob: Double,
            sugCob: Double?, twinCob: Double,
            sugVarSens: Double?, twinVarSens: Double,
            sugRatio: Double?, twinRatio: Double
        ) {
            count++
            if (comp.fullMatched) fullOk++
            if (comp.rateMatched) rateOk++
            if (comp.smbMatched) smbOk++
            comp.rateDiffUhr?.let {
                sumRateErr += abs(it)
                rateErrCount++
            }
            sumSmbErr += abs(comp.smbDiffUnits)
            sugIob?.let { sumIobErr += abs(twinIob - it); iobErrCount++ }
            sugCob?.let { sumCobErr += abs(twinCob - it); cobErrCount++ }
            sugVarSens?.let { sumVarSensErr += abs(twinVarSens - it); varSensErrCount++ }
            sugRatio?.let { sumRatioErr += abs(twinRatio - it); ratioErrCount++ }
            comp.mismatchCategory?.let { cat -> taxonomy[cat] = (taxonomy[cat] ?: 0) + 1 }
        }

        fun toMetrics(): WindowMetrics {
            val d = count.coerceAtLeast(1).toDouble()
            fun r2(v: Double) = round(v * 100.0) / 100.0
            fun r3(v: Double) = round(v * 1000.0) / 1000.0
            return WindowMetrics(
                label = label,
                evaluatedRuns = count,
                fullMatchPct = r2(100.0 * fullOk / d),
                rateMatchPct = r2(100.0 * rateOk / d),
                smbMatchPct = r2(100.0 * smbOk / d),
                rateMaeUhr = r3(sumRateErr / rateErrCount.coerceAtLeast(1)),
                smbMaeUnits = r3(sumSmbErr / d),
                iobMaeUnits = r3(sumIobErr / iobErrCount.coerceAtLeast(1)),
                cobMaeGrams = r2(sumCobErr / cobErrCount.coerceAtLeast(1)),
                varSensMaeMgdl = r2(sumVarSensErr / varSensErrCount.coerceAtLeast(1)),
                sensRatioMae = r3(sumRatioErr / ratioErrCount.coerceAtLeast(1)),
                mismatchTaxonomy = taxonomy.entries.sortedByDescending { it.value }.associate { it.key to it.value }
            )
        }
    }

    fun runFromFile(replayPath: String, outPath: String?, sinceIso: String? = null): GateM1Report {
        val root = json.parseToJsonElement(File(replayPath).readText()).jsonObject
        val cfg = root["controllerConfig"]!!.jsonObject
        val entriesArr = root["entries"]!!.jsonArray
        val treatmentsArr = root["treatments"]!!.jsonArray
        val runsArr = root["dedupedLoopRuns"]!!.jsonArray

        val defaultPeak = cfg["insulinPeakMinutes"]?.jsonPrimitive?.intOrNull ?: 75
        val defaultDia = cfg["insulinDiaHours"]?.jsonPrimitive?.doubleOrNull ?: 9.0
        val useDynIsf = cfg["useDynamicSensitivity"]?.jsonPrimitive?.booleanOrNull ?: true
        val dynIsfAdjustPct = cfg["dynIsfAdjustPercent"]?.jsonPrimitive?.doubleOrNull ?: 75.0
        val dynIsfAdjustSens = cfg["dynIsfAdjustSensitivity"]?.jsonPrimitive?.booleanOrNull ?: true
        val useSmb = cfg["useSmb"]?.jsonPrimitive?.booleanOrNull ?: true
        val useUam = cfg["useUam"]?.jsonPrimitive?.booleanOrNull ?: true
        val enableSmbAlways = cfg["enableSmbAlways"]?.jsonPrimitive?.booleanOrNull ?: false
        val enableSmbWithCob = cfg["enableSmbWithCob"]?.jsonPrimitive?.booleanOrNull ?: true
        val enableSmbAfterCarbs = cfg["enableSmbAfterCarbs"]?.jsonPrimitive?.booleanOrNull ?: true
        val enableSmbWithTt = cfg["enableSmbWithTempTarget"]?.jsonPrimitive?.booleanOrNull ?: false
        val enableSmbWithHighTt = cfg["enableSmbWithHighTempTarget"]?.jsonPrimitive?.booleanOrNull ?: false
        val sensRaisesTarget = cfg["sensitivityRaisesTarget"]?.jsonPrimitive?.booleanOrNull ?: false
        val maxBasalPref = cfg["maxBasal"]?.jsonPrimitive?.doubleOrNull ?: 6.0
        val maxIobSmb = cfg["maxIobSmb"]?.jsonPrimitive?.doubleOrNull ?: 15.0
        val maxDailyMult = cfg["maxDailySafetyMultiplier"]?.jsonPrimitive?.doubleOrNull ?: 3.0
        val curBasalMult = cfg["currentBasalSafetyMultiplier"]?.jsonPrimitive?.doubleOrNull ?: 4.0
        val min5mCi = cfg["min5mCarbImpactSmb"]?.jsonPrimitive?.doubleOrNull ?: 8.0
        val absorptionCutoffH = cfg["absorptionCutoff"]?.jsonPrimitive?.doubleOrNull ?: 6.0
        val smbInterval = cfg["smbIntervalMinutes"]?.jsonPrimitive?.intOrNull ?: 3
        val smbMaxMin = cfg["smbMaxMinutes"]?.jsonPrimitive?.intOrNull ?: 30
        val uamSmbMaxMin = cfg["uamSmbMaxMinutes"]?.jsonPrimitive?.intOrNull ?: 30
        val carbsReqThresh = cfg["carbsReqThreshold"]?.jsonPrimitive?.intOrNull ?: 2
        val bolusSnoozeDiv = cfg["bolusSnoozeDiaDivisor"]?.jsonPrimitive?.doubleOrNull ?: 2.0

        // 1. Parse SGV entries (ascending)
        val allSgvs = entriesArr.mapNotNull { el ->
            val o = el.jsonObject
            if (o["isValid"]?.jsonPrimitive?.booleanOrNull == false) return@mapNotNull null
            val t = o["date"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val v = o["sgv"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
            SgvSample(t, v)
        }.sortedBy { it.timestampMs }

        // Index enacted durations near temp basal starts (to avoid Nightscout truncation hindsight)
        val enactedDurEvents = runsArr.mapNotNull { el ->
            val o = el.jsonObject
            val en = o["enacted"] as? JsonObject ?: return@mapNotNull null
            val dur = en["duration"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val ts = parseIsoMs(en["timestamp"]?.jsonPrimitive?.content)
                ?: parseIsoMs(en["deliverAt"]?.jsonPrimitive?.content)
                ?: o["deliverAtMs"]?.jsonPrimitive?.longOrNull
                ?: return@mapNotNull null
            ts to dur
        }.sortedBy { it.first }

        fun findEnactedDurationNear(tbStartMs: Long): Int? {
            var bestDur: Int? = null
            var bestDt = 60_000L
            for ((ts, dur) in enactedDurEvents) {
                val dt = abs(ts - tbStartMs)
                if (dt <= bestDt) {
                    bestDt = dt
                    bestDur = dur
                }
                if (ts > tbStartMs + 60_000L) break
            }
            return bestDur
        }

        // 2. Parse treatments
        val profileSwitches = mutableListOf<ProfileSwitchEvent>()
        val boluses = mutableListOf<BolusSample>()
        val carbs = mutableListOf<CarbSample>()
        val tempBasals = mutableListOf<RawTempBasalRecord>()
        val tempTargets = mutableListOf<TempTargetEvent>()

        for (el in treatmentsArr) {
            val o = el.jsonObject
            if (o["isValid"]?.jsonPrimitive?.booleanOrNull == false) continue
            val type = o["eventType"]?.jsonPrimitive?.content ?: continue
            val ts = o["date"]?.jsonPrimitive?.longOrNull ?: parseIsoMs(o["created_at"]?.jsonPrimitive?.content) ?: continue

            val ins = o["insulin"]?.jsonPrimitive?.doubleOrNull
            if (ins != null && ins > 0.0) {
                val isSmb = o["type"]?.jsonPrimitive?.content == "SMB"
                boluses.add(BolusSample(ts, ins, isSmb))
            }
            val cb = o["carbs"]?.jsonPrimitive?.doubleOrNull
            if (cb != null && cb > 0.0) {
                val carbDurMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                    ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                    ?: 0L
                carbs.addAll(CarbExpander.expand(ts, cb, carbDurMs))
            }

            when (type) {
                "Profile Switch" -> {
                    val pj = o["profileJson"]?.jsonPrimitive?.content ?: continue
                    val name = o["originalProfileName"]?.jsonPrimitive?.content
                        ?: o["profile"]?.jsonPrimitive?.content ?: "Profile"
                    val sched = parseProfileJson(pj, name, defaultPeak, defaultDia) ?: continue
                    val pct = o["percentage"]?.jsonPrimitive?.intOrNull ?: 100
                    val origDurMs = o["originalDuration"]?.jsonPrimitive?.longOrNull
                    val storedDurMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    val causalDurMs = when {
                        origDurMs != null && origDurMs > 0L -> origDurMs
                        else -> storedDurMs
                    }
                    val tsHours = o["timeshift"]?.jsonPrimitive?.longOrNull?.let { (it / 3_600_000L).toInt() } ?: 0
                    profileSwitches.add(ProfileSwitchEvent(ts, sched, pct, causalDurMs, tsHours))
                }
                "Temp Basal" -> {
                    val rate = o["absolute"]?.jsonPrimitive?.doubleOrNull
                        ?: o["rate"]?.jsonPrimitive?.doubleOrNull
                        ?: continue
                    val durMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    val enactedDur = findEnactedDurationNear(ts)
                    tempBasals.add(RawTempBasalRecord(ts, rate, durMs, enactedDur))
                }
                "Temporary Target" -> {
                    val durMs = o["durationInMilliseconds"]?.jsonPrimitive?.longOrNull
                        ?: o["duration"]?.jsonPrimitive?.doubleOrNull?.let { (it * 60_000.0).toLong() }
                        ?: 0L
                    var top = o["targetTop"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                    var bot = o["targetBottom"]?.jsonPrimitive?.doubleOrNull ?: top
                    val units = o["units"]?.jsonPrimitive?.content ?: "mg/dl"
                    if (units.lowercase().contains("mmol") && top in 1.0..29.9) {
                        top *= Constants.MMOLL_TO_MGDL
                        bot *= Constants.MMOLL_TO_MGDL
                    }
                    tempTargets.add(TempTargetEvent(ts, durMs, bot, top))
                }
            }
        }

        boluses.sortBy { it.timestampMs }
        carbs.sortBy { it.timestampMs }
        tempBasals.sortBy { it.startMs }
        val profileTimeline = ProfileTimeline(profileSwitches, profileRevertCommitLatencyMs = 5_000L)
        val ttTimeline = TempTargetTimeline(tempTargets)

        val minDataMs = allSgvs.first().timestampMs
        val maxDataMs = allSgvs.last().timestampMs + 600_000L
        val tddEngine = TddCalculatorEngine(
            startMs = minDataMs,
            endMs = maxDataMs,
            boluses = boluses,
            tempBasals = tempBasals,
            carbs = carbs,
            profileTimeline = profileTimeline
        )

        val determineBasal = DetermineBasalSMB(SimProfileUtil(useMmol = true), NoopFabricPrivacy)
        val zone = ZoneId.of("Europe/London")

        fun isEveningToMorning(tsMs: Long): Boolean {
            val z = Instant.ofEpochMilli(tsMs).atZone(zone)
            val m = z.hour * 60 + z.minute
            return m >= 18 * 60 || m <= 7 * 60 + 30
        }

        fun isOvernightSleep(tsMs: Long): Boolean {
            val z = Instant.ofEpochMilli(tsMs).atZone(zone)
            val m = z.hour * 60 + z.minute
            return m <= 7 * 60 + 30
        }

        val accAAll = MetricsAccumulator("all")
        val accAEve = MetricsAccumulator("evening_1800_0730")
        val accAOvn = MetricsAccumulator("overnight_0000_0730")
        val accASinceAll = MetricsAccumulator("since_all")
        val accASinceOvn = MetricsAccumulator("since_overnight_0000_0730")

        val accBAll = MetricsAccumulator("all")
        val accBEve = MetricsAccumulator("evening_1800_0730")
        val accBOvn = MetricsAccumulator("overnight_0000_0730")
        val accBSinceAll = MetricsAccumulator("since_all")
        val accBSinceOvn = MetricsAccumulator("since_overnight_0000_0730")

        val sinceCutoffMs = parseIsoMs(sinceIso)
        val mismatchesB = mutableListOf<MismatchSample>()

        // Causal variable_sens buffer generated purely by our own twin (for Gate -1b IsfForCarbs!)
        // Seed the 24h BEFORE the first eval run purely from our own causal DynISF calculation on SGVs!
        val firstRunMs = runsArr.first().jsonObject["deliverAtMs"]!!.jsonPrimitive.longOrNull!!
        val twinSensHistory = mutableListOf<LoopSensSample>()
        for (sgv in allSgvs) {
            if (sgv.timestampMs < firstRunMs - 24 * 3_600_000L) continue
            if (sgv.timestampMs >= firstRunMs) break
            val p = profileTimeline.resolveAt(sgv.timestampMs) ?: continue
            val t5 = tddEngine.computeFivePartAt(sgv.timestampMs) ?: continue
            val wTdd = DynIsfMath.weightedTdd(t5.tddLast4h, t5.tddLast8to4h, t5.tdd1d, t5.tdd7d, dynIsfAdjustPct, p.percentage)
            if (wTdd > 0.0 && sgv.mgdl > 39.0) {
                twinSensHistory.add(LoopSensSample(sgv.timestampMs, DynIsfMath.variableIsfRoundedMgdl(wTdd, sgv.mgdl, p.peakMinutes)))
            }
        }

        // Helper for upper-bound SGV slicing (all SGVs with timestamp <= nowMs)
        var sgvEndPtr = 0
        var bolusEndPtr = 0
        var carbEndPtr = 0
        var tbEndPtr = 0
        val pastIobCache = HashMap<Long, app.aaps.core.interfaces.aps.IobTotal>(16384)
        // Causal buffer of our own twin's prior commanded (nowMs, rate, durationMin) for fallback when Nightscout omits enacted
        val twinPriorTbCommands = ArrayDeque<Triple<Long, Double, Int>>(64)

        for (runIdx in runsArr.indices) {
            val runObj = runsArr[runIdx].jsonObject
            val nowMs = runObj["deliverAtMs"]!!.jsonPrimitive.longOrNull!!
            val deliverAtIso = runObj["deliverAt"]!!.jsonPrimitive.content
            val sug = runObj["suggested"]!!.jsonObject

            while (sgvEndPtr < allSgvs.size && allSgvs[sgvEndPtr].timestampMs <= nowMs) sgvEndPtr++
            while (bolusEndPtr < boluses.size && boluses[bolusEndPtr].timestampMs <= nowMs) bolusEndPtr++
            while (carbEndPtr < carbs.size && carbs[carbEndPtr].timestampMs <= nowMs) carbEndPtr++
            while (tbEndPtr < tempBasals.size && tempBasals[tbEndPtr].startMs <= nowMs) tbEndPtr++
            if (sgvEndPtr < 4) continue

            // Extract up to 10h of newest-first SGVs
            val tenHoursAgo = nowMs - 10 * 3_600_000L
            val recentSgvsNewestFirst = ArrayList<SgvSample>(130)
            for (k in sgvEndPtr - 1 downTo 0) {
                val s = allSgvs[k]
                if (s.timestampMs < tenHoursAgo) break
                recentSgvsNewestFirst.add(s)
            }
            if (recentSgvsNewestFirst.size < 2) continue

            val profile = profileTimeline.resolveAt(nowMs) ?: continue
            val pumpBaseBasal = RoundUtil.roundTo(profile.currentBasalUhr, 0.05)
            val pumpMaxDailyBasal = RoundUtil.roundTo(profile.maxDailyBasalUhr, 0.05)
            val activeTt = ttTimeline.resolveAt(nowMs)
            val isTempTarget = activeTt != null
            val minBg = if (activeTt != null) activeTt.lowMgdl else RoundUtil.roundTo(profile.targetLowMgdl, 0.1)
            val maxBg = if (activeTt != null) activeTt.highMgdl else RoundUtil.roundTo(profile.targetHighMgdl, 0.1)
            val targetBg = if (activeTt != null) activeTt.midMgdl else profile.targetMidMgdl

            // Causal CurrentTemp (with causal twin-prior duration fallback if Nightscout omitted enacted)
            val latestTbBeforeNow = if (tbEndPtr > 0) tempBasals[tbEndPtr - 1] else null
            val twinFallbackDur = if (latestTbBeforeNow != null && latestTbBeforeNow.enactedDurationMinAtStart == null) {
                twinPriorTbCommands.lastOrNull { (cmdMs, cmdRate, _) ->
                    cmdMs in (latestTbBeforeNow.startMs - 60_000L)..(latestTbBeforeNow.startMs + 5_000L) &&
                        abs(cmdRate - latestTbBeforeNow.rateUhr) <= 0.055
                }?.third
            } else null
            val tbSnap = CausalTempBasalResolver.resolveAt(
                records = tempBasals,
                scheduledBasalUhr = pumpBaseBasal,
                nowMs = nowMs,
                fallbackPlannedDurationMin = twinFallbackDur
            )
            val currentTemp = CurrentTemp(
                duration = if (tbSnap.isActive) round(tbSnap.remainingMinutes).toInt().coerceAtLeast(0) else 0,
                rate = if (tbSnap.isActive) tbSnap.rateUhr else 0.0,
                minutesrunning = if (tbSnap.isActive) tbSnap.runningMinutes else null
            )

            // Causal GlucoseStatus
            val buckets = Oref1CobReconstructor.buildBucketsNewestFirst(recentSgvsNewestFirst, maxHoursBack = 10.0)
            val gs = Oref1CobReconstructor.computeGlucoseStatus(buckets) ?: continue

            // Causal 5-part TDD + DynISF
            val tdd5 = tddEngine.computeFivePartAt(nowMs)
            val weightedTdd = if (tdd5 != null) {
                DynIsfMath.weightedTdd(tdd5.tddLast4h, tdd5.tddLast8to4h, tdd5.tdd1d, tdd5.tdd7d, dynIsfAdjustPct, profile.percentage)
            } else 0.0
            val varSensB = if (useDynIsf && weightedTdd > 0.0 && gs.glucose > 0.0) {
                DynIsfMath.variableIsfRoundedMgdl(weightedTdd, gs.glucose, profile.peakMinutes)
            } else 0.0
            val effectiveDynIsf = useDynIsf && tdd5 != null && weightedTdd > 0.0 && varSensB > 0.0

            val autosensB = if (effectiveDynIsf) {
                DynIsfSensitivityRatio.computeRatio(
                    adjustSensitivity = dynIsfAdjustSens,
                    tddLast24h = tdd5.tddLast24h,
                    tdd7d = tdd5.tdd7d,
                    tddLast24hCarbs = tdd5.tddLast24hCarbs,
                    tdd7dCarbs = tdd5.tdd7dAvgCarbs,
                    all7DaysHaveCarbs = tdd5.tdd7dAllDaysHaveCarbs
                )
            } else AutosensResult(ratio = 1.0)

            // Max basal constraint per OpenAPSSMBPlugin + SafetyPlugin.applyBasalConstraints
            val effMaxBasal = SafetyBasalConstraint.maxBasalAllowed(
                maxBasalPref = maxBasalPref,
                pumpCurrentBasalUhr = pumpBaseBasal,
                pumpMaxDailyBasalUhr = pumpMaxDailyBasal,
                currentBasalMultiplier = curBasalMult,
                maxDailyMultiplier = maxDailyMult,
                pumpTempAbsoluteStep = 0.05
            )

            // Causal COB + MealData using ONLY twin's own prior causal variable_sens!
            val newestSgvMs = recentSgvsNewestFirst.first().timestampMs
            val lastDbTriggerMs = maxOf(
                newestSgvMs,
                if (bolusEndPtr > 0) boluses[bolusEndPtr - 1].timestampMs else 0L,
                if (carbEndPtr > 0) carbs[carbEndPtr - 1].timestampMs else 0L,
                if (tbEndPtr > 0) tempBasals[tbEndPtr - 1].startMs else 0L
            )
            val autosensCalcTimeMs = minOf(nowMs, lastDbTriggerMs + 2_000L)
            val isfForCarbsB = IsfForCarbsLookup(twinSensHistory)
            val mealDataB = Oref1CobReconstructor.computeMealData(
                nowMs = nowMs,
                sgvsNewestFirst = recentSgvsNewestFirst,
                boluses = boluses,
                tempBasals = tempBasals,
                carbs = carbs,
                profileTimeline = profileTimeline,
                isfForCarbs = isfForCarbsB,
                min5mCarbImpact = min5mCi,
                absorptionCutoffHours = absorptionCutoffH,
                pastIobCache = pastIobCache,
                autosensCalcTimeMs = autosensCalcTimeMs
            )

            // Causal IOB array[48]
            val iobArrB = IobHistoryMath.calculateSmbIobArray(
                nowMs = nowMs,
                boluses = boluses,
                tempBasals = tempBasals,
                profileTimeline = profileTimeline,
                sensitivityRatio = autosensB.ratio,
                exerciseMode = false,
                halfBasalExerciseTarget = 160,
                isTempTarget = isTempTarget,
                effectiveTargetMgdl = targetBg,
                bolusSnoozeDivisor = bolusSnoozeDiv
            )

            val oapsProfileB = OapsProfile(
                max_iob = maxIobSmb,
                max_daily_basal = pumpMaxDailyBasal,
                max_basal = effMaxBasal,
                min_bg = minBg,
                max_bg = maxBg,
                target_bg = targetBg,
                carb_ratio = profile.icGramsPerU,
                sens = profile.isfMgdl,
                max_daily_safety_multiplier = maxDailyMult,
                current_basal_safety_multiplier = curBasalMult,
                sensitivity_raises_target = sensRaisesTarget,
                skip_neutral_temps = false,
                enableUAM = useUam,
                SMBInterval = smbInterval,
                enableSMB_with_COB = useSmb && enableSmbWithCob,
                enableSMB_with_temptarget = useSmb && enableSmbWithTt,
                allowSMB_with_high_temptarget = useSmb && enableSmbWithHighTt,
                enableSMB_always = useSmb && enableSmbAlways,
                enableSMB_after_carbs = useSmb && enableSmbAfterCarbs,
                maxSMBBasalMinutes = smbMaxMin,
                maxUAMSMBBasalMinutes = uamSmbMaxMin,
                bolus_increment = 0.05,
                carbsReqThreshold = carbsReqThresh,
                current_basal = pumpBaseBasal,
                temptargetSet = isTempTarget,
                out_units = "mmol/L",
                lgsThreshold = 67,
                variable_sens = varSensB,
                insulinDivisor = DynIsfMath.insulinDivisor(profile.peakMinutes),
                TDD = weightedTdd
            )

            val rtB = determineBasal.determine_basal(
                glucose_status = gs,
                currenttemp = currentTemp,
                iob_data_array = iobArrB,
                profile = oapsProfileB,
                autosens_data = autosensB,
                meal_data = mealDataB,
                microBolusAllowed = useSmb,
                currentTime = nowMs,
                flatBGsDetected = false,
                dynIsfMode = effectiveDynIsf
            )

            // Record our twin's own causal variable_sens for future IsfForCarbs lookups
            if (varSensB > 0.0 && rtB.eventualBG != null) {
                twinSensHistory.add(LoopSensSample(nowMs, varSensB))
            }
            // Record our twin's own causal temp basal command for future enacted-missing fallback
            val cmdRate = rtB.rate
            val cmdDur = rtB.duration
            if (cmdRate != null && cmdDur != null && cmdDur > 0) {
                twinPriorTbCommands.addLast(Triple(nowMs, RoundUtil.roundTo(cmdRate, 0.05), cmdDur))
                if (twinPriorTbCommands.size > 32) twinPriorTbCommands.removeFirst()
            }

            // Ground truth suggested fields (used ONLY for scoring & Gate -1a diagnostic)
            val sugRate = sug["rate"]?.jsonPrimitive?.doubleOrNull
            val sugDur = sug["duration"]?.jsonPrimitive?.intOrNull
            val sugUnits = sug["units"]?.jsonPrimitive?.doubleOrNull
            val sugIob = sug["IOB"]?.jsonPrimitive?.doubleOrNull
            val sugCob = sug["COB"]?.jsonPrimitive?.doubleOrNull
            val sugVarSens = sug["variable_sens"]?.jsonPrimitive?.doubleOrNull
            val sugRatio = sug["sensitivityRatio"]?.jsonPrimitive?.doubleOrNull
            val sugTarget = sug["targetBG"]?.jsonPrimitive?.doubleOrNull
            val sugReason = sug["reason"]?.jsonPrimitive?.content ?: ""

            val compB = GateM1Scorer.scoreDecision(
                suggestedRate = sugRate,
                suggestedDuration = sugDur,
                suggestedUnits = sugUnits,
                currentTempRate = currentTemp.rate,
                currentTempDuration = currentTemp.duration,
                twinRate = rtB.rate,
                twinDuration = rtB.duration,
                twinUnits = rtB.units
            )

            val inEve = isEveningToMorning(nowMs)
            val inOvn = isOvernightSleep(nowMs)
            val inSince = sinceCutoffMs == null || nowMs >= sinceCutoffMs

            accBAll.add(compB, sugIob, iobArrB[0].iob, sugCob, mealDataB.mealCOB, sugVarSens, varSensB, sugRatio, autosensB.ratio)
            if (inEve) accBEve.add(compB, sugIob, iobArrB[0].iob, sugCob, mealDataB.mealCOB, sugVarSens, varSensB, sugRatio, autosensB.ratio)
            if (inOvn) accBOvn.add(compB, sugIob, iobArrB[0].iob, sugCob, mealDataB.mealCOB, sugVarSens, varSensB, sugRatio, autosensB.ratio)
            if (sinceCutoffMs != null && inSince) accBSinceAll.add(compB, sugIob, iobArrB[0].iob, sugCob, mealDataB.mealCOB, sugVarSens, varSensB, sugRatio, autosensB.ratio)
            if (sinceCutoffMs != null && inSince && inOvn) accBSinceOvn.add(compB, sugIob, iobArrB[0].iob, sugCob, mealDataB.mealCOB, sugVarSens, varSensB, sugRatio, autosensB.ratio)

            if (!compB.fullMatched && inSince && mismatchesB.size < 25) {
                mismatchesB.add(
                    MismatchSample(
                        deliverAt = deliverAtIso,
                        category = compB.mismatchCategory ?: "UNKNOWN",
                        bgMgdl = gs.glucose,
                        sugRate = sugRate,
                        twinRate = rtB.rate,
                        sugSmb = sugUnits ?: 0.0,
                        twinSmb = rtB.units ?: 0.0,
                        sugIob = sugIob,
                        twinIob = iobArrB[0].iob,
                        sugCob = sugCob,
                        twinCob = RoundUtil.roundTo(mealDataB.mealCOB, 0.1),
                        sugVarSens = sugVarSens,
                        twinVarSens = varSensB,
                        sugSensRatio = sugRatio,
                        twinSensRatio = RoundUtil.roundTo(autosensB.ratio, 0.001),
                        currentTempRate = currentTemp.rate,
                        currentTempDur = currentTemp.duration,
                        sugReasonSnippet = sugReason.take(180),
                        twinReasonSnippet = rtB.reason.toString().take(180)
                    )
                )
            }

            // Gate -1a (diagnostic isolation: inject devicestatus-logged COB, sensitivityRatio, variable_sens, targetBG)
            val parsedReason = SuggestedReasonParser.parse(sugReason)
            val ratioA = sugRatio ?: autosensB.ratio
            val varSensA = sugVarSens ?: varSensB
            val cobA = sugCob ?: parsedReason.cobGrams ?: mealDataB.mealCOB
            val targetA = sugTarget ?: targetBg
            val iobArrA = if (abs(ratioA - autosensB.ratio) < 1e-4) iobArrB else {
                IobHistoryMath.calculateSmbIobArray(
                    nowMs = nowMs,
                    boluses = boluses,
                    tempBasals = tempBasals,
                    profileTimeline = profileTimeline,
                    sensitivityRatio = ratioA,
                    exerciseMode = false,
                    halfBasalExerciseTarget = 160,
                    isTempTarget = isTempTarget,
                    effectiveTargetMgdl = targetA,
                    bolusSnoozeDivisor = bolusSnoozeDiv
                )
            }
            val mealDataA = mealDataB.copy(mealCOB = cobA)
            val profileA = oapsProfileB.copy(
                target_bg = targetA,
                min_bg = if (isTempTarget) targetA else minBg,
                max_bg = if (isTempTarget) targetA else maxBg,
                variable_sens = varSensA
            )
            val rtA = determineBasal.determine_basal(
                glucose_status = gs,
                currenttemp = currentTemp,
                iob_data_array = iobArrA,
                profile = profileA,
                autosens_data = AutosensResult(ratio = ratioA),
                meal_data = mealDataA,
                microBolusAllowed = useSmb,
                currentTime = nowMs,
                flatBGsDetected = false,
                dynIsfMode = effectiveDynIsf
            )
            val compA = GateM1Scorer.scoreDecision(
                suggestedRate = sugRate,
                suggestedDuration = sugDur,
                suggestedUnits = sugUnits,
                currentTempRate = currentTemp.rate,
                currentTempDuration = currentTemp.duration,
                twinRate = rtA.rate,
                twinDuration = rtA.duration,
                twinUnits = rtA.units
            )
            accAAll.add(compA, sugIob, iobArrA[0].iob, sugCob, cobA, sugVarSens, varSensA, sugRatio, ratioA)
            if (inEve) accAEve.add(compA, sugIob, iobArrA[0].iob, sugCob, cobA, sugVarSens, varSensA, sugRatio, ratioA)
            if (inOvn) accAOvn.add(compA, sugIob, iobArrA[0].iob, sugCob, cobA, sugVarSens, varSensA, sugRatio, ratioA)
            if (sinceCutoffMs != null && inSince) accASinceAll.add(compA, sugIob, iobArrA[0].iob, sugCob, cobA, sugVarSens, varSensA, sugRatio, ratioA)
            if (sinceCutoffMs != null && inSince && inOvn) accASinceOvn.add(compA, sugIob, iobArrA[0].iob, sugCob, cobA, sugVarSens, varSensA, sugRatio, ratioA)
        }

        val mapA = linkedMapOf(
            "all" to accAAll.toMetrics(),
            "evening_1800_0730" to accAEve.toMetrics(),
            "overnight_0000_0730" to accAOvn.toMetrics()
        )
        val mapB = linkedMapOf(
            "all" to accBAll.toMetrics(),
            "evening_1800_0730" to accBEve.toMetrics(),
            "overnight_0000_0730" to accBOvn.toMetrics()
        )
        if (sinceCutoffMs != null) {
            mapA["since_all"] = accASinceAll.toMetrics()
            mapA["since_overnight"] = accASinceOvn.toMetrics()
            mapB["since_all"] = accBSinceAll.toMetrics()
            mapB["since_overnight"] = accBSinceOvn.toMetrics()
        }

        val report = GateM1Report(
            totalDedupedRuns = runsArr.size,
            gateM1a = mapA,
            gateM1b = mapB,
            topMismatchesGateM1b = mismatchesB
        )
        if (!outPath.isNullOrBlank()) {
            File(outPath).writeText(json.encodeToString(report))
        }
        return report
    }
}
