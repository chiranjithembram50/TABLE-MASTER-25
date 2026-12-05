/**
 * Boots `site.js` inside the minimal DOM stub and prints the rendered page as
 * JSON. Used by site-render.test.mjs; one process per URL, because the module
 * runs its start-up logic once at import time.
 *
 *   node web/tests/dom-runner.mjs "<url>"
 */

import { installDom } from './dom-stub.mjs';

const href = process.argv[2] || 'https://tablemaster25.example.com/';
const dom = installDom(href);

await import('../assets/js/site.js');

// Let any asynchronous verification settle (demo pages render synchronously).
await new Promise((resolve) => setTimeout(resolve, 50));

process.stdout.write(
  JSON.stringify({
    href,
    dump: dom.dump(),
    replaceStateCalls: dom.replaceStateCalls,
    storage: [...dom.storage.entries()],
    fetchCalls: dom.fetchCalls,
    reloads: dom.reloads,
  }),
);
