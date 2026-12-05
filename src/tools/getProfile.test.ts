import { getProfile } from './getProfile';
import { NightscoutClient } from '../lib/nightscout';

describe('getProfile tool', () => {
  it('returns active profile normalized to requested units with total daily basal', async () => {
    const mockClient = {
      getProfiles: jest.fn().mockResolvedValue([
        {
          _id: 'p1',
          defaultProfile: 'Default',
          startDate: '2026-11-20T00:00:00Z',
          store: {
            Default: {
              dia: 5,
              units: 'mmol',
              timezone: 'Europe/London',
              basal: [
                { time: '00:00', value: 0.8, timeAsSeconds: 0 },
                { time: '06:00', value: 1.0, timeAsSeconds: 21600 },
                { time: '22:00', value: 0.7, timeAsSeconds: 79200 },
              ],
              carbratio: [{ time: '00:00', value: 10 }],
              sens: [{ time: '00:00', value: 2.5 }],
              target_low: [{ time: '00:00', value: 4.5 }],
              target_high: [{ time: '00:00', value: 6.5 }],
            },
          },
        },
      ]),
    } as unknown as NightscoutClient;

    const result = await getProfile({ units: 'mmol/L' }, mockClient);
    expect(result.activeProfileName).toBe('Default');
    expect(result.diaHours).toBe(5);
    // 6h * 0.8 + 16h * 1.0 + 2h * 0.7 = 4.8 + 16.0 + 1.4 = 22.2 U/day
    expect(result.totalDailyBasal).toBeCloseTo(22.2, 1);
    expect(result.units).toBe('mmol/L');
    expect(result.sensitivity[0].value).toBeCloseTo(2.5, 1);
  });
});
