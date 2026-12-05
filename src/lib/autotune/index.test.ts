import { transformProfileToAutotune, runOref0Autotune } from './index';
import { Entry, ProfileRecord, Treatment } from '../schemas';

describe('oref0-autotune wrapper', () => {
  const sampleProfile: ProfileRecord = {
    _id: 'p1',
    defaultProfile: 'Default',
    startDate: '2026-11-01T00:00:00Z',
    store: {
      Default: {
        dia: 5,
        units: 'mmol',
        timezone: 'Europe/London',
        basal: [
          { time: '00:00', value: 0.8 },
          { time: '06:00', value: 1.0 },
          { time: '20:00', value: 0.7 },
        ],
        carbratio: [{ time: '00:00', value: 10 }],
        sens: [{ time: '00:00', value: 2.5 }], // 2.5 mmol/L -> ~45 mg/dL
        target_low: [{ time: '00:00', value: 4.5 }],
        target_high: [{ time: '00:00', value: 6.5 }],
      },
    },
  };

  it('converts mmol/L Nightscout sensitivity to mg/dL for oref0-autotune', () => {
    const at = transformProfileToAutotune(sampleProfile.store.Default);
    expect(at.isfProfile.sensitivities[0].sensitivity).toBeCloseTo(45.05, 1);
    expect(at.carb_ratio).toBe(10);
    expect(at.dia).toBe(5);
    expect(at.basalprofile).toHaveLength(3);
  });

  it('runs oref0 autotune across a multi-day synthetic dataset and returns mmol/L output', () => {
    // Generate 2 days of flat-to-slightly-rising fasting glucose (120 -> 160 mg/dL)
    const entries: Entry[] = [];
    const treatments: Treatment[] = [];
    const startMs = Date.UTC(2026, 11, 1, 0, 0, 0);
    for (let i = 0; i < 2 * 288; i++) {
      const ts = startMs + i * 5 * 60 * 1000;
      const hour = new Date(ts).getUTCHours();
      const sgv = 115 + Math.round((hour / 24) * 35);
      entries.push({
        type: 'sgv',
        date: ts,
        dateString: new Date(ts).toISOString(),
        sgv,
      });
    }

    const res = runOref0Autotune(entries, treatments, [sampleProfile], {
      units: 'mmol/L',
      timezone: 'Europe/London',
      categorizeUamAsBasal: false,
    });

    expect(res.units).toBe('mmol/L');
    expect(res.daysProcessed).toBeGreaterThanOrEqual(2);
    expect(res.basalComparison).toHaveLength(24);
    expect(res.isf.current).toBeCloseTo(2.5, 1);
    expect(res.isf.recommended).toBeGreaterThan(0);
    expect(res.carbRatio.current).toBe(10);
    expect(res.dataCounts.basalPoints).toBeGreaterThan(0);
  });
});
