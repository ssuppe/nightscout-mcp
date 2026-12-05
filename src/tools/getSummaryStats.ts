import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import {
  getDefaultTimezone,
  getDefaultUnits,
  parseDateRange,
} from '../lib/units.js';
import {
  calculateBlockStats,
  calculateScorecard,
  calculateScorecardDeltas,
  evaluateClinicalFlags,
  summarizeTreatments,
} from '../lib/analytics/scorecard.js';

export const getSummaryStatsInputShape = {
  days: z.number().min(1).max(90).optional().default(7),
  startDate: z.string().optional(),
  endDate: z.string().optional(),
  comparePrevious: z.boolean().optional().default(true),
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  timezone: z.string().optional(),
};

const getSummaryStatsInputSchema = z.object(getSummaryStatsInputShape);
export type GetSummaryStatsInput = z.infer<typeof getSummaryStatsInputSchema>;

export async function getSummaryStats(
  rawInput: Partial<GetSummaryStatsInput>,
  client: NightscoutClient,
) {
  const input = getSummaryStatsInputSchema.parse(rawInput ?? {});
  const units = input.units ?? getDefaultUnits();
  const timezone = input.timezone ?? getDefaultTimezone();
  const { from, to } = parseDateRange(input.days, input.startDate, input.endDate);
  const spanDays = Math.max(1, (to.getTime() - from.getTime()) / (24 * 60 * 60 * 1000));

  const [entries, treatments] = await Promise.all([
    client.fetchEntriesRange(from, to),
    client.fetchTreatmentsRange(from, to),
  ]);

  const scorecard = calculateScorecard(entries, units, spanDays);
  const flags = evaluateClinicalFlags(scorecard);
  const timeBlocks = calculateBlockStats(entries, timezone, units);
  const treatmentSummary = summarizeTreatments(treatments, spanDays);

  let previousComparison: {
    from: string;
    to: string;
    previous: ReturnType<typeof calculateScorecard>;
    deltas: ReturnType<typeof calculateScorecardDeltas>;
  } | null = null;

  if (input.comparePrevious) {
    const prevTo = new Date(from.getTime());
    const prevFrom = new Date(from.getTime() - (to.getTime() - from.getTime()));
    const prevEntries = await client.fetchEntriesRange(prevFrom, prevTo);
    if (prevEntries.length > 0) {
      const prevScorecard = calculateScorecard(prevEntries, units, spanDays);
      previousComparison = {
        from: prevFrom.toISOString(),
        to: prevTo.toISOString(),
        previous: prevScorecard,
        deltas: calculateScorecardDeltas(scorecard, prevScorecard),
      };
    }
  }

  return {
    range: {
      from: from.toISOString(),
      to: to.toISOString(),
      days: Math.round(spanDays * 10) / 10,
      timezone,
    },
    scorecard,
    clinicalFlags: flags,
    previousComparison,
    timeBlocks,
    treatments: treatmentSummary,
  };
}
