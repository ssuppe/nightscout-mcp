# Nightscout MCP Server

Read-only [Model Context Protocol (MCP)](https://modelcontextprotocol.io) server for Nightscout built with `@modelcontextprotocol/sdk`, featuring stateless Streamable HTTP transport, clinical glucose analytics (Scorecards, AGP, Hotspot Clusters), and integrated OpenAPS `oref0-autotune`.

> **Medical Disclaimer:** For educational and self-reflection use only. Not a medical device and does not provide medical advice.

## Tools

| Tool | Purpose |
| :--- | :--- |
| `get_profile` | Active Nightscout basal schedule, total daily basal, carb ratios, ISF (`mmol/L` or `mg/dL`), targets, DIA, and profile switch history. |
| `get_summary_stats` | Voyager Scorecard (TIR, TITR, TBR, Very Low, TAR, Avg, GMI, CV%), period-over-period deltas, safety-first flags, 4-block time-of-day stats, and daily carb/bolus summary. |
| `get_agp` | 48 half-hour local-timezone percentile buckets (`p5`, `p25`, `median`, `mean`, `p75`, `p95`). |
| `detect_hotspots` | Recurring hyper/hypo excursion clusters with integrated spike splitting (hypos prioritized first). |
| `run_autotune` | Iterative day-by-day OpenAPS `oref0-autotune` comparing current vs. recommended ISF, Carb Ratio, and 24-hour basal schedule. |
| `build_chart` | Builds declarative Apache ECharts `.echarts.json` specs (`agp`, `hotspot_cluster`, `autotune_basal`, `multi_day_trace`) for inline interactive rendering. |
| `get_entries` | Raw Nightscout v1 CGM entries. |
| `get_treatments` | Raw Nightscout v1 treatments (boluses, carbs, temp basals, notes, overrides). |

## Setup

1. Install dependencies:
   ```bash
   npm install
   ```
2. Copy `.env.example` to `.env` and fill in your credentials:
   ```env
   NIGHTSCOUT_URL=https://your-nightscout-site.com
   NIGHTSCOUT_TOKEN=your-access-token-or-jwt-or-api-secret
   HOST=127.0.0.1
   PORT=8770
   DEFAULT_UNITS=mmol/L
   DEFAULT_TIMEZONE=Europe/London
   # Optional: where build_chart writes .echarts.json specs (default: <os tmpdir>/nightscout-mcp/charts)
   CHARTS_DIR=
   ```
   Supports Nightscout read-only access tokens (`role-hex` via `?token=`), JWTs (`Authorization: Bearer`), SHA-1 hashes, and plain API secrets (auto-hashed via SHA-1).
3. Build, test, and run:
   ```bash
   npm test
   npm run build
   npm start        # or `npm run dev` for TypeScript hot-run via tsx
   ```
   The server runs in **stateless Streamable HTTP** mode at `http://127.0.0.1:8770/mcp` (plus `GET /health`), so restarting after local code edits never invalidates active MCP client sessions.

## Connecting an MCP Client

Point any Streamable HTTP MCP client at the local endpoint:

```json
{
  "mcpServers": {
    "nightscout": {
      "url": "http://127.0.0.1:8770/mcp"
    }
  }
}
```

## CLI Runner

Every MCP tool can also be invoked directly from the command line:

```bash
npm run cli -- get_summary_stats '{"days": 7, "units": "mmol/L"}'
npm run cli -- run_autotune '{"days": 7}'
```

## Design & Architecture Docs

- [System Design](docs/DESIGN.md)
- [Product Requirements](docs/PRD.md)
- [Project Conventions](docs/CONVENTIONS.md)
- [Testing Guide](docs/HOW_TO_WRITE_A_TEST.md)

## License

MIT License (including vendored `oref0` autotune library under `src/vendor/oref0-autotune/LICENSE.txt`).
