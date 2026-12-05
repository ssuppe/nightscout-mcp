import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import {
  getDefaultTimezone,
  getDefaultUnits,
  parseDateRange,
} from '../lib/units.js';
import { runOref0Autotune } from '../lib/autotune/index.js';

export const runAutotuneInputShape = {
  days: z.number().min(2).max(30).optional().default(7),
  startDate: z.string().optional(),
  endDate: z.string().optional(),
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  timezone: z.string().optional(),
  categorizeUamAsBasal: z.boolean().optional().default(false),
  profileName: z.string().optional(),
  diaOverride: z.number().min(3).max(9).optional(),
};

const runAutotuneInputSchema = z.object(runAutotuneInputShape);
export type RunAutotuneInput = z.infer<typeof runAutotuneInputSchema>;

export async function runAutotune(
  rawInput: Partial<RunAutotuneInput>,
  client: NightscoutClient,
) {
  const input = runAutotuneInputSchema.parse(rawInput ?? {});
  const units = input.units ?? getDefaultUnits();
  const timezone = input.timezone ?? getDefaultTimezone();
  const { from, to } = parseDateRange(input.days, input.startDate, input.endDate);
  // Fetch an extra 6h of treatments before `from` so IOB at midnight of day 1 is accurate
  const treatmentsFrom = new Date(from.getTime() - 6 * 3600 * 1000);

  const [entries, treatments, profiles] = await Promise.all([
    client.fetchEntriesRange(from, to),
    client.fetchTreatmentsRange(treatmentsFrom, to),
    client.getProfiles(5),
  ]);

  let resolvedProfileName = input.profileName;
  let profileResolvedFrom: string = input.profileName ? 'explicit' : 'default_profile';
  if (profiles.length > 0 && typeof client.resolveActiveProfile === 'function') {
    const resolved = await client.resolveActiveProfile(profiles[0], input.profileName);
    resolvedProfileName = resolved.profileName;
    profileResolvedFrom = resolved.resolvedFrom;
  }

  const result = runOref0Autotune(entries, treatments, profiles, {
    units,
    timezone,
    categorizeUamAsBasal: input.categorizeUamAsBasal,
    profileName: resolvedProfileName,
    diaOverride: input.diaOverride,
  });

  return {
    range: {
      from: from.toISOString(),
      to: to.toISOString(),
      requestedDays: input.days,
    },
    profileResolvedFrom,
    ...result,
  };
}
