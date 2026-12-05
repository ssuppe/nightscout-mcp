import axios from 'axios';
import crypto from 'node:crypto';
import { NightscoutClient } from './nightscout';

jest.mock('axios');
const mockedAxios = axios as jest.Mocked<typeof axios>;

describe('NightscoutClient auth and range helpers', () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it('sends access tokens (role-hex) as query ?token= parameter', async () => {
    mockedAxios.get.mockResolvedValue({ data: [] });
    const client = new NightscoutClient('https://ns.example.com/', 'reader-0123456789abcdef');
    await client.getEntries(5);

    expect(mockedAxios.get).toHaveBeenCalledWith(
      'https://ns.example.com/api/v1/entries.json',
      expect.objectContaining({
        params: expect.objectContaining({ count: 5, token: 'reader-0123456789abcdef' }),
      }),
    );
  });

  it('sends JWT tokens as Bearer Authorization header', async () => {
    mockedAxios.get.mockResolvedValue({ data: [] });
    const jwt = 'aaa.bbb.ccc';
    const client = new NightscoutClient('https://ns.example.com', jwt);
    await client.getEntries(5);

    expect(mockedAxios.get).toHaveBeenCalledWith(
      'https://ns.example.com/api/v1/entries.json',
      expect.objectContaining({
        headers: expect.objectContaining({ Authorization: `Bearer ${jwt}` }),
      }),
    );
  });

  it('hashes plain API secrets with SHA-1 in api-secret header', async () => {
    mockedAxios.get.mockResolvedValue({ data: [] });
    const secret = 'myplainsecret123';
    const expectedSha1 = crypto.createHash('sha1').update(secret).digest('hex');
    const client = new NightscoutClient('https://ns.example.com', secret);
    await client.getEntries(5);

    expect(mockedAxios.get).toHaveBeenCalledWith(
      'https://ns.example.com/api/v1/entries.json',
      expect.objectContaining({
        headers: expect.objectContaining({ 'api-secret': expectedSha1 }),
      }),
    );
  });

  it('fetches profile records from /api/v1/profile.json', async () => {
    mockedAxios.get.mockResolvedValue({
      data: [
        {
          _id: 'p1',
          defaultProfile: 'Default',
          startDate: '2026-11-01T00:00:00Z',
          store: {
            Default: {
              dia: 5,
              units: 'mmol',
              timezone: 'Europe/London',
              basal: [{ time: '00:00', value: 0.8 }],
              carbratio: [{ time: '00:00', value: 10 }],
              sens: [{ time: '00:00', value: 2.5 }],
              target_low: [{ time: '00:00', value: 4.5 }],
              target_high: [{ time: '00:00', value: 6.5 }],
            },
          },
        },
      ],
    });
    const client = new NightscoutClient('https://ns.example.com', 'reader-0123456789abcdef');
    const profiles = await client.getProfiles(5);
    expect(profiles).toHaveLength(1);
    expect(profiles[0].defaultProfile).toBe('Default');
  });

  it('chunks fetchTreatmentsRange across 14-day windows and deduplicates boundary items', async () => {
    const t1 = { _id: 'a', eventType: 'Meal Bolus', created_at: '2026-10-05T12:00:00.000Z', carbs: 40, insulin: 5 };
    const t2 = { _id: 'b', eventType: 'Meal Bolus', created_at: '2026-10-20T12:00:00.000Z', carbs: 30, insulin: 4 };
    const t3 = { _id: 'c', eventType: 'Meal Bolus', created_at: '2026-11-05T12:00:00.000Z', carbs: 50, insulin: 6 };

    mockedAxios.get
      .mockResolvedValueOnce({ data: [t1] })
      .mockResolvedValueOnce({ data: [t1, t2] }) // duplicate t1 at boundary
      .mockResolvedValueOnce({ data: [t3] })
      .mockResolvedValueOnce({ data: [] });

    const client = new NightscoutClient('https://ns.example.com', 'reader-0123456789abcdef', 0);
    const res = await client.fetchTreatmentsRange(
      new Date('2026-10-01T00:00:00.000Z'),
      new Date('2026-11-15T00:00:00.000Z'),
    );

    expect(mockedAxios.get.mock.calls.length).toBeGreaterThanOrEqual(3);
    expect(res.map((r) => r._id)).toEqual(['a', 'b', 'c']);
  });

  it('adaptively bisects a treatment chunk if Nightscout hits the per-request limit', async () => {
    const from = new Date('2026-11-01T00:00:00.000Z');
    const to = new Date('2026-11-05T00:00:00.000Z');

    // First call hits custom maxPerChunk=2 -> triggers bisection into 2 halves
    mockedAxios.get
      .mockResolvedValueOnce({
        data: [
          { _id: 'x1', eventType: 'Temp Basal', created_at: '2026-11-01T01:00:00.000Z' },
          { _id: 'x2', eventType: 'Temp Basal', created_at: '2026-11-01T02:00:00.000Z' },
        ],
      })
      .mockResolvedValueOnce({
        data: [{ _id: 'x1', eventType: 'Temp Basal', created_at: '2026-11-01T01:00:00.000Z' }],
      })
      .mockResolvedValueOnce({
        data: [{ _id: 'x3', eventType: 'Temp Basal', created_at: '2026-11-04T12:00:00.000Z' }],
      });

    const client = new NightscoutClient('https://ns.example.com', 'reader-0123456789abcdef', 0);
    const res = await client.fetchTreatmentsRange(from, to, { maxPerChunk: 2 });

    expect(mockedAxios.get).toHaveBeenCalledTimes(3);
    expect(res.map((r) => r._id)).toEqual(['x1', 'x3']);
  });
});
