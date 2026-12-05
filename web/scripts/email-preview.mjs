/**
 * Renders the Supabase email templates locally with SAMPLE values so they can be
 * reviewed in a browser before they are pasted into the Supabase dashboard.
 *
 * Supabase renders these templates with Go's html/template engine. Only the
 * variables below exist — anything else would render as an empty string:
 *   .ConfirmationURL .Email .NewEmail .SendingTo .SiteURL .Token .TokenHash
 *   .RedirectTo .Data
 *
 * The preview replaces {{ .X }} with sample text and disables the call-to-action
 * link, so clicking it in a preview can never start a real request.
 */

import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const templateDir = resolve(here, '..', 'email-templates');

/** Every variable Supabase Auth provides, per template type. */
export const SUPPORTED_VARIABLES = Object.freeze({
  signup: ['ConfirmationURL', 'Email', 'Token', 'TokenHash', 'SiteURL', 'RedirectTo', 'Data'],
  recovery: ['ConfirmationURL', 'Email', 'Token', 'TokenHash', 'SiteURL', 'RedirectTo', 'Data'],
  email_change: [
    'ConfirmationURL',
    'Email',
    'NewEmail',
    'SendingTo',
    'Token',
    'TokenHash',
    'SiteURL',
    'RedirectTo',
    'Data',
  ],
});

/** The three templates, the dashboard slot each one belongs to, and its subject. */
export const EMAIL_TEMPLATES = Object.freeze([
  {
    name: 'confirm-email',
    file: 'confirm-email.html',
    dashboardSlot: 'Confirm signup',
    subject: 'Confirm your TABLE MASTER 25 email address',
    actionType: 'signup',
    cta: 'VERIFY MY EMAIL',
  },
  {
    name: 'reset-password',
    file: 'reset-password.html',
    dashboardSlot: 'Reset password',
    subject: 'Reset your TABLE MASTER 25 password',
    actionType: 'recovery',
    cta: 'RESET MY PASSWORD',
  },
  {
    name: 'change-email',
    file: 'change-email.html',
    dashboardSlot: 'Confirm email change',
    subject: 'Confirm your new TABLE MASTER 25 email address',
    actionType: 'email_change',
    cta: 'CONFIRM NEW EMAIL',
  },
]);

const SAMPLE_TOKEN_HASH = 'a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c';

/**
 * The link Supabase puts into {{ .ConfirmationURL }}.
 *
 * Built exactly like GoTrue does: externalURL + the configured verify path +
 * `?token=<token_hash>&type=<action>&redirect_to=<encoded redirect>`
 * (see getPath() in internal/mailer/templatemailer/templatemailer.go).
 */
export function sampleConfirmationUrl({
  actionType,
  projectUrl = 'https://YOUR-PROJECT-REF.supabase.co',
  redirectTo = 'https://YOUR-VERIFICATION-SITE.example',
} = {}) {
  const path = '/auth/v1/verify';
  const query =
    `token=${encodeURIComponent(SAMPLE_TOKEN_HASH)}` +
    `&type=${encodeURIComponent(actionType)}` +
    `&redirect_to=${encodeURIComponent(redirectTo)}`;
  return `${projectUrl.replace(/\/+$/, '')}${path}?${query}`;
}

/** Sample values for every variable a template may reference. */
export function sampleValues(options = {}) {
  const actionType = options.actionType || 'signup';
  return {
    ConfirmationURL: sampleConfirmationUrl({ actionType, ...options }),
    Email: options.email || 'player@example.com',
    NewEmail: options.newEmail || 'new.address@example.com',
    SendingTo: options.newEmail || 'new.address@example.com',
    SiteURL: options.projectUrl || 'https://YOUR-PROJECT-REF.supabase.co',
    Token: '123456',
    TokenHash: SAMPLE_TOKEN_HASH,
    RedirectTo: options.redirectTo || 'https://YOUR-VERIFICATION-SITE.example',
    Data: '{}',
  };
}

/** Substitutes {{ .Name }} the way Go's html/template engine would. */
export function renderTemplate(source, values) {
  return String(source).replace(/{{\s*\.([A-Za-z0-9_]+)\s*}}/g, (match, name) => {
    if (!Object.prototype.hasOwnProperty.call(values, name)) return '';
    return escapeHtml(String(values[name]));
  });
}

function escapeHtml(value) {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

/** Reads and renders one template by name. */
export function previewTemplate(name, options = {}) {
  const template = EMAIL_TEMPLATES.find((entry) => entry.name === name);
  if (!template) return null;
  const source = readFileSync(resolve(templateDir, template.file), 'utf8');
  const values = sampleValues({ actionType: template.actionType, ...options });
  const rendered = renderTemplate(source, values)
    // point the CTA at a harmless anchor in previews
    .replace(/href="https:\/\/YOUR-PROJECT-REF[^"]*"/, 'href="#preview-disabled"');
  return { template, values, html: rendered };
}

/** A small index page linking every preview. */
export function previewIndexHtml(options = {}) {
  const rows = EMAIL_TEMPLATES.map((template) => {
    const url = sampleConfirmationUrl({ actionType: template.actionType, ...options });
    return `<tr>
      <td style="padding:10px 12px;border-bottom:1px solid #2A3768;">
        <a href="/email-preview/${template.name}" style="color:#4CC9F0;font-weight:bold;text-decoration:none;">${template.dashboardSlot}</a>
        <div style="color:#B9C4E8;font-size:12px;padding-top:4px;">${template.file} &middot; subject: “${template.subject}”</div>
      </td>
      <td style="padding:10px 12px;border-bottom:1px solid #2A3768;color:#8B97C4;font-size:11px;word-break:break-all;">{{ .ConfirmationURL }} &rarr; ${url}</td>
    </tr>`;
  }).join('');

  return `<!doctype html>
<html lang="en"><head><meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>TABLE MASTER 25 — Email template previews</title>
<style>
  body { margin:0; padding:28px 18px; background:#0B1026; color:#F3F6FF;
         font-family:'Trebuchet MS','Segoe UI',system-ui,sans-serif; }
  h1 { font-size:20px; letter-spacing:.08em; margin:0 0 6px; }
  p.lead { color:#B9C4E8; font-size:13px; margin:0 0 22px; max-width:60rem; line-height:1.6; }
  table { width:100%; max-width:60rem; border-collapse:collapse; background:#151E3F;
          border:1px solid #2A3768; border-radius:16px; overflow:hidden; }
  code { color:#FFD166; }
  a.back { display:inline-block; margin-top:20px; color:#4CC9F0; font-size:13px; }
</style></head>
<body>
  <h1>EMAIL TEMPLATE PREVIEWS</h1>
  <p class="lead">
    Sample rendering of the three Supabase email templates with placeholder values.
    The buttons are disabled here — in the real emails they point at
    <code>{{ .ConfirmationURL }}</code>, which Supabase verifies and then redirects
    to your website. Nothing is sent and no Supabase project is contacted.
  </p>
  <table>${rows}</table>
  <a class="back" href="/?demo=pending">&larr; back to the verification website preview</a>
</body></html>`;
}
