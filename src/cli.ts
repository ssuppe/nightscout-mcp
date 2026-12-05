import 'dotenv/config';
import { NightscoutClient } from './lib/nightscout.js';
import { getEntries } from './tools/getEntries.js';
import { getTreatments } from './tools/getTreatments.js';
import { getProfile } from './tools/getProfile.js';
import { getSummaryStats } from './tools/getSummaryStats.js';
import { getAgp } from './tools/getAgp.js';
import { runDetectHotspots } from './tools/detectHotspots.js';
import { runAutotune } from './tools/runAutotune.js';
import { buildChart } from './tools/buildChart.js';

async function main() {
  const [, , toolName, rawJson] = process.argv;
  if (!toolName) {
    console.error(
      'Usage: npm run cli -- <get_profile|get_summary_stats|get_agp|detect_hotspots|run_autotune|get_entries|get_treatments> [jsonArgs]',
    );
    process.exit(1);
  }

  const nightscoutUrl = process.env.NIGHTSCOUT_URL;
  if (!nightscoutUrl) {
    throw new Error('NIGHTSCOUT_URL is not set.');
  }
  const client = new NightscoutClient(nightscoutUrl, process.env.NIGHTSCOUT_TOKEN);
  const args = rawJson ? JSON.parse(rawJson) : {};

  let result: unknown;
  switch (toolName) {
    case 'get_profile':
      result = await getProfile(args, client);
      break;
    case 'get_summary_stats':
      result = await getSummaryStats(args, client);
      break;
    case 'get_agp':
      result = await getAgp(args, client);
      break;
    case 'detect_hotspots':
      result = await runDetectHotspots(args, client);
      break;
    case 'run_autotune':
      result = await runAutotune(args, client);
      break;
    case 'build_chart':
      result = await buildChart(args, client);
      break;
    case 'get_entries':
      result = await getEntries(args, client);
      break;
    case 'get_treatments':
      result = await getTreatments(args, { nightscout: client });
      break;
    default:
      throw new Error(`Unknown tool: ${toolName}`);
  }

  console.log(JSON.stringify(result, null, 2));
}

main().catch((err) => {
  console.error(err instanceof Error ? err.message : err);
  process.exit(1);
});
