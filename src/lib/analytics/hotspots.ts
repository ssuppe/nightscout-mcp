import { DateTime, Info } from 'luxon';
import { Entry } from '../schemas.js';
import { formatGlucose, GlucoseUnits } from '../units.js';

export interface GlycemicEventSummary {
  type: 'hyper' | 'hypo';
  startTimeLocal: string;
  endTimeLocal: string;
  weekday: string;
  startMinuteOfDay: number;
  durationMinutes: number;
  peakOrNadir: number;
  peakOrNadirMgdl: number;
}

export interface HotspotCluster {
  type: 'hyper' | 'hypo';
  avgStartTime: string;
  avgDurationMinutes: number;
  avgPeakOrNadir: number;
  eventCount: number;
  distinctDaysCount: number;
  weekdays: string[];
  events: GlycemicEventSummary[];
}

export interface HotspotResult {
  units: GlucoseUnits;
  timezone: string;
  hyperThreshold: number;
  hypoThreshold: number;
  hyperEventsCount: number;
  hypoEventsCount: number;
  clusters: HotspotCluster[];
  isolatedEvents: GlycemicEventSummary[];
}

export interface DetectHotspotsOptions {
  timezone: string;
  units: GlucoseUnits;
  hyperThresholdMgdl?: number;
  hypoThresholdMgdl?: number;
  clusterWindowMinutes?: number;
}

const WEEKDAY_NAMES = ['', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];

function formatMinuteOfDay(min: number): string {
  const norm = ((Math.round(min) % 1440) + 1440) % 1440;
  const h = Math.floor(norm / 60);
  const m = norm % 60;
  return `${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}`;
}

function circularDistance(a: number, b: number): number {
  const diff = Math.abs(a - b);
  return Math.min(diff, 1440 - diff);
}

function detectRawEvents(
  entries: Entry[],
  type: 'hyper' | 'hypo',
  thresholdMgdl: number,
  timezone: string,
  units: GlucoseUnits,
): GlycemicEventSummary[] {
  const safeEntries = entries
    .filter((e) => typeof e.sgv === 'number' && e.sgv > 0)
    .sort((a, b) => a.date - b.date);

  const events: GlycemicEventSummary[] = [];
  let startIndex = -1;

  const pushSeq = (startIdx: number, endIdx: number) => {
    const seq = safeEntries.slice(startIdx, endIdx);
    if (!seq.length) return;
    const first = seq[0];
    const last = seq[seq.length - 1];
    const startDt = DateTime.fromMillis(first.date, { zone: 'utc' }).setZone(timezone);
    const endDt = DateTime.fromMillis(last.date, { zone: 'utc' }).setZone(timezone);
    const duration = Math.max(0, Math.round(endDt.diff(startDt, 'minutes').minutes));

    const sgvs = seq.map((e) => e.sgv as number);
    const extremeMgdl = type === 'hyper' ? Math.max(...sgvs) : Math.min(...sgvs);
    const magnitude = Math.abs(extremeMgdl - thresholdMgdl);

    // Filter single-point blips unless magnitude is significant
    const minDuration = type === 'hypo' ? 10 : 20;
    const minMagnitude = type === 'hypo' ? 10 : 20;
    if (duration >= minDuration || magnitude >= minMagnitude) {
      events.push({
        type,
        startTimeLocal: startDt.toFormat('yyyy-MM-dd HH:mm'),
        endTimeLocal: endDt.toFormat('yyyy-MM-dd HH:mm'),
        weekday: WEEKDAY_NAMES[startDt.weekday] || '?',
        startMinuteOfDay: startDt.hour * 60 + startDt.minute,
        durationMinutes: duration,
        peakOrNadir: formatGlucose(extremeMgdl, units),
        peakOrNadirMgdl: Math.round(extremeMgdl),
      });
    }
  };

  for (let i = 0; i < safeEntries.length; i++) {
    const sgv = safeEntries[i].sgv as number;
    const isOut = type === 'hyper' ? sgv >= thresholdMgdl : sgv <= thresholdMgdl;

    if (isOut) {
      if (startIndex === -1) startIndex = i;
    } else if (startIndex !== -1) {
      pushSeq(startIndex, i);
      startIndex = -1;
    }

    // Integrated spike splitting from GoodNumbers HotspotDetector
    if (type === 'hyper' && startIndex !== -1 && i - startIndex > 2) {
      const last = safeEntries[i].sgv as number;
      const next = safeEntries[i + 1]?.sgv;
      if (typeof next === 'number' && next > last + 5 && last < thresholdMgdl + 35) {
        const subSeq = safeEntries.slice(startIndex, i + 1);
        const maxBefore = Math.max(...subSeq.map((e) => e.sgv as number));
        if (maxBefore > last + 35) {
          pushSeq(startIndex, i + 1);
          startIndex = i + 1;
        }
      }
    }
  }

  if (startIndex !== -1) {
    pushSeq(startIndex, safeEntries.length);
  }

  return events;
}

export function detectHotspots(
  entries: Entry[],
  options: DetectHotspotsOptions,
): HotspotResult {
  const tz = Info.isValidIANAZone(options.timezone) ? options.timezone : 'UTC';
  const hyperMgdl = options.hyperThresholdMgdl ?? 180;
  const hypoMgdl = options.hypoThresholdMgdl ?? 70;
  const windowMin = options.clusterWindowMinutes ?? 90;

  const hyperEvents = detectRawEvents(entries, 'hyper', hyperMgdl, tz, options.units);
  const hypoEvents = detectRawEvents(entries, 'hypo', hypoMgdl, tz, options.units);

  const clusters: HotspotCluster[] = [];
  const clusteredSet = new Set<GlycemicEventSummary>();

  for (const list of [hypoEvents, hyperEvents]) {
    const sorted = [...list].sort((a, b) => a.startMinuteOfDay - b.startMinuteOfDay);
    const visited = new Set<number>();

    for (let i = 0; i < sorted.length; i++) {
      if (visited.has(i)) continue;
      const seed = sorted[i];
      const indices = [i];

      for (let j = 0; j < sorted.length; j++) {
        if (i === j || visited.has(j)) continue;
        if (circularDistance(seed.startMinuteOfDay, sorted[j].startMinuteOfDay) <= windowMin) {
          indices.push(j);
        }
      }

      const candidate = indices.map((idx) => sorted[idx]);
      const distinctDates = new Set(candidate.map((e) => e.startTimeLocal.slice(0, 10)));

      if (distinctDates.size >= 2) {
        indices.forEach((idx) => {
          visited.add(idx);
          clusteredSet.add(sorted[idx]);
        });

        let sinSum = 0;
        let cosSum = 0;
        for (const e of candidate) {
          const angle = (e.startMinuteOfDay / 1440) * 2 * Math.PI;
          sinSum += Math.sin(angle);
          cosSum += Math.cos(angle);
        }
        let avgMin = (Math.atan2(sinSum, cosSum) / (2 * Math.PI)) * 1440;
        if (avgMin < 0) avgMin += 1440;

        const avgDuration = Math.round(
          candidate.reduce((s, e) => s + e.durationMinutes, 0) / candidate.length,
        );
        const avgExtremeMgdl =
          candidate.reduce((s, e) => s + e.peakOrNadirMgdl, 0) / candidate.length;

        clusters.push({
          type: seed.type,
          avgStartTime: formatMinuteOfDay(avgMin),
          avgDurationMinutes: avgDuration,
          avgPeakOrNadir: formatGlucose(avgExtremeMgdl, options.units),
          eventCount: candidate.length,
          distinctDaysCount: distinctDates.size,
          weekdays: Array.from(new Set(candidate.map((e) => e.weekday))),
          events: candidate,
        });
      }
    }
  }

  // Sort clusters: hypos first (safety first), then by eventCount descending
  clusters.sort((a, b) => {
    if (a.type !== b.type) return a.type === 'hypo' ? -1 : 1;
    return b.eventCount - a.eventCount;
  });

  const isolatedEvents = [...hypoEvents, ...hyperEvents].filter((e) => !clusteredSet.has(e));

  return {
    units: options.units,
    timezone: tz,
    hyperThreshold: formatGlucose(hyperMgdl, options.units),
    hypoThreshold: formatGlucose(hypoMgdl, options.units),
    hyperEventsCount: hyperEvents.length,
    hypoEventsCount: hypoEvents.length,
    clusters,
    isolatedEvents,
  };
}
