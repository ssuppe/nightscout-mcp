import { DateTime } from 'luxon';
import { Entry } from '../schemas.js';
import { formatGlucose, GlucoseUnits } from '../units.js';

export interface AgpDataPoint {
  time: string; // '00:00' .. '23:30'
  count: number;
  p5: number | null;
  p25: number | null;
  median: number | null;
  mean: number | null;
  p75: number | null;
  p95: number | null;
}

const TIME_SLOTS = Array.from({ length: 48 }, (_, i) => {
  const totalMinutes = i * 30;
  const h = Math.floor(totalMinutes / 60);
  const m = totalMinutes % 60;
  return `${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}`;
});

function quantileSorted(sorted: number[], p: number): number | null {
  if (!sorted.length) return null;
  if (sorted.length === 1) return sorted[0];
  const idx = (sorted.length - 1) * p;
  const lo = Math.floor(idx);
  const hi = Math.ceil(idx);
  if (lo === hi) return sorted[lo];
  const weight = idx - lo;
  return sorted[lo] * (1 - weight) + sorted[hi] * weight;
}

export function calculateAgp(
  entries: Entry[],
  timezone: string,
  units: GlucoseUnits,
  minPointsPerBin: number = 6,
): AgpDataPoint[] {
  const buckets: number[][] = Array.from({ length: 48 }, () => []);

  for (const entry of entries) {
    if (typeof entry.sgv !== 'number' || entry.sgv <= 0) continue;
    const dt = DateTime.fromMillis(entry.date, { zone: 'utc' }).setZone(timezone);
    if (!dt.isValid) continue;
    const bin = dt.hour * 2 + Math.floor(dt.minute / 30);
    buckets[bin].push(entry.sgv);
  }

  return buckets.map((values, idx) => {
    const count = values.length;
    if (count === 0) {
      return {
        time: TIME_SLOTS[idx],
        count: 0,
        p5: null,
        p25: null,
        median: null,
        mean: null,
        p75: null,
        p95: null,
      };
    }

    const meanMgdl = values.reduce((a, b) => a + b, 0) / count;
    if (count < minPointsPerBin) {
      return {
        time: TIME_SLOTS[idx],
        count,
        p5: null,
        p25: null,
        median: null,
        mean: formatGlucose(meanMgdl, units),
        p75: null,
        p95: null,
      };
    }

    const sorted = [...values].sort((a, b) => a - b);
    const q = (p: number) => {
      const v = quantileSorted(sorted, p);
      return v === null ? null : formatGlucose(v, units);
    };

    return {
      time: TIME_SLOTS[idx],
      count,
      p5: q(0.05),
      p25: q(0.25),
      median: q(0.5),
      mean: formatGlucose(meanMgdl, units),
      p75: q(0.75),
      p95: q(0.95),
    };
  });
}
