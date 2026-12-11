import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import {
  getDefaultTimezone,
  getDefaultUnits,
  parseDateRange,
} from '../lib/units.js';
import { calculateAgp } from '../lib/analytics/agp.js';
import { detectHotspots } from '../lib/analytics/hotspots.js';
import { runAutotune } from './runAutotune.js';
import {
  buildAgpEChartsOption,
  buildAutotuneBasalEChartsOption,
  buildClusterOverlayEChartsOption,
  buildMultiDayTraceEChartsOption,
} from '../lib/charts/echartsBuilders.js';

/** Charts output directory: `CHARTS_DIR` env override, else a portable temp directory. */
export function resolveChartsDir(env: NodeJS.ProcessEnv = process.env): string {
  const fromEnv = env.CHARTS_DIR?.trim();
  return fromEnv || path.join(os.tmpdir(), 'nightscout-mcp', 'charts');
}

export const buildChartInputShape = {
  chartType: z.enum(['agp', 'hotspot_cluster', 'autotune_basal', 'multi_day_trace']),
  days: z.number().min(1).max(90).optional().default(14),
  startDate: z.string().optional(),
  endDate: z.string().optional(),
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  timezone: z.string().optional(),
  clusterIndex: z.number().min(0).optional().default(0),
  profileName: z.string().optional(),
  title: z.string().optional(),
  annotations: z
    .array(
      z.object({
        timestamp: z.string(),
        label: z.string(),
        color: z.string().optional(),
      }),
    )
    .optional(),
  outputPath: z.string().optional(),
};

const buildChartInputSchema = z.object(buildChartInputShape);
export type BuildChartInput = z.infer<typeof buildChartInputSchema>;

export async function buildChart(
  rawInput: Partial<BuildChartInput>,
  client: NightscoutClient,
) {
  const input = buildChartInputSchema.parse(rawInput ?? {});
  const units = input.units ?? getDefaultUnits();
  const timezone = input.timezone ?? getDefaultTimezone();
  const { from, to } = parseDateRange(input.days, input.startDate, input.endDate);
  const spanDays = Math.max(1, (to.getTime() - from.getTime()) / (24 * 60 * 60 * 1000));

  let option: Record<string, unknown>;
  let summary: Record<string, unknown> = {};

  if (input.chartType === 'agp') {
    const entries = await client.fetchEntriesRange(from, to);
    const minPoints = Math.min(12, Math.max(3, Math.floor(spanDays * 1.5)));
    const bins = calculateAgp(entries, timezone, units, minPoints);
    option = buildAgpEChartsOption(
      bins,
      units,
      input.title || `${Math.round(spanDays)}-Day AGP (${units})`,
    );
    summary = { readingCount: entries.length, populatedBins: bins.filter((b) => b.median !== null).length };
  } else if (input.chartType === 'hotspot_cluster') {
    const [entries, treatments] = await Promise.all([
      client.fetchEntriesRange(from, to),
      client.fetchTreatmentsRange(from, to),
    ]);
    const hs = detectHotspots(entries, { timezone, units });
    if (!hs.clusters.length) {
      throw new Error('No recurring hotspot clusters detected in the selected window.');
    }
    const idx = Math.min(input.clusterIndex, hs.clusters.length - 1);
    const chosen = hs.clusters[idx];
    option = buildClusterOverlayEChartsOption(chosen, entries, treatments, timezone, units);
    if (input.title) option.$title = input.title;
    summary = {
      clusterIndex: idx,
      totalClusters: hs.clusters.length,
      cluster: {
        type: chosen.type,
        avgStartTime: chosen.avgStartTime,
        eventCount: chosen.eventCount,
        distinctDaysCount: chosen.distinctDaysCount,
        avgPeakOrNadir: chosen.avgPeakOrNadir,
      },
    };
  } else if (input.chartType === 'autotune_basal') {
    const at = await runAutotune(
      {
        days: input.days,
        startDate: input.startDate,
        endDate: input.endDate,
        units,
        timezone,
        profileName: input.profileName,
      },
      client,
    );
    option = buildAutotuneBasalEChartsOption(at);
    if (input.title) option.$title = input.title;
    summary = {
      profileUsed: at.profileUsed,
      isf: at.isf,
      carbRatio: at.carbRatio,
      totalDailyBasal: at.totalDailyBasal,
    };
  } else {
    const [entries, treatments] = await Promise.all([
      client.fetchEntriesRange(from, to),
      client.fetchTreatmentsRange(from, to),
    ]);
    option = buildMultiDayTraceEChartsOption(
      entries,
      treatments,
      units,
      timezone,
      input.annotations ?? [],
      input.title || `${Math.round(spanDays)}-Day CGM & Loop Trace`,
    );
    summary = {
      readingCount: entries.length,
      treatmentCount: treatments.length,
    };
  }

  const chartsDir = resolveChartsDir();
  const outDir = input.outputPath ? path.dirname(input.outputPath) : chartsDir;
  fs.mkdirSync(outDir, { recursive: true });
  const filePath =
    input.outputPath ||
    path.join(chartsDir, `${input.chartType}-${Date.now()}.echarts.json`);

  fs.writeFileSync(filePath, JSON.stringify(option), 'utf-8');
  const height = Number(option.$height || 380);
  const title = typeof option.$title === 'string' ? option.$title : input.chartType;
  const fileUri = `file://${filePath}`;

  return {
    chartType: input.chartType,
    filePath,
    fileUri,
    height,
    title,
    summary,
    markdownEmbed: [
      '```echarts',
      JSON.stringify({ $src: fileUri, height, title }),
      '```',
    ].join('\n'),
  };
}
