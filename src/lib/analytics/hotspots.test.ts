import { detectHotspots } from './hotspots';
import { Entry } from '../schemas';

function makeSeries(day: number, startHour: number, sgvs: number[]): Entry[] {
  return sgvs.map((sgv, idx) => {
    const d = new Date(Date.UTC(2026, 11, day, startHour, idx * 5));
    return {
      type: 'sgv',
      date: d.getTime(),
      dateString: d.toISOString(),
      sgv,
    };
  });
}

describe('hotspot detection', () => {
  it('detects recurring post-dinner hyper cluster across 3 days and reports in mmol/L', () => {
    const entries: Entry[] = [
      ...makeSeries(1, 19, [130, 185, 210, 225, 215, 195, 170]),
      ...makeSeries(2, 19, [140, 190, 220, 235, 200, 182, 165]),
      ...makeSeries(4, 19, [120, 188, 205, 218, 205, 185, 160]),
    ];

    const res = detectHotspots(entries, {
      timezone: 'Europe/London',
      units: 'mmol/L',
    });

    expect(res.hyperEventsCount).toBe(3);
    expect(res.clusters).toHaveLength(1);
    expect(res.clusters[0].type).toBe('hyper');
    expect(res.clusters[0].eventCount).toBe(3);
    expect(res.clusters[0].avgStartTime).toMatch(/^19:/);
    // Peak ~225-235 mg/dL -> ~12.5-13.0 mmol/L
    expect(res.clusters[0].avgPeakOrNadir).toBeGreaterThan(11.5);
  });
});
