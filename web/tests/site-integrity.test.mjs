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

import { parseAuthRedirect, publicKeyKind, validateConfig } from '../assets/js/auth-core.js';
import { Page, planAuthFlow } from '../assets/js/auth-flow.js';
import SITE_CONFIG from '../config.js';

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
        assert.match(visible, /valid for 1 hour/);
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

  test('is honest about what is live and what is still unproven', () => {
    // The site IS deployed and configured now; the honest caveat moved to the
    // email flows, which have not been exercised with a real inbox.
    assert.match(readme, /table-master-25-auth\.pages\.dev/);
    assert.match(readme, /HTTPS/);
    assert.match(readme, /not yet proven|unverified/i);
    // The status paragraph is a wrapped blockquote, so flatten markers and whitespace.
    const flat = readme.replace(/^>\s?/gm, '').replace(/\s+/g, ' ');
    assert.match(flat, /no real verification or password-reset email has been sent or clicked/i);
    assert.equal(/this site is not deployed yet/i.test(readme), false, 'stale "not deployed" claim left in the docs');
  });

  test('documents the configured project and where the public key comes from', () => {
    assert.match(readme, /rezwxgyjnpwvcpredsfj/);
    assert.match(readme, /sb_publishable_/);
    assert.match(readme, /Publishable key/);
    assert.match(readme, /check:live/);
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

  test('the shipped config holds the real project URL and a PUBLIC key', () => {
    const config = read('config.js');
    // Regression: the placeholders used to ship, which made the deployed site
    // render "THIS PAGE IS NOT CONFIGURED YET".
    assert.equal(config.includes('REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL'), false, 'supabaseUrl is still a placeholder');
    assert.equal(config.includes('REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY'), false, 'supabaseAnonKey is still a placeholder');
    assert.match(config, /supabaseUrl: 'https:\/\/[a-z0-9]{20}\.supabase\.co'/);
    assert.match(config, /supabaseAnonKey: 'sb_publishable_[A-Za-z0-9_-]{20,}'/);
    // Nothing privileged may ever be committed here.
    assert.equal(/sb_secret_[A-Za-z0-9_-]{20,}/i.test(config), false, 'a secret key was committed');
    assert.equal(/service[_-]?role/i.test(withoutComments(config)), false, 'service_role material was committed');
    assert.match(config, /minPasswordLength: 6/);
    assert.match(config, /appScheme: 'tablemaster25'/);
    assert.match(config, /appHost: 'auth-callback'/);
  });

  test('the shipped config passes the website\'s own validator', () => {
    const validated = validateConfig({
      supabaseUrl: SITE_CONFIG.supabaseUrl,
      supabaseAnonKey: SITE_CONFIG.supabaseAnonKey,
    });
    assert.equal(validated.ok, true, validated.problem);
    assert.equal(validated.normalized, 'https://rezwxgyjnpwvcpredsfj.supabase.co');
    assert.equal(publicKeyKind(SITE_CONFIG.supabaseAnonKey), 'publishable');
  });

  test('the deployed site no longer renders "THIS PAGE IS NOT CONFIGURED YET"', () => {
    // Regression for the reported Cloudflare Pages symptom: a plain visit with the
    // shipped config must produce the real pending page, not the configuration error.
    const validated = validateConfig(SITE_CONFIG);
    assert.equal(validated.ok, true, validated.problem);
    const view = planAuthFlow({
      // the real deployed origin, parsed by the same parser the site uses
      callback: parseAuthRedirect('https://table-master-25-auth.pages.dev/'),
      configOk: validated.ok,
      configProblem: validated.problem,
    });
    assert.notEqual(view.page, Page.NOT_CONFIGURED);
    assert.notEqual(view.heading, 'THIS PAGE IS NOT CONFIGURED YET');
    assert.equal(view.page, Page.PENDING, 'a plain visit should show the verification-pending page');
  });

  test('the placeholder config still produces the honest "not configured" page', () => {
    const broken = validateConfig({
      supabaseUrl: 'REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL',
      supabaseAnonKey: 'REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY',
    });
    assert.equal(broken.ok, false);
    assert.match(broken.problem, /The Supabase project URL is not configured on this site yet\./);
    const view = planAuthFlow({
      // the real deployed origin, parsed by the same parser the site uses
      callback: parseAuthRedirect('https://table-master-25-auth.pages.dev/'),
      configOk: broken.ok,
      configProblem: broken.problem,
    });
    assert.equal(view.page, Page.NOT_CONFIGURED);
    assert.equal(view.heading, 'THIS PAGE IS NOT CONFIGURED YET');
  });

  test('the static security gate passes', () => {
    const output = execFileSync(process.execPath, [resolve(webRoot, 'scripts/check-site.mjs')], {
      encoding: 'utf8',
      cwd: repoRoot,
    });
    assert.match(output, /WEBSITE CHECKS PASSED/);
  });
});
