import { calculateScorecard, calculateBlockStats, evaluateClinicalFlags } from './scorecard';
import { Entry } from '../schemas';

function makeEntry(iso: string, sgv: number): Entry {
  return {
    type: 'sgv',
    date: new Date(iso).getTime(),
    dateString: iso,
    sgv,
  };
}

describe('scorecard analytics', () => {
  it('computes TIR, TITR, TBR, GMI, CV in mmol/L', () => {
    // 10 entries: 1 low (60), 5 tight (90,100,110,120,130), 2 in-range high (150,170), 2 hyper (200,260)
    const sgvs = [60, 90, 100, 110, 120, 130, 150, 170, 200, 260];
    const entries = sgvs.map((v, i) =>
      makeEntry(new Date(Date.UTC(2026, 11, 1, 8, i * 5)).toISOString(), v),
    );

    const sc = calculateScorecard(entries, 'mmol/L', 1);
    expect(sc.readingCount).toBe(10);
    expect(sc.timeBelowRangePct).toBe(10); // 1/10
    expect(sc.timeVeryLowPct).toBe(0);
    expect(sc.timeInRangePct).toBe(70); // 7/10 (90..170)
    expect(sc.timeInTightRangePct).toBe(50); // 5/10 (90..130)
    expect(sc.timeAboveRangePct).toBe(20); // 2/10 (200, 260)
    expect(sc.timeVeryHighPct).toBe(10); // 1/10 (260)
    // mean mg/dL = 139 -> 7.7 mmol/L
    expect(sc.avgGlucose).toBe(7.7);
    expect(sc.gmiPct).toBeCloseTo(3.31 + 0.02392 * 139, 1);
    expect(sc.cvPct).toBeGreaterThan(30);

    const flags = evaluateClinicalFlags(sc);
    expect(flags[0].severity).toBe('CRITICAL'); // TBR >= 10%
  });

  it('breaks entries into 4 local-timezone time blocks', () => {
    const entries = [
      makeEntry('2026-12-01T02:00:00Z', 100), // Overnight
      makeEntry('2026-12-01T08:30:00Z', 160), // Morning
      makeEntry('2026-12-01T14:00:00Z', 210), // Afternoon
      makeEntry('2026-12-01T20:00:00Z', 110), // Evening
    ];
    const blocks = calculateBlockStats(entries, 'Europe/London', 'mmol/L');
    expect(blocks).toHaveLength(4);
    expect(blocks.find((b) => b.block === 'Afternoon')?.timeAboveRangePct).toBe(100);
    expect(blocks.find((b) => b.block === 'Overnight')?.timeInTightRangePct).toBe(100);
  });
});
