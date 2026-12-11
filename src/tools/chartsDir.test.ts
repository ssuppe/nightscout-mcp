import os from 'node:os';
import path from 'node:path';
import { resolveChartsDir } from './buildChart.js';

describe('resolveChartsDir', () => {
  it('uses CHARTS_DIR when set', () => {
    expect(resolveChartsDir({ CHARTS_DIR: '/srv/charts' })).toBe('/srv/charts');
  });

  it('falls back to a portable temp directory (no user-specific paths)', () => {
    const dir = resolveChartsDir({});
    expect(dir).toBe(path.join(os.tmpdir(), 'nightscout-mcp', 'charts'));
    expect(dir).not.toMatch(/\/home\/[a-z]+/);
  });
});
