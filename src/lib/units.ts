export type GlucoseUnits = 'mmol/L' | 'mg/dL';

export const MGDL_PER_MMOL = 18.0182;

export function getDefaultUnits(): GlucoseUnits {
  return process.env.DEFAULT_UNITS === 'mg/dL' ? 'mg/dL' : 'mmol/L';
}

export function getDefaultTimezone(): string {
  return process.env.DEFAULT_TIMEZONE || 'Europe/London';
}

export function formatGlucose(mgdl: number, units: GlucoseUnits = getDefaultUnits()): number {
  if (!Number.isFinite(mgdl)) return 0;
  if (units === 'mmol/L') {
    return Math.round((mgdl / MGDL_PER_MMOL) * 10) / 10;
  }
  return Math.round(mgdl);
}

export function toMgdl(value: number, units: GlucoseUnits): number {
  if (!Number.isFinite(value)) return 0;
  return units === 'mmol/L' ? value * MGDL_PER_MMOL : value;
}

export function isProfileMmol(profileUnits?: string): boolean {
  if (!profileUnits) return false;
  return profileUnits.toLowerCase().includes('mmol');
}

export function normalizeProfileValueToMgdl(value: number, profileUnits?: string): number {
  if (isProfileMmol(profileUnits) || value < 20) {
    return value * MGDL_PER_MMOL;
  }
  return value;
}

export function parseDateRange(
  days?: number,
  startDate?: string,
  endDate?: string,
  now: Date = new Date(),
): { from: Date; to: Date } {
  const to = endDate
    ? /^\d{4}-\d{2}-\d{2}$/.test(endDate)
      ? new Date(`${endDate}T23:59:59.999Z`)
      : new Date(endDate)
    : new Date(now.getTime());

  let from: Date;
  if (startDate) {
    from = /^\d{4}-\d{2}-\d{2}$/.test(startDate)
      ? new Date(`${startDate}T00:00:00.000Z`)
      : new Date(startDate);
  } else {
    const lookbackDays = days ?? 7;
    from = new Date(to.getTime() - lookbackDays * 24 * 60 * 60 * 1000);
  }

  if (Number.isNaN(from.getTime()) || Number.isNaN(to.getTime())) {
    throw new Error('Invalid startDate or endDate format. Use ISO 8601 or YYYY-MM-DD.');
  }
  if (from.getTime() > to.getTime()) {
    throw new Error('startDate must be before endDate.');
  }

  return { from, to };
}
