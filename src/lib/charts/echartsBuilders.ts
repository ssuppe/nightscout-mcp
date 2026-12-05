import { DateTime } from 'luxon';
import { AgpDataPoint } from '../analytics/agp.js';
import { HotspotCluster } from '../analytics/hotspots.js';
import { AutotuneResult } from '../autotune/index.js';
import { Entry, Treatment } from '../schemas.js';
import { formatGlucose, GlucoseUnits } from '../units.js';

export interface TraceAnnotation {
  timestamp: string;
  label: string;
  color?: string;
}

const DAY_PALETTE = [
  '#38bdf8',
  '#f59e0b',
  '#a78bfa',
  '#4ade80',
  '#fb7185',
  '#2dd4bf',
  '#facc15',
  '#818cf8',
];

function round2(n: number | null): number | null {
  if (n === null || !Number.isFinite(n)) return null;
  return Math.round(n * 100) / 100;
}

function thresholdsForUnits(units: GlucoseUnits) {
  return units === 'mmol/L'
    ? { low: 3.9, tightHigh: 7.8, high: 10.0, yMaxMin: 14 }
    : { low: 70, tightHigh: 140, high: 180, yMaxMin: 250 };
}

/**
 * Port of GoodNumbers AgpChart.tsx to 100% declarative ECharts option JSON.
 */
export function buildAgpEChartsOption(
  bins: AgpDataPoint[],
  units: GlucoseUnits,
  title = 'Ambulatory Glucose Profile (AGP)',
): Record<string, unknown> {
  const times = bins.map((b) => b.time);
  const th = thresholdsForUnits(units);

  const p5 = bins.map((b) => b.p5);
  const p25 = bins.map((b) => b.p25);
  const median = bins.map((b) => b.median);
  const mean = bins.map((b) => b.mean);
  const p75 = bins.map((b) => b.p75);
  const p95 = bins.map((b) => b.p95);

  const outerDiff = bins.map((b) =>
    b.p95 !== null && b.p5 !== null ? round2(b.p95 - b.p5) : null,
  );
  const innerDiff = bins.map((b) =>
    b.p75 !== null && b.p25 !== null ? round2(b.p75 - b.p25) : null,
  );

  const maxData = Math.max(
    th.yMaxMin,
    ...bins.map((b) => b.p95 ?? b.median ?? b.mean ?? 0),
  );
  const yMax =
    units === 'mmol/L' ? Math.ceil(maxData + 1) : Math.ceil((maxData + 15) / 10) * 10;

  return {
    $title: title,
    $height: 390,
    tooltip: { trigger: 'axis' },
    legend: {
      top: 4,
      data: ['Median (50%)', 'Mean', '25th–75th (50% IQR)', '5th–95th (90% Band)'],
    },
    grid: { left: 48, right: 24, top: 44, bottom: 36 },
    xAxis: {
      type: 'category',
      boundaryGap: false,
      data: times,
      axisLabel: { interval: 5 },
    },
    yAxis: {
      type: 'value',
      name: units,
      min: 0,
      max: yMax,
    },
    series: [
      // Shaded outer 5-95% band (helper stacked pair, hidden from tooltip)
      {
        name: '_p5_base',
        type: 'line',
        stack: 'agp_outer',
        data: p5,
        symbol: 'none',
        lineStyle: { opacity: 0 },
        silent: true,
        tooltip: { show: false },
      },
      {
        name: '5th–95th (90% Band)',
        type: 'line',
        stack: 'agp_outer',
        data: outerDiff,
        symbol: 'none',
        lineStyle: { opacity: 0 },
        areaStyle: { color: 'rgba(56, 189, 248, 0.14)' },
        silent: true,
        tooltip: { show: false },
      },
      // Shaded inner 25-75% band (helper stacked pair, hidden from tooltip)
      {
        name: '_p25_base',
        type: 'line',
        stack: 'agp_inner',
        data: p25,
        symbol: 'none',
        lineStyle: { opacity: 0 },
        silent: true,
        tooltip: { show: false },
      },
      {
        name: '25th–75th (50% IQR)',
        type: 'line',
        stack: 'agp_inner',
        data: innerDiff,
        symbol: 'none',
        lineStyle: { opacity: 0 },
        areaStyle: { color: 'rgba(56, 189, 248, 0.30)' },
        silent: true,
        tooltip: { show: false },
      },
      // Visible tooltip & boundary curves
      {
        name: '95th',
        type: 'line',
        data: p95,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 1, type: 'dotted', color: 'rgba(56, 189, 248, 0.55)' },
      },
      {
        name: '75th',
        type: 'line',
        data: p75,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 1, color: 'rgba(56, 189, 248, 0.85)' },
      },
      {
        name: 'Median (50%)',
        type: 'line',
        data: median,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 3, color: '#D9775B' },
        itemStyle: { color: '#D9775B' },
        markArea: {
          silent: true,
          itemStyle: { color: 'rgba(74, 222, 128, 0.08)' },
          data: [[{ yAxis: th.low }, { yAxis: th.high }]],
        },
        markLine: {
          silent: true,
          symbol: 'none',
          data: [
            {
              yAxis: th.low,
              lineStyle: { color: '#f87171', type: 'dashed', width: 1.5 },
              label: { formatter: `${th.low}`, position: 'insideEndTop', color: '#f87171' },
            },
            {
              yAxis: th.tightHigh,
              lineStyle: { color: '#4ade80', type: 'dotted', width: 1 },
              label: { formatter: `${th.tightHigh} TITR`, position: 'insideEndTop', color: '#4ade80' },
            },
            {
              yAxis: th.high,
              lineStyle: { color: '#f59e0b', type: 'dashed', width: 1.5 },
              label: { formatter: `${th.high}`, position: 'insideEndTop', color: '#f59e0b' },
            },
          ],
        },
      },
      {
        name: 'Mean',
        type: 'line',
        data: mean,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 1.8, type: 'dashed', color: '#a78bfa' },
        itemStyle: { color: '#a78bfa' },
      },
      {
        name: '25th',
        type: 'line',
        data: p25,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 1, color: 'rgba(56, 189, 248, 0.85)' },
      },
      {
        name: '5th',
        type: 'line',
        data: p5,
        symbol: 'none',
        smooth: true,
        lineStyle: { width: 1, type: 'dotted', color: 'rgba(56, 189, 248, 0.55)' },
      },
    ],
  };
}

function parseAvgStartMinute(hhmm: string): number {
  const [h, m] = hhmm.split(':').map(Number);
  return (h || 0) * 60 + (m || 0);
}

function formatModMinute(min: number): string {
  const norm = ((Math.round(min) % 1440) + 1440) % 1440;
  const h = Math.floor(norm / 60);
  const m = norm % 60;
  return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}`;
}

/**
 * Port of GoodNumbers ClusterEventsChart.tsx: aligns recurring excursions on a
 * shared ±180 min window around the cluster center and overlays nearby carbs/boluses.
 */
export function buildClusterOverlayEChartsOption(
  cluster: HotspotCluster,
  allEntries: Entry[],
  allTreatments: Treatment[],
  timezone: string,
  units: GlucoseUnits,
): Record<string, unknown> {
  const th = thresholdsForUnits(units);
  const centerMin = parseAvgStartMinute(cluster.avgStartTime);
  const preMins = 180;
  const postMins = Math.min(300, Math.max(180, cluster.avgDurationMinutes + 120));
  const step = 5;
  const offsets: number[] = [];
  for (let off = -preMins; off <= postMins; off += step) {
    offsets.push(off);
  }
  const xLabels = offsets.map((off) => formatModMinute(centerMin + off));

  // Group cluster events by local calendar date so same-day split spikes don't ghost
  const uniqueDates = Array.from(
    new Set(cluster.events.map((e) => e.startTimeLocal.slice(0, 10))),
  ).sort();

  const daySeries: Array<Record<string, unknown>> = [];
  const bolusScatter: Array<[number, number, string]> = [];
  const carbScatter: Array<[number, number, string]> = [];

  uniqueDates.forEach((dateStr, idx) => {
    const color = DAY_PALETTE[idx % DAY_PALETTE.length];
    const anchorLocal = DateTime.fromFormat(
      `${dateStr} ${cluster.avgStartTime}`,
      'yyyy-MM-dd HH:mm',
      { zone: timezone },
    );
    if (!anchorLocal.isValid) return;

    const winStartMs = anchorLocal.minus({ minutes: preMins }).toMillis();
    const winEndMs = anchorLocal.plus({ minutes: postMins }).toMillis();
    const weekday = anchorLocal.toFormat('ccc dd LLL');

    const bins: Array<number | null> = Array.from({ length: offsets.length }, () => null);
    for (const e of allEntries) {
      if (typeof e.sgv !== 'number' || e.sgv <= 0) continue;
      if (e.date < winStartMs || e.date > winEndMs) continue;
      const relMin = (e.date - anchorLocal.toMillis()) / 60_000;
      const slotIdx = Math.round((relMin + preMins) / step);
      if (slotIdx >= 0 && slotIdx < bins.length) {
        bins[slotIdx] = formatGlucose(e.sgv, units);
      }
    }

    daySeries.push({
      name: weekday,
      type: 'line',
      xAxisIndex: 0,
      yAxisIndex: 0,
      data: bins,
      connectNulls: true,
      smooth: 0.2,
      symbol: 'none',
      lineStyle: { width: 2.2, color },
      itemStyle: { color },
      ...(idx === 0
        ? {
            markArea: {
              silent: true,
              itemStyle: { color: 'rgba(74, 222, 128, 0.08)' },
              data: [[{ yAxis: th.low }, { yAxis: th.high }]],
            },
            markLine: {
              silent: true,
              symbol: 'none',
              data: [
                { yAxis: th.low, lineStyle: { color: '#f87171', type: 'dashed' } },
                { yAxis: th.high, lineStyle: { color: '#f59e0b', type: 'dashed' } },
                {
                  xAxis: Math.round(preMins / step),
                  lineStyle: { color: '#94a3b8', type: 'dotted' },
                  label: { formatter: `Avg Start ${cluster.avgStartTime}`, position: 'end' },
                },
              ],
            },
          }
        : {}),
    });

    for (const t of allTreatments) {
      const ts = t.date || new Date(t.created_at).getTime();
      if (!Number.isFinite(ts) || ts < winStartMs || ts > winEndMs) continue;
      const relMin = (ts - anchorLocal.toMillis()) / 60_000;
      const slotIdx = Math.max(0, Math.min(offsets.length - 1, Math.round((relMin + preMins) / step)));
      if (t.insulin && t.insulin > 0) {
        bolusScatter.push([slotIdx, Math.round(t.insulin * 100) / 100, weekday]);
      }
      if (t.carbs && t.carbs > 0) {
        carbScatter.push([slotIdx, Math.round(t.carbs), weekday]);
      }
    }
  });

  return {
    $title: `${cluster.type.toUpperCase()} Hotspot · ~${cluster.avgStartTime} (${cluster.eventCount}x across ${cluster.distinctDaysCount}d)`,
    $height: 440,
    tooltip: { trigger: 'axis' },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    legend: { top: 4, type: 'scroll' },
    grid: [
      { left: 48, right: 44, top: 44, height: '54%' },
      { left: 48, right: 44, top: '71%', height: '20%' },
    ],
    xAxis: [
      {
        type: 'category',
        gridIndex: 0,
        data: xLabels,
        boundaryGap: false,
        axisLabel: { show: false },
      },
      {
        type: 'category',
        gridIndex: 1,
        data: xLabels,
        boundaryGap: false,
        axisLabel: { interval: 11 },
      },
    ],
    yAxis: [
      { type: 'value', gridIndex: 0, name: units, min: 0 },
      { type: 'value', gridIndex: 1, name: 'Bolus (U)', min: 0 },
      { type: 'value', gridIndex: 1, name: 'Carbs (g)', position: 'right', min: 0, splitLine: { show: false } },
    ],
    series: [
      ...daySeries,
      {
        name: 'Bolus (U)',
        type: 'scatter',
        xAxisIndex: 1,
        yAxisIndex: 1,
        symbolSize: 9,
        itemStyle: { color: '#38bdf8' },
        data: bolusScatter,
      },
      {
        name: 'Carbs (g)',
        type: 'scatter',
        xAxisIndex: 1,
        yAxisIndex: 2,
        symbol: 'triangle',
        symbolSize: 10,
        itemStyle: { color: '#f59e0b' },
        data: carbScatter,
      },
    ],
  };
}

/**
 * 24-hour OpenAPS oref0-autotune Basal comparison + 3-hour median deviation bars.
 */
export function buildAutotuneBasalEChartsOption(
  result: AutotuneResult,
): Record<string, unknown> {
  const hours = result.basalComparison.map((b) => b.hour);
  const currRates = result.basalComparison.map((b) => b.currentRate);
  const recRates = result.basalComparison.map((b) => b.recommendedRate);
  const blocks = result.hourlyBasalDeviationsMgdl.map((d) => d.block);
  const devs = result.hourlyBasalDeviationsMgdl.map((d) => d.medianDeviation ?? 0);

  return {
    $title: `Autotune Basal vs ${result.profileUsed} (${result.totalDailyBasal.current} -> ${result.totalDailyBasal.recommended} U/d)`,
    $height: 430,
    tooltip: { trigger: 'axis' },
    legend: { top: 4 },
    grid: [
      { left: 52, right: 24, top: 42, height: '50%' },
      { left: 52, right: 24, top: '69%', height: '22%' },
    ],
    xAxis: [
      { type: 'category', gridIndex: 0, data: hours, axisLabel: { interval: 2 } },
      { type: 'category', gridIndex: 1, data: blocks, axisLabel: { interval: 0, fontSize: 10 } },
    ],
    yAxis: [
      { type: 'value', gridIndex: 0, name: 'Basal (U/hr)', min: 0 },
      { type: 'value', gridIndex: 1, name: 'Med Dev (mg/dL)' },
    ],
    series: [
      {
        name: `Current (${result.profileUsed})`,
        type: 'line',
        step: 'end',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: currRates,
        symbol: 'none',
        lineStyle: { width: 2.2, type: 'dashed', color: '#94a3b8' },
        itemStyle: { color: '#94a3b8' },
      },
      {
        name: 'Autotune Recommended',
        type: 'line',
        step: 'end',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: recRates,
        symbol: 'none',
        lineStyle: { width: 2.8, color: '#38bdf8' },
        itemStyle: { color: '#38bdf8' },
        areaStyle: { color: 'rgba(56, 189, 248, 0.10)' },
      },
      {
        name: '3h Median Basal Deviation (mg/dL)',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 1,
        data: devs,
        itemStyle: { color: '#f59e0b', borderRadius: 4 },
      },
    ],
  };
}

/**
 * Synchronized 3-track interactive Nightscout + AAPS loop trace with pinch/slider zoom.
 */
export function buildMultiDayTraceEChartsOption(
  entries: Entry[],
  treatments: Treatment[],
  units: GlucoseUnits,
  timezone: string,
  annotations: TraceAnnotation[] = [],
  title = 'Multi-Day CGM, Bolus/Carbs & Temp Basal Trace',
): Record<string, unknown> {
  const th = thresholdsForUnits(units);

  const cgmPoints: Array<[number, number]> = entries
    .filter((e) => typeof e.sgv === 'number' && e.sgv > 0)
    .map((e) => [e.date, formatGlucose(e.sgv as number, units)]);

  const bolusPoints: Array<[number, number]> = [];
  const carbPoints: Array<[number, number]> = [];
  const tempBasalPoints: Array<[number, number]> = [];
  const markLines: Array<Record<string, unknown>> = [
    { yAxis: th.low, lineStyle: { color: '#f87171', type: 'dashed', width: 1.2 } },
    { yAxis: th.high, lineStyle: { color: '#f59e0b', type: 'dashed', width: 1.2 } },
  ];

  let lastPermBase = '';
  for (const t of treatments) {
    const ts = t.date || new Date(t.created_at).getTime();
    if (!Number.isFinite(ts)) continue;

    if (t.insulin && t.insulin > 0) {
      bolusPoints.push([ts, Math.round(t.insulin * 100) / 100]);
    }
    if (t.carbs && t.carbs > 0) {
      carbPoints.push([ts, Math.round(t.carbs)]);
    }
    if ((t.eventType || '').toLowerCase().includes('temp basal') && typeof t.rate === 'number') {
      tempBasalPoints.push([ts, Math.round(t.rate * 100) / 100]);
    }
    if ((t.eventType || '').toLowerCase().includes('profile switch')) {
      const rec = t as Record<string, unknown>;
      const prof = String(rec.profile || '');
      const dur = Number(t.duration ?? 0);
      if (dur === 0 && prof && prof !== lastPermBase) {
        lastPermBase = prof;
        markLines.push({
          xAxis: ts,
          lineStyle: { color: '#a78bfa', type: 'solid', width: 1.5 },
          label: { formatter: prof, position: 'insideEndTop', color: '#a78bfa' },
        });
      }
    }
  }

  for (const ann of annotations) {
    const ts = new Date(ann.timestamp).getTime();
    if (Number.isFinite(ts)) {
      markLines.push({
        xAxis: ts,
        lineStyle: { color: ann.color || '#2dd4bf', type: 'dashed', width: 1.8 },
        label: {
          formatter: ann.label,
          position: 'insideEndTop',
          color: ann.color || '#2dd4bf',
        },
      });
    }
  }

  return {
    $title: `${title} (${timezone})`,
    $height: 520,
    tooltip: { trigger: 'axis' },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    legend: { top: 4 },
    visualMap: [
      {
        show: false,
        seriesIndex: 0,
        dimension: 1,
        pieces: [
          { lt: th.low, color: '#f87171' },
          { gte: th.low, lte: th.high, color: '#4ade80' },
          { gt: th.high, color: '#f59e0b' },
        ],
      },
    ],
    dataZoom: [
      { type: 'inside', xAxisIndex: [0, 1, 2] },
      { type: 'slider', xAxisIndex: [0, 1, 2], bottom: 6, height: 22 },
    ],
    grid: [
      { left: 48, right: 44, top: 42, height: '44%' },
      { left: 48, right: 44, top: '54%', height: '16%' },
      { left: 48, right: 44, top: '75%', height: '14%' },
    ],
    xAxis: [
      { type: 'time', gridIndex: 0, axisLabel: { show: false } },
      { type: 'time', gridIndex: 1, axisLabel: { show: false } },
      { type: 'time', gridIndex: 2 },
    ],
    yAxis: [
      { type: 'value', gridIndex: 0, name: units, min: 0 },
      { type: 'value', gridIndex: 1, name: 'Bolus U', min: 0 },
      { type: 'value', gridIndex: 1, name: 'Carbs g', position: 'right', min: 0, splitLine: { show: false } },
      { type: 'value', gridIndex: 2, name: 'TB U/hr', min: 0 },
    ],
    series: [
      {
        name: `CGM (${units})`,
        type: 'line',
        xAxisIndex: 0,
        yAxisIndex: 0,
        data: cgmPoints,
        showSymbol: false,
        lineStyle: { width: 2 },
        markArea: {
          silent: true,
          itemStyle: { color: 'rgba(74, 222, 128, 0.07)' },
          data: [[{ yAxis: th.low }, { yAxis: th.high }]],
        },
        markLine: {
          silent: true,
          symbol: 'none',
          data: markLines,
        },
      },
      {
        name: 'Bolus (U)',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 1,
        barMaxWidth: 6,
        itemStyle: { color: '#38bdf8' },
        data: bolusPoints,
      },
      {
        name: 'Carbs (g)',
        type: 'scatter',
        xAxisIndex: 1,
        yAxisIndex: 2,
        symbol: 'triangle',
        symbolSize: 9,
        itemStyle: { color: '#f59e0b' },
        data: carbPoints,
      },
      {
        name: 'Temp Basal (U/hr)',
        type: 'line',
        step: 'end',
        xAxisIndex: 2,
        yAxisIndex: 3,
        showSymbol: false,
        lineStyle: { width: 1.5, color: '#94a3b8' },
        areaStyle: { color: 'rgba(148, 163, 184, 0.16)' },
        data: tempBasalPoints,
      },
    ],
  };
}
