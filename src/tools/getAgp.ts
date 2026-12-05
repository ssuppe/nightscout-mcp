import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import {
  getDefaultTimezone,
  getDefaultUnits,
  parseDateRange,
} from '../lib/units.js';
import { calculateAgp } from '../lib/analytics/agp.js';

export const getAgpInputShape = {
  days: z.number().min(1).max(90).optional().default(14),
  startDate: z.string().optional(),
  endDate: z.string().optional(),
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  timezone: z.string().optional(),
  minPointsPerBin: z.number().min(1).max(100).optional(),
};

const getAgpInputSchema = z.object(getAgpInputShape);
export type GetAgpInput = z.infer<typeof getAgpInputSchema>;

export async function getAgp(
  rawInput: Partial<GetAgpInput>,
  client: NightscoutClient,
) {
  const input = getAgpInputSchema.parse(rawInput ?? {});
  const units = input.units ?? getDefaultUnits();
  const timezone = input.timezone ?? getDefaultTimezone();
  const { from, to } = parseDateRange(input.days, input.startDate, input.endDate);
  const spanDays = Math.max(1, (to.getTime() - from.getTime()) / (24 * 60 * 60 * 1000));
  const minPoints = input.minPointsPerBin ?? Math.min(12, Math.max(3, Math.floor(spanDays * 1.5)));

  const entries = await client.fetchEntriesRange(from, to);
  const bins = calculateAgp(entries, timezone, units, minPoints);

  return {
    range: {
      from: from.toISOString(),
      to: to.toISOString(),
      days: Math.round(spanDays * 10) / 10,
      timezone,
    },
    units,
    readingCount: entries.length,
    minPointsPerBin: minPoints,
    bins,
  };
}
