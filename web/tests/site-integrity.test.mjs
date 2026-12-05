/**
 * Integrity tests for the shipped website: branding, page structure, email
 * templates, documentation and the static security gate.
 * These tests read the published files, so they catch regressions that unit
 * tests of the pure logic cannot see.
 */

import test, { describe } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync, existsSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const webRoot = resolve(here, '..');
const repoRoot = resolve(webRoot, '..');
const read = (relative) => readFileSync(resolve(webRoot, relative), 'utf8');
const withoutComments = (text) => text.replace(/<!--[\s\S]*?-->/g, '').replace(/\/\*[\s\S]*?\*\//g, '');

describe('the published page is branded TABLE MASTER 25', () => {
  const index = read('index.html');
  const visible = withoutComments(index);

  test('the title matches the required page name', () => {
    assert.match(index, /<title>TABLE MASTER 25 – Account Verification<\/title>/);
  });

  test('the app name and logo are shown, and Supabase is never named to players', () => {
    assert.match(visible, /TABLE MASTER 25/);
    assert.match(visible, /assets\/img\/logo\.svg/);
    assert.match(visible, /Account Verification/);
    assert.equal(/supabase/i.test(visible.replace(/<script[\s\S]*?<\/script>/g, '')), false);
  });

  test('the page is mobile friendly and dark-themed like the app', () => {
    assert.match(index, /name="viewport" content="width=device-width, initial-scale=1/);
    assert.match(index, /name="theme-color" content="#0B1026"/);
    assert.match(index, /<noscript>/);
  });

  test('the controller is loaded as an ES module from a relative path', () => {
    assert.match(index, /<script type="module" src="assets\/js\/site\.js"><\/script>/);
    assert.equal(/src="\/assets/.test(index), false, 'absolute paths break hosting under a sub-path');
  });

  test('the stylesheet uses the app palette', () => {
    const css = read('assets/css/styles.css').toLowerCase();
    for (const colour of ['#0b1026', '#151e3f', '#4cc9f0', '#4361ee', '#06d6a0', '#ff6b6b', '#ffd166']) {
      assert.ok(css.includes(colour), `missing app colour ${colour}`);
    }
    assert.match(css, /prefers-reduced-motion/);
  });

  test('the logo mirrors the Android launcher icon colours', () => {
    const logo = read('assets/img/logo.svg');
    const icon = readFileSync(resolve(repoRoot, 'app/src/main/res/drawable/ic_launcher_foreground.xml'), 'utf8');
    for (const colour of ['#4CC9F0', '#06D6A0', '#FFD166', '#7209B7', '#4361EE']) {
      assert.ok(logo.includes(colour), `logo is missing ${colour}`);
      assert.ok(icon.includes(colour), `launcher icon is missing ${colour}`);
    }
  });

  test('preview mode is clearly labelled and cannot be mistaken for a real result', () => {
    const site = read('assets/js/site.js');
    assert.match(site, /PREVIEW MODE/);
    assert.match(site, /demoMode/);
    assert.match(site, /const DEMO_PAGES = Object\.freeze/);
    assert.match(site, /view\.page === Page\.WORKING && !demoMode/, 'preview mode must never call Supabase');
  });
});

describe('custom email templates', () => {
  const templates = [
    { file: 'email-templates/confirm-email.html', purpose: 'signup confirmation', cta: 'VERIFY MY EMAIL' },
    { file: 'email-templates/reset-password.html', purpose: 'password recovery', cta: 'RESET MY PASSWORD' },
    { file: 'email-templates/change-email.html', purpose: 'email change', cta: 'CONFIRM NEW EMAIL' },
  ];

  for (const template of templates) {
    describe(template.purpose, () => {
      const html = read(template.file);
      const visible = withoutComments(html);

      test('exists and carries the brand', () => {
        assert.ok(existsSync(resolve(webRoot, template.file)));
        assert.match(visible, /TABLE MASTER 25/);
      });

      test('has one visible branded button using {{ .ConfirmationURL }}', () => {
        assert.match(html, new RegExp(`href="{{\\s*\\.ConfirmationURL\\s*}}"`));
        assert.match(visible, new RegExp(template.cta));
      });

      test('states the link expiry and that it is single use', () => {
        assert.match(visible, /24 hours/);
        assert.match(visible, /works once/i);
      });

      test('is mobile friendly: table layout, inline styles, no scripts, no external images', () => {
        assert.match(html, /<table role="presentation"/);
        assert.match(html, /max-width:560px/);
        assert.equal(/<script/i.test(html), false);
        assert.equal(/<img[^>]+src="http/i.test(html), false);
        assert.equal(/<link[^>]+href="http/i.test(html), false);
      });

      test('does not expose the Supabase project URL to players', () => {
        assert.equal(/supabase\.co/i.test(visible), false);
        assert.equal(/{{\s*\.SiteURL\s*}}/.test(visible), false);
      });

      test('warns that TABLE MASTER 25 never asks for secrets by email', () => {
        assert.match(visible, /never ask/i);
      });
    });
  }

  test('the documented subject lines are recorded for the dashboard', () => {
    const readme = read('README.md');
    assert.match(readme, /Confirm your TABLE MASTER 25 email address/);
    assert.match(readme, /Reset your TABLE MASTER 25 password/);
    assert.match(readme, /Confirm your new TABLE MASTER 25 email address/);
  });
});

describe('documentation tells the owner exactly what to configure', () => {
  const readme = read('README.md');

  test('names the Supabase URL Configuration steps', () => {
    assert.match(readme, /Site URL/);
    assert.match(readme, /Redirect URLs/);
    assert.match(readme, /tablemaster25:\/\/auth-callback/);
    assert.match(readme, /Authentication → URL Configuration|Authentication -> URL Configuration/);
  });

  test('states that email confirmation must be enabled', () => {
    assert.match(readme, /Confirm email/);
  });

  test('explains where each email template is pasted', () => {
    assert.match(readme, /Email Templates/);
    assert.match(readme, /Confirm signup/);
    assert.match(readme, /Reset password/);
  });

  test('is honest that the site is not live until it is deployed', () => {
    assert.match(readme, /not deployed/i);
    assert.match(readme, /HTTPS/);
  });

  test('lists free HTTPS hosting options with real steps', () => {
    assert.match(readme, /GitHub Pages/);
    assert.match(readme, /Netlify/);
    assert.match(readme, /Cloudflare Pages/);
  });

  test('forbids committing secrets', () => {
    assert.match(readme, /service_role/);
    assert.match(readme, /never/i);
  });
});

describe('project wiring', () => {
  test('package.json exposes test, check and serve scripts', () => {
    const pkg = JSON.parse(read('package.json'));
    assert.equal(pkg.type, 'module');
    assert.match(pkg.scripts.test, /node --test/);
    assert.match(pkg.scripts.check, /check-site\.mjs/);
    assert.match(pkg.scripts.serve, /serve\.mjs/);
  });

  test('the shipped config still holds placeholders', () => {
    const config = read('config.js');
    assert.match(config, /REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL/);
    assert.match(config, /REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY/);
    assert.match(config, /minPasswordLength: 6/);
    assert.match(config, /appScheme: 'tablemaster25'/);
    assert.match(config, /appHost: 'auth-callback'/);
  });

  test('the static security gate passes', () => {
    const output = execFileSync(process.execPath, [resolve(webRoot, 'scripts/check-site.mjs')], {
      encoding: 'utf8',
      cwd: repoRoot,
    });
    assert.match(output, /WEBSITE CHECKS PASSED/);
  });
});
