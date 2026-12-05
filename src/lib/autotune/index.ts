import { createRequire } from 'node:module';
import fs from 'node:fs';
import path from 'node:path';
import _ from 'lodash';
import { DateTime } from 'luxon';
import { Entry, ProfileRecord, ProfileSettings, Treatment } from '../schemas.js';
import {
  formatGlucose,
  GlucoseUnits,
  normalizeProfileValueToMgdl,
} from '../units.js';

export interface BasalEntry {
  start: string;
  minutes: number;
  rate: number;
}

export interface SensitivityEntry {
  i: number;
  start: string;
  sensitivity: number;
  offset: number;
  x: number;
  endOffset: number;
}

export interface ATProfileSettings {
  min_5m_carbimpact: number;
  dia: number;
  curve?: string;
  insulinPeakTime?: number;
  useCustomPeakTime?: boolean;
  basalprofile: BasalEntry[];
  isfProfile: {
    sensitivities: SensitivityEntry[];
  };
  carb_ratio: number;
  autosens_max: number;
  autosens_min: number;
}

export interface RunAutotuneOptions {
  units: GlucoseUnits;
  timezone: string;
  categorizeUamAsBasal?: boolean;
  profileName?: string;
  diaOverride?: number;
}

export interface HourlyBasalComparison {
  hour: string;
  currentRate: number;
  recommendedRate: number;
  delta: number;
  deltaPct: number;
}

export interface AutotuneResult {
  units: GlucoseUnits;
  timezone: string;
  profileUsed: string;
  diaHours: number;
  categorizeUamAsBasal: boolean;
  daysProcessed: number;
  isf: {
    current: number;
    recommended: number;
    currentMgdl: number;
    recommendedMgdl: number;
    deltaPct: number;
  };
  carbRatio: {
    current: number;
    recommended: number;
    deltaPct: number;
  };
  totalDailyBasal: {
    current: number;
    recommended: number;
    delta: number;
    deltaPct: number;
  };
  basalComparison: HourlyBasalComparison[];
  dataCounts: {
    basalPoints: number;
    isfPoints: number;
    csfPoints: number;
    crMeals: number;
  };
  hourlyBasalDeviationsMgdl: Array<{
    block: string;
    count: number;
    medianDeviation: number | null;
  }>;
}

function resolveVendorLibDir(): string {
  const candidates = [
    path.resolve(process.cwd(), 'dist/vendor/oref0-autotune/lib'),
    path.resolve(process.cwd(), 'src/vendor/oref0-autotune/lib'),
  ];
  for (const dir of candidates) {
    if (fs.existsSync(path.join(dir, 'autotune', 'index.js'))) {
      return dir;
    }
  }
  throw new Error(`Could not locate vendored oref0-autotune library in: ${candidates.join(', ')}`);
}

let cachedPrep: ((inputs: Record<string, unknown>) => any) | null = null;
let cachedCore: ((inputs: Record<string, unknown>) => any) | null = null;

function loadOref0Modules() {
  if (!cachedPrep || !cachedCore) {
    const libDir = resolveVendorLibDir();
    const req = createRequire(path.join(libDir, 'index.js'));
    cachedPrep = req('./autotune-prep/index.js');
    cachedCore = req('./autotune/index.js');
  }
  return { prepGenerate: cachedPrep!, autotuneCore: cachedCore! };
}

function timeToMinutes(timeStr: string): number {
  const [h, m] = timeStr.split(':').map(Number);
  return (h || 0) * 60 + (m || 0);
}

function padSeconds(timeStr: string): string {
  return timeStr.split(':').length === 2 ? `${timeStr}:00` : timeStr;
}

export function transformProfileToAutotune(
  input: ProfileSettings,
  diaOverride?: number,
): ATProfileSettings {
  const avgCarbRatio = input.carbratio.length
    ? input.carbratio.reduce((sum, c) => sum + c.value, 0) / input.carbratio.length
    : 10;

  const sortedBasal = [...input.basal].sort(
    (a, b) => timeToMinutes(a.time) - timeToMinutes(b.time),
  );
  const basalprofile: BasalEntry[] = sortedBasal.map((entry) => ({
    start: padSeconds(entry.time),
    minutes: timeToMinutes(entry.time),
    rate: Math.max(0.05, entry.value),
  }));

  const sortedSens = [...input.sens].sort(
    (a, b) => timeToMinutes(a.time) - timeToMinutes(b.time),
  );
  // oref0-autotune ALWAYS works in mg/dL internally
  const sensitivities: SensitivityEntry[] = sortedSens.map((entry, idx) => {
    const next = sortedSens[idx + 1];
    return {
      i: idx,
      start: padSeconds(entry.time),
      sensitivity: Math.round(normalizeProfileValueToMgdl(entry.value, input.units) * 100) / 100,
      offset: timeToMinutes(entry.time),
      x: 0,
      endOffset: next ? timeToMinutes(next.time) : 1440,
    };
  });

  // Ensure a single starting sensitivity average for oref0 core compatibility
  const avgSensMgdl = sensitivities.length
    ? sensitivities.reduce((s, item) => s + item.sensitivity, 0) / sensitivities.length
    : 50;

  return {
    min_5m_carbimpact: 8.0,
    dia: diaOverride ?? input.dia ?? 5,
    curve: 'rapid-acting',
    insulinPeakTime: 75,
    useCustomPeakTime: false,
    basalprofile,
    isfProfile: {
      sensitivities: sensitivities.length
        ? sensitivities
        : [{ i: 0, start: '00:00:00', sensitivity: avgSensMgdl, offset: 0, x: 0, endOffset: 1440 }],
    },
    carb_ratio: Math.max(2, Math.round(avgCarbRatio * 100) / 100),
    autosens_max: 1.2,
    autosens_min: 0.7,
  };
}

function expandTo24Hourly(basalprofile: BasalEntry[]): number[] {
  const sorted = [...basalprofile].sort((a, b) => a.minutes - b.minutes);
  const rates: number[] = [];
  for (let h = 0; h < 24; h++) {
    let rate = sorted[0]?.rate ?? 0.5;
    for (const slot of sorted) {
      if (slot.minutes <= h * 60) {
        rate = slot.rate;
      }
    }
    rates.push(rate);
  }
  return rates;
}

function round2(n: number): number {
  return Number.isFinite(n) ? Math.round(n * 100) / 100 : 0;
}

function round1(n: number): number {
  return Number.isFinite(n) ? Math.round(n * 10) / 10 : 0;
}

function median(vals: number[]): number | null {
  if (!vals.length) return null;
  const s = [...vals].sort((a, b) => a - b);
  const mid = Math.floor(s.length / 2);
  return s.length % 2 === 0 ? (s[mid - 1] + s[mid]) / 2 : s[mid];
}

export function runOref0Autotune(
  entries: Entry[],
  treatments: Treatment[],
  profiles: ProfileRecord[],
  options: RunAutotuneOptions,
): AutotuneResult {
  if (!profiles.length) {
    throw new Error('Cannot run autotune: no Nightscout profile found.');
  }
  if (!entries.length) {
    throw new Error('Cannot run autotune: no CGM entries found in date range.');
  }

  const latestProfile = profiles[0];
  const profileName =
    options.profileName && latestProfile.store[options.profileName]
      ? options.profileName
      : latestProfile.defaultProfile;
  const nsProfileSettings = latestProfile.store[profileName];
  if (!nsProfileSettings) {
    throw new Error(`Profile "${profileName}" not found.`);
  }

  const pumpProfile = transformProfileToAutotune(nsProfileSettings, options.diaOverride);
  let currentAutotune: ATProfileSettings = _.cloneDeep(pumpProfile);

  // Group entries by local date (YYYY-MM-DD) so we run oref0 autotune iteratively day-by-day
  // just like oref0-autotune.sh
  const dayBuckets = new Map<string, { entries: Entry[]; startMs: number; endMs: number }>();
  for (const e of entries) {
    if (typeof e.sgv !== 'number' || e.sgv <= 0) continue;
    const dt = DateTime.fromMillis(e.date, { zone: 'utc' }).setZone(options.timezone);
    if (!dt.isValid) continue;
    const dayKey = dt.toFormat('yyyy-MM-dd');
    if (!dayBuckets.has(dayKey)) {
      dayBuckets.set(dayKey, {
        entries: [],
        startMs: dt.startOf('day').toMillis(),
        endMs: dt.endOf('day').toMillis(),
      });
    }
    dayBuckets.get(dayKey)!.entries.push(e);
  }

  const sortedDays = Array.from(dayBuckets.entries()).sort(([a], [b]) => a.localeCompare(b));
  const { prepGenerate, autotuneCore } = loadOref0Modules();

  let totalBasalPts = 0;
  let totalIsfPts = 0;
  let totalCsfPts = 0;
  let totalCrMeals = 0;
  const basalDevsBy3h: number[][] = Array.from({ length: 8 }, () => []);

  // Silence noisy console.error diagnostics emitted inside vendored oref0
  const origConsoleError = console.error;
  console.error = () => {};

  let daysProcessed = 0;
  try {
    for (const [, bucket] of sortedDays) {
      if (bucket.entries.length < 36) continue; // skip days with <3h of data

      // Include 6h of lookback treatments before midnight so IOB carries cleanly into the day
      const lookbackStart = bucket.startMs - 6 * 3600 * 1000;
      const dayTreatments = treatments
        .filter((t) => {
          const ts = t.date || new Date(t.created_at).getTime();
          return Number.isFinite(ts) && ts >= lookbackStart && ts <= bucket.endMs;
        })
        .sort((a, b) => {
          const ta = a.date || new Date(a.created_at).getTime();
          const tb = b.date || new Date(b.created_at).getTime();
          return tb - ta; // oref0-autotune-prep expects history sorted descending
        });

      const dayGlucose = [...bucket.entries]
        .sort((a, b) => b.date - a.date)
        .map((e) => ({
          ...e,
          glucose: e.sgv,
          dateString: e.dateString || new Date(e.date).toISOString(),
        }));

      const prepped = prepGenerate({
        history: dayTreatments,
        profile: _.cloneDeep(currentAutotune),
        pumpprofile: _.cloneDeep(pumpProfile),
        carbs: dayTreatments,
        glucose: dayGlucose,
        categorize_uam_as_basal: Boolean(options.categorizeUamAsBasal),
        tune_insulin_curve: false,
      });

      if (!prepped) continue;

      totalBasalPts += prepped.basalGlucoseData?.length ?? 0;
      totalIsfPts += prepped.ISFGlucoseData?.length ?? 0;
      totalCsfPts += prepped.CSFGlucoseData?.length ?? 0;
      totalCrMeals += prepped.CRData?.length ?? 0;

      for (const datum of prepped.basalGlucoseData ?? []) {
        const ts = datum.date || new Date(datum.dateString).getTime();
        if (Number.isFinite(ts) && Number.isFinite(datum.deviation)) {
          const dt = DateTime.fromMillis(ts, { zone: 'utc' }).setZone(options.timezone);
          if (dt.isValid) {
            basalDevsBy3h[Math.floor(dt.hour / 3)].push(datum.deviation);
          }
        }
      }

      const nextAutotune = autotuneCore({
        preppedGlucose: prepped,
        previousAutotune: _.cloneDeep(currentAutotune),
        pumpProfile: _.cloneDeep(pumpProfile),
      });

      if (nextAutotune && nextAutotune.basalprofile && nextAutotune.isfProfile) {
        currentAutotune = nextAutotune;
        daysProcessed++;
      }
    }
  } finally {
    console.error = origConsoleError;
  }

  const currentHourly = expandTo24Hourly(pumpProfile.basalprofile);
  const recommendedHourly = expandTo24Hourly(currentAutotune.basalprofile);

  const basalComparison: HourlyBasalComparison[] = currentHourly.map((curr, h) => {
    const rec = round2(recommendedHourly[h]);
    const delta = round2(rec - curr);
    const deltaPct = curr > 0 ? round1((delta / curr) * 100) : 0;
    return {
      hour: `${h.toString().padStart(2, '0')}:00`,
      currentRate: round2(curr),
      recommendedRate: rec,
      delta,
      deltaPct,
    };
  });

  const currTddBasal = round2(currentHourly.reduce((a, b) => a + b, 0));
  const recTddBasal = round2(recommendedHourly.reduce((a, b) => a + b, 0));
  const currIsfMgdl = pumpProfile.isfProfile.sensitivities[0].sensitivity;
  const recIsfMgdl = currentAutotune.isfProfile.sensitivities[0].sensitivity;
  const currCr = pumpProfile.carb_ratio;
  const recCr = currentAutotune.carb_ratio;

  const blockLabels = [
    '00:00-03:00',
    '03:00-06:00',
    '06:00-09:00',
    '09:00-12:00',
    '12:00-15:00',
    '15:00-18:00',
    '18:00-21:00',
    '21:00-24:00',
  ];

  return {
    units: options.units,
    timezone: options.timezone,
    profileUsed: profileName,
    diaHours: pumpProfile.dia,
    categorizeUamAsBasal: Boolean(options.categorizeUamAsBasal),
    daysProcessed,
    isf: {
      current: formatGlucose(currIsfMgdl, options.units),
      recommended: formatGlucose(recIsfMgdl, options.units),
      currentMgdl: round1(currIsfMgdl),
      recommendedMgdl: round1(recIsfMgdl),
      deltaPct: currIsfMgdl > 0 ? round1(((recIsfMgdl - currIsfMgdl) / currIsfMgdl) * 100) : 0,
    },
    carbRatio: {
      current: round2(currCr),
      recommended: round2(recCr),
      deltaPct: currCr > 0 ? round1(((recCr - currCr) / currCr) * 100) : 0,
    },
    totalDailyBasal: {
      current: currTddBasal,
      recommended: recTddBasal,
      delta: round2(recTddBasal - currTddBasal),
      deltaPct: currTddBasal > 0 ? round1(((recTddBasal - currTddBasal) / currTddBasal) * 100) : 0,
    },
    basalComparison,
    dataCounts: {
      basalPoints: totalBasalPts,
      isfPoints: totalIsfPts,
      csfPoints: totalCsfPts,
      crMeals: totalCrMeals,
    },
    hourlyBasalDeviationsMgdl: blockLabels.map((block, i) => {
      const m = median(basalDevsBy3h[i]);
      return {
        block,
        count: basalDevsBy3h[i].length,
        medianDeviation: m === null ? null : round2(m),
      };
    }),
  };
}
