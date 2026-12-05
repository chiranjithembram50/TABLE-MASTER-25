/**
 * TABLE MASTER 25 — Account Verification website
 * PUBLIC CONFIGURATION  ← the only file you need to edit before deploying.
 *
 * CONFIGURED for the existing TABLE-MASTER-25 Supabase project:
 *   • Project URL   → https://rezwxgyjnpwvcpredsfj.supabase.co  (region ap-northeast-1)
 *   • Public key    → the project's *publishable* API key
 *
 * Both values were read from Supabase Dashboard → Project Settings → API Keys
 * (Project URL, and "Publishable key"). They are PUBLIC by design: Supabase
 * publishable/anon keys are meant to be embedded in browser code, and every
 * privileged operation stays behind Row Level Security plus the
 * `is_current_user_admin()` function in supabase/migrations.
 *
 * SECURITY — what must NEVER appear in this file or anywhere in web/:
 *   ✗ the secret key (`sb_secret_...`) or the legacy `service_role` JWT
 *   ✗ the database password or connection string
 *   ✗ SMTP credentials, Google/Facebook client secrets, or any access token
 * `web/scripts/check-site.mjs` fails CI if any of those are committed, and the
 * website itself refuses to start if it is handed a privileged key.
 *
 * ROTATING THE KEY: Dashboard → Project Settings → API Keys → create a new
 * publishable key, paste it below, redeploy, then delete the old one. The
 * website keeps working with either the publishable key or the legacy anon key.
 *
 * To (re)generate this file from environment variables instead of editing it:
 *   node web/scripts/write-config.mjs "$SUPABASE_URL" "$SUPABASE_PUBLIC_KEY"
 * To verify the values against the live project (read-only, no emails sent):
 *   node web/scripts/check-live-config.mjs
 */

export const SITE_CONFIG = {
  /** Existing Supabase project URL: https://<project-ref>.supabase.co */
  supabaseUrl: 'https://rezwxgyjnpwvcpredsfj.supabase.co',

  /**
   * PUBLIC key for that project. Supabase calls this the "publishable key"; the
   * legacy equivalent is the anon JWT (which starts with "eyJ"). Either is
   * accepted by the website — a secret/service_role key is rejected at runtime.
   */
  supabaseAnonKey: 'sb_publishable_L2TWD8Z1YuVatUWLwBK0Kw_k8KQOlfR',

  /** Branding (must match the Android app). */
  appName: 'TABLE MASTER 25',
  pageTitle: 'Account Verification',

  /**
   * Minimum password length. Matches this project's Supabase setting
   * (Authentication → Policies → Minimum password length = 6) and the Android
   * app's AuthValidator.MIN_PASSWORD_LENGTH.
   */
  minPasswordLength: 6,

  /** Deep link back into the Android app. Never carries tokens. */
  appScheme: 'tablemaster25',
  appHost: 'auth-callback',

  /**
   * Client-side anti-spam limits for "resend email" actions. Supabase also limits
   * email sends server-side (this project: 30 emails per hour), so these values
   * only improve the player experience.
   */
  resendCooldownMs: 60_000,
  resendHourlyLimit: 5,

  /** Request timeout for Supabase calls, in milliseconds. */
  requestTimeoutMs: 20_000,
};

export default SITE_CONFIG;
