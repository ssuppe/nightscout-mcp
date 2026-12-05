import 'dotenv/config';
import { NightscoutClient } from './lib/nightscout.js';
import { createApp } from './server.js';

async function main(): Promise<void> {
  const nightscoutUrl = process.env.NIGHTSCOUT_URL;
  if (!nightscoutUrl) {
    throw new Error('NIGHTSCOUT_URL is not set.');
  }

  const client = new NightscoutClient(nightscoutUrl, process.env.NIGHTSCOUT_TOKEN);
  const app = createApp(client);

  const port = Number(process.env.PORT || 8770);
  const host = process.env.HOST || '127.0.0.1';

  app.listen(port, host, () => {
    console.log(`Nightscout MCP server (stateless) listening on http://${host}:${port}/mcp`);
  });
}

main().catch((error) => {
  console.error('Server error:', error);
  process.exit(1);
});
