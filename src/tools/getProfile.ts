import { z } from 'zod';
import { NightscoutClient } from '../lib/nightscout.js';
import { TimeBasedValue } from '../lib/schemas.js';
import {
  formatGlucose,
  getDefaultTimezone,
  getDefaultUnits,
  GlucoseUnits,
  normalizeProfileValueToMgdl,
} from '../lib/units.js';

export const getProfileInputShape = {
  units: z.enum(['mmol/L', 'mg/dL']).optional(),
  profileName: z.string().optional(),
  historyCount: z.number().min(1).max(20).optional().default(5),
};

const getProfileInputSchema = z.object(getProfileInputShape);
export type GetProfileInput = z.infer<typeof getProfileInputSchema>;

function timeToMinutes(timeStr: string): number {
  const [h, m] = timeStr.split(':').map(Number);
  return (h || 0) * 60 + (m || 0);
}

export function calculateTotalDailyBasal(basal: TimeBasedValue[]): number {
  if (!basal.length) return 0;
  const sorted = [...basal].sort((a, b) => timeToMinutes(a.time) - timeToMinutes(b.time));
  let total = 0;
  for (let i = 0; i < sorted.length; i++) {
    const startMin = timeToMinutes(sorted[i].time);
    const endMin = i + 1 < sorted.length ? timeToMinutes(sorted[i + 1].time) : 1440;
    const hours = Math.max(0, (endMin - startMin) / 60);
    total += hours * sorted[i].value;
  }
  return Math.round(total * 100) / 100;
}

export async function getProfile(
  rawInput: Partial<GetProfileInput>,
  client: NightscoutClient,
) {
  const input = getProfileInputSchema.parse(rawInput ?? {});
  const units: GlucoseUnits = input.units ?? getDefaultUnits();
  const profiles = await client.getProfiles(input.historyCount);

  if (!profiles.length) {
    throw new Error('No profile records found in Nightscout.');
  }

  const latest = profiles[0];
  const chosenName =
    input.profileName && latest.store[input.profileName]
      ? input.profileName
      : latest.defaultProfile;
  const active = latest.store[chosenName];

  if (!active) {
    throw new Error(`Profile "${chosenName}" not found in Nightscout profile store.`);
  }

  const convertSlot = (slot: TimeBasedValue) => {
    const mgdl = normalizeProfileValueToMgdl(slot.value, active.units);
    return {
      time: slot.time,
      value: formatGlucose(mgdl, units),
      valueMgdl: Math.round(mgdl * 10) / 10,
    };
  };

  return {
    activeProfileName: chosenName,
    availableProfiles: Object.keys(latest.store),
    startDate: latest.startDate,
    units,
    sourceProfileUnits: active.units,
    timezone: active.timezone || getDefaultTimezone(),
    diaHours: active.dia ?? 5,
    totalDailyBasal: calculateTotalDailyBasal(active.basal),
    basal: active.basal.map((b) => ({ time: b.time, rate: b.value })),
    carbRatio: active.carbratio.map((c) => ({ time: c.time, gramsPerUnit: c.value })),
    sensitivity: active.sens.map(convertSlot),
    targetLow: active.target_low.map(convertSlot),
    targetHigh: active.target_high.map(convertSlot),
    recentProfileHistory: profiles.map((p) => ({
      defaultProfile: p.defaultProfile,
      startDate: p.startDate,
      availableProfiles: Object.keys(p.store),
    })),
  };
}
