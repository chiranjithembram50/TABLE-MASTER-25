# TABLE MASTER 25 — Password Reset, Friend System & Friend Challenge Report

**Branch:** `arena/dbf0ce98-table-master-25`
**Commits this round:** `d49d1ad` (web reset + validation) → `fae3822` (friend system) → `cc6ba06` (compile fix) → **`1ba0f4c`** (this report, HEAD)
**`main`:** still `27265cc` — **0 commits added, not merged, not touched.**
**Migrations applied to the live project `rezwxgyjnpwvcpredsfj`:** `010_friend_system_and_challenges`, `011_expired_invitation_response`
**CI on HEAD:** Android run `47576277723` ✅ · Website run `47576277858` ✅  (the code itself was first green on `cc6ba06`: Android `47575856237`, Website `47575856278`)

---

## 1. Part 1 — why RESET PASSWORD did nothing

### Root cause

`render()` in `web/assets/js/site.js` appended two **sibling** nodes:

```
buildFields(view)   ->  <form class="form" onsubmit=…>   … two password inputs …  </form>
buildActions(view)  ->  <div class="actions"> <button type="submit">RESET PASSWORD</button> </div>
```

The `.actions` row was never inside the `<form>`. In HTML a `type="submit"` button submits the form
it is **associated with**, and association comes only from being a descendant of the form or from a
`form="…"` attribute. This button had neither, so a real click:

* fired **no** `submit` event,
* ran **no** handler,
* sent **no** `PUT /auth/v1/user`,
* and produced **no** error — the page simply sat there.

Everything downstream was already correct: the recovery session was read, `updatePassword()` sent
`PUT /auth/v1/user` with `Authorization: Bearer <recovery token>` plus `apikey`, an in-flight guard
blocked double submits, the session was cleared only after Supabase confirmed, and 401/403 mapped to
the "your link expired" page. None of it was ever reached from a click.

**Why 287 green tests missed it:** the test harness dispatched `submit` on the form object directly
— an event no browser ever produced. The stub also had no `click()` semantics at all, so nothing
modelled the button-to-form relationship.

I also confirmed this was not a stale deployment: the live origin
`https://table-master-25-auth.pages.dev/assets/js/site.js` was serving exactly this code.

### Fix

* The form now carries `id="tm25-auth-form"` (`FORM_ID`) and every submit button carries
  `form="tm25-auth-form"`, so clicks **and the Enter key** reach the existing handler. The DOM order
  and the styling are untouched — `.actions` is still where it was.
  This also repaired the pending-verification page's `REQUEST A NEW EMAIL` buttons, which were dead
  in exactly the same way.
* `web/tests/dom-stub.mjs` now behaves like a browser: parent links, `removeAttribute`, a `disabled`
  property that reflects to the attribute, and `click()` which resolves a submit button's associated
  form and does nothing when there is none. `web/tests/dom-interact.mjs` clicks the real button
  instead of dispatching `submit`.
* A regression test asserts the association itself
  (`site-render.test.mjs → the reset button is a submit button that is actually bound to the form`).

### Proof the guard works

Removing the `form` attribute again makes **6 tests fail** and the harness report:

```
associated: False   clicks: [{clicked: true, submitted: false, reason: 'no-associated-form'}]   PUTs: 0
```

With the fix, one click on the button produces exactly one request:

```
clicks: [{clicked: true, submitted: true, reason: 'submitted'}, {clicked: false, reason: 'disabled'}]
fetch:  PUT https://rezwxgyjnpwvcpredsfj.supabase.co/auth/v1/user   body {"password":"…"}
        Authorization: Bearer <recovery token>
```

The second click is refused by the in-flight guard, so a double tap cannot send two requests.

### Button states and failure handling

`RESET PASSWORD` → `RESETTING PASSWORD...` → `PASSWORD RESET SUCCESSFUL`.
The form now **stays on screen** while the request runs (marked `aria-busy`) instead of being swapped
for a busy page, so a slow network can no longer look like a dead button. On failure the real server
message is shown inline (for example `Password is too weak`), the recovery session is **kept** so the
player can correct the password, and no success page is rendered. A server-side expired session
(401/403/`session_expired`) still routes to the "request a new link" page.

---

## 2. Part 2 — live "passwords do not match" validation

Validation runs on every keystroke of both fields and once more on submit:

| Situation | What the player sees | Can it reach Supabase? |
|---|---|---|
| Confirm differs | red border on the confirm field + `Passwords do not match.` | **No** — button disabled, click refused |
| Both match, all rules met | green borders + `Passwords match` | Yes |
| Match but too short | `Password must be at least 6 characters (currently 3).` and **no** green line | **No** |
| Untouched form | button disabled with the reason in `title`/`aria-disabled` | **No** |

The green state is gated on the **whole form** being valid, so a pair that matches but is too short
never looks accepted. The reason a disabled button is dead is exposed
(`Both passwords must match and meet the requirements first.`) instead of the button silently doing
nothing — that silent-dead-button behaviour is what made Part 1 so hard to diagnose.

Fields stay masked by default with the existing SHOW/HIDE toggles, the existing length rules are
unchanged, and the password is never logged, echoed into the DOM after submit, or persisted: the
request body is `{"password":"…"}` and nothing else, and error text is redacted before display.

---

## 3. Parts 3–6 — what was actually broken in the friend system

I queried the live database before writing any code. Every layer was broken, and none of it was a UI
problem:

| # | Finding (verified live) | Consequence |
|---|---|---|
| 1 | `public.friends` and `public.friend_requests` were `anon=Dxtm \| authenticated=Dxtm`. In a PostgreSQL ACL `r/w/a/d` are SELECT/UPDATE/INSERT/DELETE — `Dxtm` is only TRUNCATE + REFERENCES + TRIGGER. | **Every** client read and write on both tables failed with `permission denied for table`. Sending or listing a friend request could never have worked. |
| 2 | The app searched `/users?or=(player_code.ilike.*X*,email.ilike.*X*)`, and `public.users` is `authenticated=m` (MAINTAIN only, no SELECT). | The search always 403'd. Its `email.ilike` predicate would also have **leaked email addresses** had the grant existed. |
| 3 | `public.friends` had SELECT and DELETE policies but **no INSERT policy**, and no accept/reject function existed anywhere (`pg_proc` had only `get_friends_leaderboard`). | A friendship could not be created even with grants. |
| 4 | `friend_requests` has `UNIQUE(sender_id, receiver_id)` (confirmed live) and rows are never deleted. | After one REJECTED row, asking again was **impossible forever**. |
| 5 | Migration 002 published `friend_requests` to `supabase_realtime`; migration 004 deliberately dropped it again to save Free Plan quota. | No friend event could ever reach another phone — hence "needs a refresh/restart". |
| 6 | No `game_invitations` table, no function, no client call; nothing in `pg_proc` matched `invit%`/`challenge%`. | The friend challenge did not exist at any layer. |

### Migration 010 — `friend_system_and_challenges` (applied)

* **Grants:** `SELECT` only on `friends`, `friend_requests`, `game_invitations` to `authenticated`;
  `REVOKE ALL … FROM anon`. **All writes go through `SECURITY DEFINER` functions**, so no client can
  insert or update a friendship, a request or an invitation directly.
* **`public.users` was deliberately left unreadable.** No grant, no new policy. It is read only
  inside definer functions that return `player_code` and nothing else. No function returns `email`
  or `role`. The migration's own self-check **fails and rolls back** if `authenticated` ever gains
  SELECT on `users`.
* **New table `public.game_invitations`:** RLS on, `CHECK` on mode/speed/status, `sender_id <>
  receiver_id`, partial unique index `uq_one_pending_invitation_per_pair` (two competing taps cannot
  create two invitations), `room_id`/`match_id` filled in when the challenge becomes a match, and a
  3-minute `expires_at` with **lazy expiry** inside `list_game_invitations()` /
  `respond_to_game_invitation()` so nothing stays PENDING forever and no cron job is needed.
* **New functions:** `find_player_by_code`, `send_friend_request`, `respond_to_friend_request`,
  `list_friends`, `list_friend_requests`, `send_game_invitation`, `respond_to_game_invitation`,
  `cancel_game_invitation`, `list_game_invitations`, `invitation_expiry_seconds` — all
  `SECURITY DEFINER`, `EXECUTE` granted to `authenticated` only, revoked from `PUBLIC` and `anon`,
  and rate-limited through the existing `enforce_rate_limit`.
* **Realtime:** `friend_requests` (re-added), `friends` and `game_invitations` are in the
  publication with `REPLICA IDENTITY FULL`, without which a `receiver_id=eq.X` filter silently drops
  UPDATE and DELETE events — the same defect migration 009 fixed for the room tables. The quota
  concern behind migration 004 is respected: these tables change only when a player acts, unlike
  `multiplayer_players`, which is already published and takes a heartbeat per player every ~10 s.
* **RLS untouched:** every existing policy stays; the only new one is the invitation SELECT policy
  (`auth.uid() = sender_id OR auth.uid() = receiver_id`). No `INSERT`/`UPDATE` policy was added
  anywhere, and RLS was never disabled.

### Migration 011 — `expired_invitation_response` (applied)

Found by the live tests after 010 landed: `respond_to_game_invitation` handled **every** non-PENDING
status with the "already answered" branch, which also swallowed `EXPIRED`. A player tapping ACCEPT on
a stale card got a silent, success-looking response with `room_id = null`. EXPIRED is now checked
first and raises `That invitation has expired. Ask your friend to send a new one.` The idempotency
branch for ACCEPTED/REJECTED/CANCELLED is unchanged. 010 was left as applied — history is not
rewritten; a fresh database runs 010 then 011 and gets the same end state.

### Part 3 — Find Friend by Player ID

`find_player_by_code(text)` is now the only lookup path. It accepts `TM25-752C4B` or `752C4B`,
case-insensitively and trimmed, is rate-limited to 30/min per player so Player IDs cannot be
brute-forced, and returns display name, Player ID, avatar/robot skin, level and XP — plus a
`relationship` of `NONE / SELF / ALREADY_FRIENDS / REQUEST_SENT / REQUEST_RECEIVED / REJECTED` so the
UI can block the right case instead of guessing. An unknown ID returns `found:false`
(→ `PLAYER NOT FOUND`), never an error and never a partial match. A self request is refused
server-side as well as in the UI.

### Part 4 — friend requests

`send_friend_request` reports `SENT`, `ALREADY_PENDING`, `ALREADY_FRIENDS` or `THEY_ALREADY_ASKED`
(no crossed pair), and **resets a REJECTED row back to PENDING** — which is what makes asking again
possible under the unique constraint. `respond_to_friend_request` locks the row `FOR UPDATE`, allows
only the receiver to answer, and on accept writes **both directions** of the friendship in one
transaction, so the two friends lists can never disagree. A repeat call returns the stored outcome
(`already_responded: true`) and cannot create extra rows. `list_friend_requests('OUTGOING')` is how
the sender learns `ACCEPTED`/`REJECTED` from Supabase rather than from a guess.

### Part 5 — friend challenge

`send_game_invitation` requires an existing friendship, validates mode and speed, expires stale rows
lazily, refuses duplicates and reports `THEY_ALREADY_CHALLENGED` instead of crossing invitations, and
returns `GAME REQUEST SENT - WAITING FOR OPPONENT` with the expiry. The receiver can `ACCEPT` or
`REJECT`; the sender can `CANCEL` while it is PENDING (and nobody else can). Receiving an invitation
**never starts a game** — only ACCEPT does, and only the server creates the match.

### Part 6 — one shared match, one simultaneous start

Accepting **reuses migration 008 instead of duplicating it**: one `create_private_room('FRIEND_1V1',
mode, speed)`, both players seated, then the existing host-only, idempotent `start_match()`. So a
challenge produces exactly what a host pressing START produces — one match row, one server-issued
`starts_at`, one 20-question set, guarded by `uq_one_active_match_per_room`. The invitation row is
locked `FOR UPDATE` and re-checked, friendship eligibility is re-validated **at accept time**, and the
room/match ids are stored on the invitation so a reopen or a backgrounded app can restore the game.
A duplicate accept returns the same room and match and creates nothing. Neither player presses Start
again: the accepting phone gets the room state in the same response and both phones navigate to the
same screen with the same countdown.

---

## 4. Tests actually run

### Live database tests — `supabase/tests/friend_system.sql`: **53/53 PASS**, self-cleaning

Executed against the live project through the Supabase connector. They impersonate **three real
signed-up accounts** (`TM25-752C4B` hembramchiranjit0, `TM25-C1A06B` chiranjithembram65,
`TM25-A79969` bhaganhembram98) by setting `request.jwt.claims` and `role = authenticated` exactly as
PostgREST does for a logged-in phone, so grants, RLS and `auth.uid()` are exercised for real. Nothing
is mocked. Highlights:

* **T1–T8 search:** full/short/padded/lower-case IDs, `found=false` for an unknown ID, `SELF` for
  your own, empty search refused, `anon` refused, and — the privacy proof — `public.users` still
  returns `permission denied` to a signed-in client, while no search or friends payload contains an
  `email` key or an `@`.
* **T9–T26 requests:** self and unknown-player refused; `SENT` creates a real row with both ids;
  duplicates report `ALREADY_PENDING` with the row count still 1; a reverse request reports
  `THEY_ALREADY_ASKED` without crossing; a third player cannot answer; rejecting creates **no**
  friendship; asking again after rejection works and reuses the row; accepting writes **both**
  directions; both friends lists then show the other player's name and Player ID; a duplicate accept
  adds nothing; a direct `INSERT INTO friends` is refused.
* **T27–T37 challenge:** a non-friend cannot be challenged; `SENT` carries the 3-minute expiry and
  `GAME REQUEST SENT - WAITING FOR OPPONENT`; duplicates are reported, not duplicated; the receiver
  sees `INCOMING` with the challenger's name, Player ID and game type while the sender sees
  `OUTGOING`; only the invited player can answer; only the sender can cancel; rejecting creates **no
  room and no match** and the sender then sees `REJECTED`.
* **T38–T48 the shared match:** accepting creates exactly one new room and one match; both players
  are seated and `CONNECTED`; the match has exactly one contiguous 20-question set; the *other*
  player, fetching independently, sees the **same** `match_id`, the **same** `starts_at`, `COUNTDOWN`
  and 2 players; the stored `starts_at` equals what both were told and is in the future; the
  invitation records the room and match; a duplicate accept returns the same match and creates
  nothing; exactly one `ACTIVE` match exists for the room; the accepter became host; and **no**
  reward claim, XP or coins were granted by starting.
* **T49–T51 platform:** an expired invitation is `EXPIRED` and accepting it raises (migration 011);
  all three tables are in `supabase_realtime` with `REPLICA IDENTITY FULL`; RLS is still on for all
  three and **no** new INSERT policy exists, with `authenticated` holding no INSERT grant.
* **T52 cleanup:** every row the suite created is deleted and the tables are back to the 0 rows they
  had before, including the room, match, players and questions.

The suite found two real defects, both fixed: the EXPIRED branch (migration 011) and, in the first
attempt at migration 010, a self-check that compared signatures built with
`pg_get_function_identity_arguments` — which includes parameter **names** — so it reported every
function as missing and rolled the migration back. It now uses `to_regprocedure`. The same review
also replaced every bare `RECORD` lookup with scalar variables: a `RECORD` that a `SELECT INTO`
never filled raises `record … is not assigned yet` on first field access, which would have broken
the common first-time path (no existing request row, no profile row).

### Website — **291/291 pass, 55 suites**; static gate **9/9**

`node --test "web/tests/**/*.test.mjs"`. 4 tests were added and 3 existing tests were **corrected**,
because they had pinned the broken behaviour: they asserted the button was enabled on an untouched
form and that all three taps of a triple submit reached the handler. The triple-submit test now
asserts something stronger — the first tap submits, taps 2 and 3 are refused as `disabled`.

### Android — CI green, **15 suites / 178 test methods** (19 new in `FriendSystemTest.kt`)

`FriendSystemTest.kt` decodes the **real migration-010 payloads** copied from the live run (search hit
and miss, every `send_friend_request` outcome, incoming/outgoing requests, the friends list, the
accepted-challenge room state, a duplicate accept, a rejection, an expiry, an invitation row) and
asserts the Realtime join message really carries **6 filters** — both user columns of all three
tables — with the access token and the right topic. It also pins that the client never queries
`email.ilike` or `/users?`, that the 15-second friend-request cache is gone, that all nine RPC names
are used, that migration 010 grants SELECT only and asserts `users` stayed unreadable, and that
neither `MainActivity` nor the friends screen calls `startMatch(` — starting is the server's job when
a challenge is accepted.

CI history for this round: `fae3822` Android ❌ (`callRpc` is reified; chaining `.onSuccess {}`
stopped the expected type from propagating, so two calls could not infer `T`) → `cc6ba06` Android ✅
run `47575856237`, Website ✅ run `47575856278`.

---

## 5. Two-device testing — NOT performed

**No two-phone test was run, and I am not claiming one.** There is no JDK, Android SDK, Gradle or
emulator in this sandbox, so the Kotlin changes are verified by CI compilation plus unit tests only,
and I have no way to drive two physical devices, two real radio connections or two real Supabase
Realtime websockets.

What **was** verified for real:

* the live database, through real signed-up accounts and real RLS/grants (53 tests);
* the website in a DOM that now models real click, form-association and disabled semantics (291 tests);
* the Android client against the real server payloads, and its compilation, in CI.

What was **never** executed and must not be assumed:

* two phones accepting a challenge simultaneously over mobile data or Wi-Fi;
* a real Realtime frame actually arriving over a websocket (the SQL suite runs inside one
  transaction, where `NOW()` is frozen and no event is delivered — the publication, filters and
  `REPLICA IDENTITY FULL` are verified, the delivery is not);
* radio loss, backgrounding, process death, real latency, out-of-order or duplicated Realtime events;
* a real password-reset email being delivered and clicked on a phone (the `PUT /auth/v1/user` call,
  its headers and body are verified; SMTP delivery is not);
* the invitation banner appearing while another screen is in the foreground on a device.

The client is written to survive those cases — a Realtime frame is treated as a **hint** that
triggers an authoritative re-read, `list_game_invitations()` is re-called on resume and on every
event, and the accept path is idempotent server-side — but that is design plus tests, not an observed
two-device result.

---

## 6. Is a new APK required?

**Yes.** The friend system's client half is entirely new (RPC calls, the social Realtime channel, the
Friends screen, the invitation banner), so **both phones must install the new APK**; an old build will
still fail, because it queries tables it has no privilege on.

* Artifact **`15956655220`** — `TABLE-MASTER-25-Debug-APK`, 38,641,210 bytes, built by CI run
  `47576277723` from HEAD `1ba0f4c`. (The identical code one commit earlier produced artifact
  `15956575214`; only this report was added in between.)
* It is a **debug** APK: there are no signing secrets in this repository, so no signed release build
  exists.
* The website deploys separately through Cloudflare Pages (output directory `web`, production branch
  `arena/dbf0ce98-table-master-25`). Pushing does not guarantee a redeploy and no deploy can be
  triggered from this sandbox, so after the next Pages deployment the live
  `https://table-master-25-auth.pages.dev` should be re-checked for the `form="tm25-auth-form"`
  attribute on the reset button.

---

## 7. Files changed

| Area | Files |
|---|---|
| Web reset + validation | `web/assets/js/site.js`, `web/assets/css/styles.css` |
| Web test fidelity | `web/tests/dom-stub.mjs`, `web/tests/dom-interact.mjs`, `web/tests/reset-form.test.mjs`, `web/tests/site-render.test.mjs`, `web/README.md` |
| Database | `supabase/migrations/010_friend_system_and_challenges.sql`, `supabase/migrations/011_expired_invitation_response.sql`, `supabase/tests/friend_system.sql` |
| Android data layer | `data/remote/SupabaseClient.kt`, `SupabaseModels.kt`, `GameBackendPort.kt`, `MultiplayerSync.kt` |
| Android UI | `ui/screens/MultiplayerAndFriendsScreens.kt`, `MainActivity.kt` |
| Android tests | `app/src/test/java/com/tablemaster25/app/FriendSystemTest.kt` |

Nothing else was touched: the theme, colours, dashboard, game screens, navigation, single-player game
logic, XP, coins, achievements, profiles, scoring and the migration-008 match engine are unchanged.
`generate_match_questions`, `submit_match_answer` and `join_or_create_quick_match` were not modified.
