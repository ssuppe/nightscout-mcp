/**
 * Stateless Streamable HTTP MCP server for Nightscout.
 * Stateless mode (sessionIdGenerator: undefined) allows restarting the service
 * after live code edits without invalidating active MCP client chat sessions.
 */

import express from 'express';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { NightscoutClient } from './lib/nightscout.js';
import {
  getEntries,
  getEntriesInputShape,
  GetEntriesInput,
} from './tools/getEntries.js';
import {
  getTreatments,
  getTreatmentsInputShape,
} from './tools/getTreatments.js';
import { getProfile, getProfileInputShape } from './tools/getProfile.js';
import {
  getSummaryStats,
  getSummaryStatsInputShape,
} from './tools/getSummaryStats.js';
import { getAgp, getAgpInputShape } from './tools/getAgp.js';
import {
  runDetectHotspots,
  detectHotspotsInputShape,
} from './tools/detectHotspots.js';
import { runAutotune, runAutotuneInputShape } from './tools/runAutotune.js';
import { buildChart, buildChartInputShape } from './tools/buildChart.js';

export function createMcpServer(client: NightscoutClient): McpServer {
  const server = new McpServer({
    name: 'nightscout',
    version: '2.0.0',
  });

  server.registerTool(
    'get_entries',
    {
      title: 'Get Entries',
      description:
        'Retrieves raw Nightscout CGM entries (sgv in mg/dL, date, dateString, direction). Prefer get_summary_stats, get_agp, or detect_hotspots for multi-day analysis to keep responses compact.',
      inputSchema: getEntriesInputShape,
    },
    async (input: GetEntriesInput) => {
      const entries = await getEntries(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(entries, null, 2) }] };
    },
  );

  server.registerTool(
    'get_treatments',
    {
      title: 'Get Treatments',
      description:
        'Retrieves Nightscout treatments (boluses, carbs, temp basals, notes, overrides).',
      inputSchema: getTreatmentsInputShape,
    },
    async (input: any) => {
      const treatments = await getTreatments(input, { nightscout: client });
      return { content: [{ type: 'text', text: JSON.stringify(treatments, null, 2) }] };
    },
  );

  server.registerTool(
    'get_profile',
    {
      title: 'Get Profile',
      description:
        'Retrieves the active Nightscout basal schedule, total daily basal, carb ratios, ISF sensitivity, targets (normalized to mmol/L by default), DIA, timezone, and recent profile switch history.',
      inputSchema: getProfileInputShape,
    },
    async (input: any) => {
      const profile = await getProfile(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(profile, null, 2) }] };
    },
  );

  server.registerTool(
    'get_summary_stats',
    {
      title: 'Get Summary Stats (Voyager Scorecard)',
      description:
        'Computes TIR (3.9-10.0 mmol/L), TITR (3.9-7.8 mmol/L), TBR (<3.9), Very Low (<3.0), TAR (>10.0), Very High (>13.9), Avg Glucose, GMI, CV%, period-over-period deltas, safety-first clinical flags, 4-block time-of-day stats, and daily carb/bolus summary.',
      inputSchema: getSummaryStatsInputShape,
    },
    async (input: any) => {
      const summary = await getSummaryStats(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(summary, null, 2) }] };
    },
  );

  server.registerTool(
    'get_agp',
    {
      title: 'Get Ambulatory Glucose Profile (AGP)',
      description:
        'Computes 48 half-hour local-timezone percentile buckets (p5, p25, median, mean, p75, p95) ready for AGP charting in mmol/L (or mg/dL).',
      inputSchema: getAgpInputShape,
    },
    async (input: any) => {
      const agp = await getAgp(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(agp, null, 2) }] };
    },
  );

  server.registerTool(
    'detect_hotspots',
    {
      title: 'Detect Glycemic Hotspots & Recurring Clusters',
      description:
        'Detects hyper/hypo excursions (with spike splitting) and groups recurring excursions within a circular time-of-day window across >=2 distinct days. Safety-first ordering (hypos first).',
      inputSchema: detectHotspotsInputShape,
    },
    async (input: any) => {
      const hotspots = await runDetectHotspots(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(hotspots, null, 2) }] };
    },
  );

  server.registerTool(
    'run_autotune',
    {
      title: 'Run OpenAPS oref0 Autotune',
      description:
        'Runs iterative day-by-day OpenAPS oref0 autotune on Nightscout CGM, treatment, and profile data. Returns current vs recommended ISF (mmol/L + mg/dL), Carb Ratio (g/U), 24-hour basal schedule comparison, TDD basal delta, categorization counts, and 3-hour median basal deviations.',
      inputSchema: runAutotuneInputShape,
    },
    async (input: any) => {
      const result = await runAutotune(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(result, null, 2) }] };
    },
  );

  server.registerTool(
    'build_chart',
    {
      title: 'Build Interactive ECharts Spec (GoodNumbers)',
      description:
        'Builds a declarative Apache ECharts spec file (.echarts.json) for agp, hotspot_cluster, autotune_basal, or multi_day_trace and returns a compact 3-line ```echarts $src Markdown block for instant zero-token inline rendering in compatible chat clients.',
      inputSchema: buildChartInputShape,
    },
    async (input: any) => {
      const result = await buildChart(input, client);
      return { content: [{ type: 'text', text: JSON.stringify(result, null, 2) }] };
    },
  );

  return server;
}

export function createApp(client: NightscoutClient): express.Express {
  const app = express();
  app.use(express.json({ limit: '4mb' }));

  app.get('/health', (_req, res) => {
    res.json({ ok: true, server: 'nightscout-mcp', version: '2.0.0', mode: 'stateless' });
  });

  app.post('/mcp', async (req, res) => {
    const server = createMcpServer(client);
    const transport = new StreamableHTTPServerTransport({
      sessionIdGenerator: undefined, // stateless: survives service restarts seamlessly
    });

    res.on('close', () => {
      transport.close().catch(() => {});
      server.close().catch(() => {});
    });

    try {
      await server.connect(transport);
      await transport.handleRequest(req, res, req.body);
    } catch (error) {
      if (!res.headersSent) {
        res.status(500).json({
          jsonrpc: '2.0',
          error: {
            code: -32603,
            message: error instanceof Error ? error.message : 'Internal server error',
          },
          id: null,
        });
      }
    }
  });

  app.get('/mcp', (_req, res) => {
    res.status(405).json({
      jsonrpc: '2.0',
      error: { code: -32000, message: 'Method not allowed in stateless mode.' },
      id: null,
    });
  });

  app.delete('/mcp', (_req, res) => {
    res.status(200).json({ ok: true });
  });

  return app;
}
