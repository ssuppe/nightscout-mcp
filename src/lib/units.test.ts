import { formatGlucose, toMgdl, parseDateRange, getDefaultUnits } from './units';

describe('units helpers', () => {
  it('converts mg/dL to mmol/L rounded to 1 decimal', () => {
    expect(formatGlucose(180, 'mmol/L')).toBe(10.0);
    expect(formatGlucose(70, 'mmol/L')).toBe(3.9);
    expect(formatGlucose(108, 'mmol/L')).toBe(6.0);
  });

  it('keeps mg/dL rounded to integer', () => {
    expect(formatGlucose(123.6, 'mg/dL')).toBe(124);
  });

  it('converts mmol/L back to mg/dL', () => {
    expect(toMgdl(10.0, 'mmol/L')).toBeCloseTo(180.18, 1);
    expect(toMgdl(140, 'mg/dL')).toBe(140);
  });

  it('parses date range from days and explicit ISO dates', () => {
    const now = new Date('2030-03-05T12:00:00Z');
    const r1 = parseDateRange(7, undefined, undefined, now);
    expect(r1.to.toISOString()).toBe('2030-03-05T12:00:00.000Z');
    expect(r1.from.toISOString()).toBe('2030-02-26T12:00:00.000Z');

    const r2 = parseDateRange(undefined, '2026-11-01', '2026-11-08', now);
    expect(r2.from.toISOString()).toBe('2026-11-01T00:00:00.000Z');
    expect(r2.to.toISOString()).toBe('2026-11-08T23:59:59.999Z');
  });

  it('defaults units to mmol/L', () => {
    expect(getDefaultUnits()).toBe('mmol/L');
  });
});
