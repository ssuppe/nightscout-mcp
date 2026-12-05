import { calculateAgp } from './agp';
import { Entry } from '../schemas';

describe('AGP analytics', () => {
  it('bins entries into 48 half-hour slots and computes percentiles in mmol/L', () => {
    const entries: Entry[] = [];
    // Populate 08:00-08:29 UTC over 5 days with values 90..180 mg/dL (20 points)
    for (let day = 1; day <= 5; day++) {
      for (let m = 0; m < 20; m += 5) {
        const sgv = 90 + day * 15 + m; // spread
        entries.push({
          type: 'sgv',
          date: Date.UTC(2026, 11, day, 8, m),
          dateString: new Date(Date.UTC(2026, 11, day, 8, m)).toISOString(),
          sgv,
        });
      }
    }

    const agp = calculateAgp(entries, 'Europe/London', 'mmol/L', 5);
    expect(agp).toHaveLength(48);
    const slot0800 = agp.find((p) => p.time === '08:00')!;
    expect(slot0800.count).toBe(20);
    expect(slot0800.median).not.toBeNull();
    expect(slot0800.p5!).toBeLessThanOrEqual(slot0800.p25!);
    expect(slot0800.p25!).toBeLessThanOrEqual(slot0800.median!);
    expect(slot0800.median!).toBeLessThanOrEqual(slot0800.p75!);
    expect(slot0800.p75!).toBeLessThanOrEqual(slot0800.p95!);

    const slot0000 = agp.find((p) => p.time === '00:00')!;
    expect(slot0000.count).toBe(0);
    expect(slot0000.median).toBeNull();
  });
});
