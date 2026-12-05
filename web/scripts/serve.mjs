#!/usr/bin/env node
/**
 * Zero-dependency static server for local review of the TABLE MASTER 25
 * account verification website.
 *
 *   node web/scripts/serve.mjs [port]
 *
 * It serves the site exactly as a static host would (no build step, no
 * rewriting), and prints the preview URLs for every page. Binds to 0.0.0.0 so it
 * works inside sandboxes and containers.
 */

import { createServer } from 'node:http';
import { EMAIL_TEMPLATES, previewIndexHtml, previewTemplate } from './email-preview.mjs';
import { readFile, stat } from 'node:fs/promises';
import { dirname, extname, join, normalize, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');
const port = Number(process.argv[2] || process.env.PORT || 4173);

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.ico': 'image/x-icon',
  '.webmanifest': 'application/manifest+json',
  '.txt': 'text/plain; charset=utf-8',
};

const DEMO_LINKS = ['pending', 'success', 'error', 'reset', 'reset-done', 'reset-error', 'app', 'unconfigured'];

async function send(res, status, body, type) {
  res.writeHead(status, {
    'Content-Type': type,
    'Cache-Control': 'no-store',
    'X-Content-Type-Options': 'nosniff',
    'Referrer-Policy': 'no-referrer',
  });
  res.end(body);
}

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
    const requested = decodeURIComponent(url.pathname);

    // Rendered previews of the three Supabase email templates (development only;
    // nothing is sent and no Supabase project is contacted).
    if (requested === '/email-preview' || requested === '/email-preview/') {
      await send(res, 200, previewIndexHtml(), 'text/html; charset=utf-8');
      return;
    }
    if (requested.startsWith('/email-preview/')) {
      const name = requested.slice('/email-preview/'.length).replace(/\/$/, '');
      const preview = previewTemplate(name);
      if (!preview) {
        const known = EMAIL_TEMPLATES.map((entry) => entry.name).join(', ');
        await send(res, 404, `Unknown template "${name}". Available: ${known}`, 'text/plain; charset=utf-8');
        return;
      }
      await send(res, 200, preview.html, 'text/html; charset=utf-8');
      return;
    }
    const relative = normalize(requested).replace(/^(\.\.[/\\])+/, '').replace(/^\/+/, '');
    let target = resolve(webRoot, relative || 'index.html');

    // Never escape the site root.
    if (!target.startsWith(webRoot)) {
      await send(res, 403, 'Forbidden', 'text/plain; charset=utf-8');
      return;
    }

    let info = await stat(target).catch(() => null);
    if (info?.isDirectory()) {
      target = join(target, 'index.html');
      info = await stat(target).catch(() => null);
    }
    if (!info?.isFile()) {
      // A static host would 404 here; the real site is a single page, so fall
      // back to index.html and let the client-side router answer.
      target = join(webRoot, 'index.html');
      info = await stat(target).catch(() => null);
      if (!info?.isFile()) {
        await send(res, 404, 'Not found', 'text/plain; charset=utf-8');
        return;
      }
    }

    const body = await readFile(target);
    await send(res, 200, body, MIME[extname(target).toLowerCase()] || 'application/octet-stream');
  } catch (error) {
    await send(res, 500, `Server error: ${error.message}`, 'text/plain; charset=utf-8');
  }
});

server.listen(port, '0.0.0.0', () => {
  const base = `http://localhost:${port}`;
  process.stdout.write(`TABLE MASTER 25 – Account Verification preview on ${base}\n`);
  process.stdout.write(`Serving ${webRoot}\n\n`);
  process.stdout.write('Preview pages (no Supabase requests are made in preview mode):\n');
  for (const name of DEMO_LINKS) process.stdout.write(`  ${base}/?demo=${name}\n`);
  process.stdout.write('\nEmail template previews (rendered with sample values, buttons disabled):\n');
  process.stdout.write(`  ${base}/email-preview\n`);
  for (const template of EMAIL_TEMPLATES) {
    process.stdout.write(`  ${base}/email-preview/${template.name}   (${template.dashboardSlot})\n`);
  }
  process.stdout.write('\nReal behaviour needs web/config.js filled in and a deployed HTTPS origin.\n');
});

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    server.close(() => process.exit(0));
  });
}
