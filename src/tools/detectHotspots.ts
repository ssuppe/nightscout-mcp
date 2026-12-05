import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import {
  getDefaultTimezone,
  getDefaultUnits,
  parseDateRange,
  toMgdl,
} from '../lib/units.js';
import { detectHotspots } from '../lib/analytics/hotspots.js';

export const detectHotspotsInputShape = {
  days: z.number().min(2).max(60).optional().default(14),
  startDate: z.string().optional(),
  endDate: z.string().optional(),
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  timezone: z.string().optional(),
  hyperThreshold: z.number().optional(),
  hypoThreshold: z.number().optional(),
  clusterWindowMinutes: z.number().min(30).max(180).optional().default(90),
};

const detectHotspotsInputSchema = z.object(detectHotspotsInputShape);
export type DetectHotspotsInput = z.infer<typeof detectHotspotsInputSchema>;

export async function runDetectHotspots(
  rawInput: Partial<DetectHotspotsInput>,
  client: NightscoutClient,
) {
  const input = detectHotspotsInputSchema.parse(rawInput ?? {});
  const units = input.units ?? getDefaultUnits();
  const timezone = input.timezone ?? getDefaultTimezone();
  const { from, to } = parseDateRange(input.days, input.startDate, input.endDate);
  const entries = await client.fetchEntriesRange(from, to);

  const hyperThresholdMgdl = input.hyperThreshold
    ? toMgdl(input.hyperThreshold, units)
    : 180;
  const hypoThresholdMgdl = input.hypoThreshold
    ? toMgdl(input.hypoThreshold, units)
    : 70;

  const result = detectHotspots(entries, {
    timezone,
    units,
    hyperThresholdMgdl,
    hypoThresholdMgdl,
    clusterWindowMinutes: input.clusterWindowMinutes,
  });

  return {
    range: {
      from: from.toISOString(),
      to: to.toISOString(),
      days: Math.round(((to.getTime() - from.getTime()) / (24 * 60 * 60 * 1000)) * 10) / 10,
    },
    ...result,
  };
}
