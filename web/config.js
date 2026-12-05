/**
 * TABLE MASTER 25 — Account Verification website
 * PUBLIC CONFIGURATION  ← the only file you need to edit before deploying.
 *
 * Fill in the two values below from your EXISTING Supabase project:
 *   Supabase Dashboard → Project Settings → API
 *     • Project URL          → supabaseUrl
 *     • anon / public key    → supabaseAnonKey
 *
 * SECURITY: only the PUBLIC anon key belongs here. The `service_role` key, SMTP
 * passwords, Google/Facebook client secrets and database passwords must NEVER be
 * placed in this website — it is a static public site and everything in it can be
 * read by any visitor. Row Level Security and the `is_current_user_admin()`
 * function in supabase/migrations keep privileged operations server-side.
 *
 * You can also generate this file in CI with:
 *   node web/scripts/write-config.mjs "$SUPABASE_URL" "$SUPABASE_ANON_KEY"
 */

export const SITE_CONFIG = {
  /** Existing Supabase project URL, e.g. https://abcdefghijklmnop.supabase.co */
  supabaseUrl: 'REPLACE_WITH_YOUR_SUPABASE_PROJECT_URL',

  /** Existing Supabase PUBLIC anon key (starts with "eyJ"). Never a service_role key. */
  supabaseAnonKey: 'REPLACE_WITH_YOUR_SUPABASE_ANON_PUBLIC_KEY',

  /** Branding (must match the Android app). */
  appName: 'TABLE MASTER 25',
  pageTitle: 'Account Verification',

  /**
   * Minimum password length. Must match Supabase Dashboard → Authentication →
   * Policies → "Minimum password length" (GoTrue default: 6, same as the app).
   */
  minPasswordLength: 6,

  /** Deep link back into the Android app. Never carries tokens. */
  appScheme: 'tablemaster25',
  appHost: 'auth-callback',

  /**
   * Client-side anti-spam limits for "resend email" actions. Supabase also limits
   * email sends server-side (default 30 emails per hour per project), so these
   * values only improve the player experience.
   */
  resendCooldownMs: 60_000,
  resendHourlyLimit: 5,

  /** Request timeout for Supabase calls, in milliseconds. */
  requestTimeoutMs: 20_000,
};

export default SITE_CONFIG;
