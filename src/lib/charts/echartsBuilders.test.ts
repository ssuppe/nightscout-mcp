import {
  buildAgpEChartsOption,
  buildClusterOverlayEChartsOption,
  buildAutotuneBasalEChartsOption,
  buildMultiDayTraceEChartsOption,
} from './echartsBuilders';
import { calculateAgp } from '../analytics/agp';
import { detectHotspots } from '../analytics/hotspots';
import { Entry, Treatment } from '../schemas';

describe('GoodNumbers ECharts spec builders', () => {
  const sampleEntries: Entry[] = [];
  for (let d = 1; d <= 4; d++) {
    for (let h = 0; h < 24; h++) {
      for (let m = 0; m < 60; m += 15) {
        const ts = Date.UTC(2026, 11, d, h, m);
        // Post-dinner spike around 19:00-20:30
        const sgv = h === 19 || h === 20 ? 215 : 115;
        sampleEntries.push({
          type: 'sgv',
          date: ts,
          dateString: new Date(ts).toISOString(),
          sgv,
        });
      }
    }
  }

  const sampleTreatments: Treatment[] = [
    {
      _id: 't1',
      eventType: 'Meal Bolus',
      created_at: '2026-12-01T18:45:00.000Z',
      carbs: 65,
      insulin: 8.5,
    },
    {
      _id: 't2',
      eventType: 'Profile Switch',
      created_at: '2026-12-02T08:00:00.000Z',
      profile: 'ActiveLoop',
      duration: 0,
    } as unknown as Treatment,
    {
      _id: 't3',
      eventType: 'Temp Basal',
      created_at: '2026-12-02T19:15:00.000Z',
      rate: 2.1,
      duration: 30,
      carbs: 0,
      insulin: 0,
    },
  ];

  it('builds a JSON-serializable AGP ECharts option with percentile bands and target zone', () => {
    const bins = calculateAgp(sampleEntries, 'Europe/London', 'mmol/L', 3);
    const opt = buildAgpEChartsOption(bins, 'mmol/L', '14-Day AGP');
    const json = JSON.parse(JSON.stringify(opt));
    expect(json.$height).toBeGreaterThanOrEqual(360);
    expect(Array.isArray(json.series)).toBe(true);
    expect(json.series.length).toBeGreaterThanOrEqual(5);
  });

  it('builds a GoodNumbers cluster overlay ECharts option with aligned excursions and treatments', () => {
    const hs = detectHotspots(sampleEntries, {
      timezone: 'Europe/London',
      units: 'mmol/L',
    });
    expect(hs.clusters.length).toBeGreaterThan(0);
    const opt = buildClusterOverlayEChartsOption(
      hs.clusters[0],
      sampleEntries,
      sampleTreatments,
      'Europe/London',
      'mmol/L',
    );
    const json = JSON.parse(JSON.stringify(opt));
    expect(Array.isArray(json.grid)).toBe(true);
    expect(json.grid).toHaveLength(2);
    expect(json.series.length).toBeGreaterThanOrEqual(4);
  });

  it('builds a 24h autotune basal step comparison + 3h deviation ECharts option', () => {
    const fakeAutotune: any = {
      units: 'mmol/L',
      profileUsed: 'ActiveLoop',
      totalDailyBasal: { current: 27.64, recommended: 26.1, delta: -1.54, deltaPct: -5.6 },
      basalComparison: Array.from({ length: 24 }, (_, h) => ({
        hour: `${String(h).padStart(2, '0')}:00`,
        currentRate: 1.15,
        recommendedRate: 1.05,
        delta: -0.1,
        deltaPct: -8.7,
      })),
      hourlyBasalDeviationsMgdl: Array.from({ length: 8 }, (_, i) => ({
        block: `${String(i * 3).padStart(2, '0')}:00-${String((i + 1) * 3).padStart(2, '0')}:00`,
        count: 30,
        medianDeviation: -1.5,
      })),
    };
    const opt = buildAutotuneBasalEChartsOption(fakeAutotune);
    const json = JSON.parse(JSON.stringify(opt));
    expect(json.grid).toHaveLength(2);
    expect(json.series).toHaveLength(3);
  });

  it('builds a 3-track synchronized multi-day trace with dataZoom and profile switch markLines', () => {
    const opt = buildMultiDayTraceEChartsOption(
      sampleEntries,
      sampleTreatments,
      'mmol/L',
      'Europe/London',
      [{ timestamp: '2026-12-02T07:30:00Z', label: 'Wed AM Run (1.5mi)' }],
    );
    const json = JSON.parse(JSON.stringify(opt));
    expect(json.grid).toHaveLength(3);
    expect(Array.isArray(json.dataZoom)).toBe(true);
    expect(json.series.length).toBeGreaterThanOrEqual(4);
  });
});
