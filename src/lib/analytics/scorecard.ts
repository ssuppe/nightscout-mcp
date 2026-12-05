import { DateTime } from 'luxon';
import { Entry, Treatment } from '../schemas.js';
import { formatGlucose, GlucoseUnits } from '../units.js';

export interface ScorecardMetrics {
  units: GlucoseUnits;
  readingCount: number;
  cgmCapturePct: number;
  avgGlucose: number;
  avgGlucoseMgdl: number;
  stdDev: number;
  cvPct: number;
  gmiPct: number;
  timeVeryLowPct: number; // < 54 mg/dL (< 3.0 mmol/L)
  timeBelowRangePct: number; // < 70 mg/dL (< 3.9 mmol/L)
  timeInRangePct: number; // 70-180 mg/dL (3.9-10.0 mmol/L)
  timeInTightRangePct: number; // 70-140 mg/dL (3.9-7.8 mmol/L)
  timeAboveRangePct: number; // > 180 mg/dL (> 10.0 mmol/L)
  timeVeryHighPct: number; // > 250 mg/dL (> 13.9 mmol/L)
}

export interface ClinicalFlag {
  severity: 'CRITICAL' | 'SERIOUS' | 'IMPORTANT' | 'INFO';
  category: 'hypoglycemia' | 'tir' | 'titr' | 'variability';
  message: string;
}

export interface TimeBlockStat {
  block: 'Overnight' | 'Morning' | 'Afternoon' | 'Evening';
  hours: string;
  readingCount: number;
  avgGlucose: number;
  cvPct: number;
  timeBelowRangePct: number;
  timeInRangePct: number;
  timeInTightRangePct: number;
  timeAboveRangePct: number;
}

export interface TreatmentSummary {
  avgDailyCarbs: number;
  avgDailyBolusInsulin: number;
  totalCarbs: number;
  totalBolusInsulin: number;
  bolusCount: number;
  carbEventCount: number;
  tempBasalCount: number;
}

function round1(n: number): number {
  return Number.isFinite(n) ? Math.round(n * 10) / 10 : 0;
}

export function calculateScorecard(
  entries: Entry[],
  units: GlucoseUnits,
  expectedDays: number,
): ScorecardMetrics {
  const valid = entries.filter((e) => typeof e.sgv === 'number' && Number.isFinite(e.sgv) && e.sgv > 0);
  const total = valid.length;
  if (total === 0) {
    return {
      units,
      readingCount: 0,
      cgmCapturePct: 0,
      avgGlucose: 0,
      avgGlucoseMgdl: 0,
      stdDev: 0,
      cvPct: 0,
      gmiPct: 0,
      timeVeryLowPct: 0,
      timeBelowRangePct: 0,
      timeInRangePct: 0,
      timeInTightRangePct: 0,
      timeAboveRangePct: 0,
      timeVeryHighPct: 0,
    };
  }

  const sgvs = valid.map((e) => e.sgv as number);
  const meanMgdl = sgvs.reduce((a, b) => a + b, 0) / total;
  const variance = sgvs.reduce((acc, v) => acc + Math.pow(v - meanMgdl, 2), 0) / total;
  const sdMgdl = Math.sqrt(variance);
  const cv = meanMgdl > 0 ? (sdMgdl / meanMgdl) * 100 : 0;
  const gmi = 3.31 + 0.02392 * meanMgdl;

  const veryLow = sgvs.filter((v) => v < 54).length;
  const below = sgvs.filter((v) => v < 70).length;
  const inRange = sgvs.filter((v) => v >= 70 && v <= 180).length;
  const tight = sgvs.filter((v) => v >= 70 && v <= 140).length;
  const above = sgvs.filter((v) => v > 180).length;
  const veryHigh = sgvs.filter((v) => v > 250).length;

  const expectedReadings = Math.max(1, expectedDays * 288);
  const capture = Math.min(100, (total / expectedReadings) * 100);

  return {
    units,
    readingCount: total,
    cgmCapturePct: round1(capture),
    avgGlucose: formatGlucose(meanMgdl, units),
    avgGlucoseMgdl: Math.round(meanMgdl),
    stdDev: formatGlucose(sdMgdl, units),
    cvPct: round1(cv),
    gmiPct: round1(gmi),
    timeVeryLowPct: round1((veryLow / total) * 100),
    timeBelowRangePct: round1((below / total) * 100),
    timeInRangePct: round1((inRange / total) * 100),
    timeInTightRangePct: round1((tight / total) * 100),
    timeAboveRangePct: round1((above / total) * 100),
    timeVeryHighPct: round1((veryHigh / total) * 100),
  };
}

export function calculateScorecardDeltas(
  current: ScorecardMetrics,
  previous: ScorecardMetrics,
) {
  return {
    avgGlucose: round1(current.avgGlucose - previous.avgGlucose),
    cvPct: round1(current.cvPct - previous.cvPct),
    gmiPct: round1(current.gmiPct - previous.gmiPct),
    timeBelowRangePct: round1(current.timeBelowRangePct - previous.timeBelowRangePct),
    timeInRangePct: round1(current.timeInRangePct - previous.timeInRangePct),
    timeInTightRangePct: round1(current.timeInTightRangePct - previous.timeInTightRangePct),
    timeAboveRangePct: round1(current.timeAboveRangePct - previous.timeAboveRangePct),
  };
}

export function evaluateClinicalFlags(sc: ScorecardMetrics): ClinicalFlag[] {
  const flags: ClinicalFlag[] = [];

  // 1. Safety First (Hypoglycemia)
  if (sc.timeBelowRangePct >= 10 || sc.timeVeryLowPct >= 1) {
    flags.push({
      severity: 'CRITICAL',
      category: 'hypoglycemia',
      message: `Elevated hypoglycemia risk: TBR ${sc.timeBelowRangePct}% (<3.9 mmol/L), Very Low ${sc.timeVeryLowPct}% (<3.0 mmol/L). Clinical limit is <4% TBR / <1% Very Low.`,
    });
  } else if (sc.timeBelowRangePct > 4) {
    flags.push({
      severity: 'SERIOUS',
      category: 'hypoglycemia',
      message: `Time Below Range is ${sc.timeBelowRangePct}%, above the 4% safety ceiling.`,
    });
  }

  // 2. Stability (TIR + CV)
  if (sc.timeInRangePct < 70) {
    flags.push({
      severity: 'IMPORTANT',
      category: 'tir',
      message: `Time in Range is ${sc.timeInRangePct}% (target >=70%).`,
    });
  } else {
    flags.push({
      severity: 'INFO',
      category: 'tir',
      message: `Time in Range (${sc.timeInRangePct}%) meets the >=70% clinical target.`,
    });
  }

  if (sc.cvPct > 36) {
    flags.push({
      severity: 'IMPORTANT',
      category: 'variability',
      message: `Glycemic variability CV is ${sc.cvPct}% (target <=36%).`,
    });
  }

  // 3. Optimization (TITR)
  if (sc.timeInTightRangePct >= 50 && sc.timeBelowRangePct <= 4) {
    flags.push({
      severity: 'INFO',
      category: 'titr',
      message: `Strong Time in Tight Range (${sc.timeInTightRangePct}% in 3.9-7.8 mmol/L).`,
    });
  }

  return flags;
}

export function calculateBlockStats(
  entries: Entry[],
  timezone: string,
  units: GlucoseUnits,
): TimeBlockStat[] {
  const defs: Array<{
    block: TimeBlockStat['block'];
    hours: string;
    match: (h: number) => boolean;
  }> = [
    { block: 'Overnight', hours: '23:00-07:00', match: (h) => h >= 23 || h < 7 },
    { block: 'Morning', hours: '07:00-11:00', match: (h) => h >= 7 && h < 11 },
    { block: 'Afternoon', hours: '11:00-17:00', match: (h) => h >= 11 && h < 17 },
    { block: 'Evening', hours: '17:00-23:00', match: (h) => h >= 17 && h < 23 },
  ];

  const buckets = defs.map((d) => ({ ...d, entries: [] as Entry[] }));

  for (const e of entries) {
    if (typeof e.sgv !== 'number' || e.sgv <= 0) continue;
    const dt = DateTime.fromMillis(e.date, { zone: 'utc' }).setZone(timezone);
    if (!dt.isValid) continue;
    const target = buckets.find((b) => b.match(dt.hour));
    if (target) target.entries.push(e);
  }

  return buckets.map((b) => {
    const sc = calculateScorecard(b.entries, units, 1);
    return {
      block: b.block,
      hours: b.hours,
      readingCount: sc.readingCount,
      avgGlucose: sc.avgGlucose,
      cvPct: sc.cvPct,
      timeBelowRangePct: sc.timeBelowRangePct,
      timeInRangePct: sc.timeInRangePct,
      timeInTightRangePct: sc.timeInTightRangePct,
      timeAboveRangePct: sc.timeAboveRangePct,
    };
  });
}

export function summarizeTreatments(treatments: Treatment[], days: number): TreatmentSummary {
  const safeDays = Math.max(1, days);
  let totalCarbs = 0;
  let totalBolusInsulin = 0;
  let bolusCount = 0;
  let carbEventCount = 0;
  let tempBasalCount = 0;

  for (const t of treatments) {
    if (t.carbs && t.carbs > 0) {
      totalCarbs += t.carbs;
      carbEventCount++;
    }
    if (t.insulin && t.insulin > 0) {
      totalBolusInsulin += t.insulin;
      bolusCount++;
    }
    if ((t.eventType || '').toLowerCase().includes('temp basal')) {
      tempBasalCount++;
    }
  }

  return {
    avgDailyCarbs: round1(totalCarbs / safeDays),
    avgDailyBolusInsulin: round1(totalBolusInsulin / safeDays),
    totalCarbs: round1(totalCarbs),
    totalBolusInsulin: round1(totalBolusInsulin),
    bolusCount,
    carbEventCount,
    tempBasalCount,
  };
}
