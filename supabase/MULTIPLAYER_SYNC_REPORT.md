# Real-Time Multiplayer Synchronisation — Fix Report

**Task:** host starts the match ⇒ *both* phones automatically start the *same* match together, with
room game-mode selection, a shared balloon-speed setting, and correct offline / forfeit handling.

**Branch:** `arena/dbf0ce98-table-master-25`
**Commits:** `2d198e8` (the fix), `ed4ce55` (two test assertions CI caught), `eff6a77` (this report)
**Migrations applied to the live project `rezwxgyjnpwvcpredsfj`:** 008 and 009
**`main`:** untouched — still `27265cc`, 0 commits added, no merge, no pull request.

> **Read this first — what was and was not verified.**
> Everything below marked **AUTOMATED** really ran, and its output is quoted. Nothing was tested on
> two physical Android phones: this environment has no JDK, no Android SDK, no Gradle and no
> emulator, so no app was ever installed or run. Kotlin changes are verified by CI only
> (compile + 159 JVM unit tests + a built APK). The acceptance condition — two real devices in one
> room — is **NOT yet confirmed** and needs the 15-minute device pass in §13.

---

## 1. Exact root cause

The other phone stayed on the waiting screen because **nothing in the system could ever tell it a
match had started**. Five separate defects, each confirmed in source and against the live database:

1. **There was no start-match operation at all.** `GameBackendPort` and `SupabaseClient` had
   `createPrivateRoom`, `joinRoomByCode`, `leaveRoom`, `fetchMatchQuestions`, `submitMatchAnswer`,
   `finalizeMatch` — and no start. `pg_proc` on the live project had no `start_match` function. The
   lobby text said *"Match starts automatically once another real player joins!"*, so the host's
   "start" was never a real operation.
2. **The match was created by the joiner, as a side effect of joining.** Live `join_room_by_code`
   (2129 chars of SQL) contained `creates_match=true, gen_questions=true`. When a join filled the
   room, that caller — and only that caller — received the new `match_id` in its HTTP response.
   `create_private_room` always returned `match_id: NULL`.
3. **The client never re-read room state.** `OnlineCompetitionScreen` gated the game screen on
   `activeRoom.matchId != null && matchQuestions.isNotEmpty()`, where `activeRoom` was a `remember`ed
   `QuickMatchResponse` written once, at join. Its poll loop refreshed only `fetchRoomPlayers`. So
   the host's snapshot stayed `match_id = null` forever and the branch could never become true.
4. **Realtime could not have delivered the start even if it had been subscribed.** The websocket
   joined exactly one topic — `realtime:public:multiplayer_players:room_id=eq.<id>`. Starting a match
   writes `multiplayer_rooms` and inserts `multiplayer_matches`. Worse, `authenticated` had **no
   SELECT** on either table (`anon=Dxtm | authenticated=Dxtm`), and the `multiplayer_matches` policy
   read `WHERE mp.room_id = mp.room_id` — a self-comparison. Supabase Realtime authorises each
   change against RLS, so those events were filtered out server-side regardless of subscription.
5. **No schema for the requested features, and no presence or forfeit logic.** There was no
   `game_mode`, no `balloon_speed`, no shared `starts_at`; `COUNTDOWN` existed but was never used;
   `leave_or_disconnect_room` **deleted** the player row; `finalize_match` had no forfeit path.

### Live evidence from the reported room

Room **`F02E1B`** (QUICK_1V1, created 17:31:02, match started 17:31:15):

| player | answers submitted | outcome |
|---|---|---|
| `rskydubai` (joined by code) | **20 / 20**, 17:31:31 → 17:32:34 | recorded winner, `rewards_distributed = true` |
| `chiranjithembram65` (host) | **0** | `multiplayer_players` row **no longer exists** |

The joiner's client got the `match_id` from its own join response and played; the host never did,
and when the host's screen went away its player row was deleted — so the forfeit was never recorded
anywhere. Rooms `67D60E` and `62C1C6` show the other half of the failure: 2 connected players, a
started match, 20 generated questions, and **zero answers from either device**.

No room in the project had two ACTIVE matches, which is what made the new unique index safe to add.

---

## 2. Files changed

| file | change |
|---|---|
| `supabase/migrations/008_server_authoritative_match_start.sql` | **new**, 884 lines — applied live |
| `supabase/migrations/009_realtime_replica_identity.sql` | **new**, 63 lines — applied live |
| `supabase/tests/match_start_sync.sql` | **new**, 23 live-database assertions |
| `app/.../data/remote/MultiplayerSync.kt` | **new**, 361 lines — pure sync logic (modes, speeds, presence, countdown, Realtime protocol) |
| `app/.../data/remote/SupabaseClient.kt` | 5 new RPCs, `roomState` StateFlow, 3-table subscription, presence heartbeat, reconnect/resume refresh, full teardown |
| `app/.../data/remote/GameBackendPort.kt` | contract for the above |
| `app/.../data/remote/SupabaseModels.kt` | `RoomStateDto`, `RoomStatePlayerDto`, extended `QuickMatchResponse` / `FinalizeMatchResponse` / `RoomPlayerDto` |
| `app/.../ui/screens/MultiplayerAndFriendsScreens.kt` | host START button, shared countdown, mode picker, speed slider, offline/forfeit UI, both game modes in the runner |
| `app/src/test/.../MultiplayerStartSyncTest.kt` | **new**, 27 unit tests |
| `README.md`, `supabase/SETUP.md` | migration list + why 008/009 exist |

**Deliberately not touched:** `GameModesPart1.kt` (single-player Balloon Pop keeps its exact
`0.012f` drift, scoring, combo, collision and appearance), `generate_match_questions`,
`submit_match_answer`, `join_or_create_quick_match`, XP / coins / diamonds / achievements /
profiles, navigation, theme and every other screen. `AiPracticeBattleRunner` is unchanged and still
clearly labelled as an AI bot — no simulated opponent was added anywhere.

---

## 3. Database migrations added

### 008 — `server_authoritative_match_start` (applied)

* `multiplayer_rooms`: `game_mode` (`ONLY_TABLE` | `BALLOON_POPUP`, default `ONLY_TABLE`, CHECK),
  `balloon_speed` (1–5, default 3, CHECK), `starts_at`.
* `multiplayer_players`: `player_state` (`CONNECTED` | `DISCONNECTED` | `OFFLINE` | `LEFT`) +
  `state_changed_at`.
* `multiplayer_matches`: `result_reason` (`SCORE` | `FORFEIT` | `NO_WINNER`) + partial unique index
  `uq_one_active_match_per_room (room_id) WHERE status = 'ACTIVE'` + 2 lookup indexes.
* `GRANT SELECT` on rooms and matches to `authenticated` (**`anon` unchanged — still no SELECT**);
  the matches policy now correlates properly and the rooms policy is narrowed to participants.
* `room_offline_grace_seconds()` = **45**.
* New / rewritten RPCs: `get_room_state`, `set_room_game_mode`, `start_match`, `heartbeat_room`,
  `mark_room_disconnected`, `leave_or_disconnect_room`, `create_private_room`, `join_room_by_code`,
  `finalize_match`.
* `start_match` is host-only, takes `SELECT … FOR UPDATE` on the room row, requires ≥ 2 players in
  `CONNECTED`/`DISCONNECTED`, and is **idempotent**: an already-started room returns the existing
  match and the existing `starts_at` without regenerating questions or resetting scores. New matches
  keep `time_limit_seconds = 180` and `total_questions = 20`.
* The migration ends with a `DO $$` self-check that raises unless all six functions, the new
  columns and both grants exist — so a silent partial apply is impossible.

### 009 — `realtime_replica_identity` (applied)

`REPLICA IDENTITY FULL` on `multiplayer_rooms`, `multiplayer_players`, `multiplayer_matches`.
PostgreSQL only puts REPLICA IDENTITY columns in the *old* record of an UPDATE/DELETE, so with the
default (primary key) identity a `room_id=eq.<room>` filter **cannot match a DELETE** and the event
is dropped before it reaches a phone. Leaving a lobby deletes the player row, so without this the
opponent was never told. `match_questions` is deliberately left at the default: answer keys must not
be written to the WAL or streamed to any client.

Both were applied with the Supabase connector's `create_migration` (which rolls back on any
failure), and the applied state was then verified by query:

```
room_tables_replica_full = 3
replica_identities = match_questions=d, match_results=d,
                     multiplayer_matches=f, multiplayer_players=f, multiplayer_rooms=f
published_room_tables = 3      questions_published = 0
recent_rooms = 8   total_players = 9   win_claims = 1     ← identical to the pre-test baseline
```

---

## 4. Realtime sync implementation

* **Subscription** (`RealtimeProtocol.joinMessage`) now covers all three tables, each with
  `room_id=eq.<this room>`:
  `multiplayer_rooms`, `multiplayer_players`, `multiplayer_matches`. A unit test pins the exact
  frame, so a regression to the players-only subscription fails CI.
* **Authority moved out of the screen.** `SupabaseClient` exposes `roomState: StateFlow<RoomStateDto?>`
  fed only by server responses (`get_room_state`, `start_match`, `set_room_game_mode`,
  `heartbeat_room`). `OnlineCompetitionScreen` remembers **only the room id**.
* **Refresh triggers** — the snapshot is re-read on: room create/join, every relevant Realtime
  change, websocket reconnect (events published while the socket was down are lost), `ON_RESUME`,
  every 10 s presence heartbeat (whose response *is* the snapshot), and a 5 s poll whenever the
  socket is not connected.
* **Delayed / duplicate events** are harmless by construction: the screen renders whatever the
  server row says, and concurrent refreshes are conflated into one in-flight request. An older
  snapshot cannot move a room backwards (`ACTIVE` is never overwritten by `COUNTDOWN`).
* **Event filtering:** a change is acted on only if it parses as a row change, concerns one of the
  three tables, and belongs to this room (`room_id`, or a match id this room is known to own).
* **Cleanup is guaranteed:** `disconnectRealtime()` cancels the socket, the reconnect job, the
  presence heartbeat and the pending refresh, clears `roomState` and the known-match set, and tells
  the server `mark_room_disconnected`. The screen also calls it from `DisposableEffect.onDispose`,
  so navigating away cannot leave a subscription behind.
* **Countdown** comes from `starts_at` and `server_now`, returned in the *same* response, so their
  difference is a pure duration. Elapsed time is measured with `System.nanoTime()`, never
  `System.currentTimeMillis()`, so a wrong device clock or a resync cannot restart or skip it. A
  phone that opens the room after `starts_at` sees a delay of 0 and goes straight in.

---

## 5. Offline / disconnect / forfeit handling

* `heartbeat_room` every 10 s. A player whose heartbeat is stale becomes `DISCONNECTED` — **not**
  `OFFLINE` — so one delayed event or a brief blip never ends a match.
* Only on a *later* heartbeat, once `room_offline_grace_seconds()` (45 s) has elapsed, is the player
  promoted to `OFFLINE`. Verified live in both directions (T13 → T14).
* Reconnecting inside the grace period restores `CONNECTED` and **keeps score, correct count and
  question index** (T15: 42 pts / 4 correct / question 7 survived).
* Explicit exit ⇒ `player_state = LEFT` and the row is **kept** once a match exists (T16), so the
  result can be attributed. Only never-started lobbies still delete the row.
* The connected player sees, from the server's roster: `OPPONENT LEFT THE MATCH…`,
  `OPPONENT OFFLINE…`, or `…lost connection. Waiting for them to return…` with the remaining grace
  seconds, plus a **FINISH & WIN BY FORFEIT** button that appears only when every opponent is
  confirmed gone. While anyone is still connected the match simply carries on — a forfeit is never
  offered against a live opponent.
* `finalize_match` writes the result centrally: `FORFEIT` when exactly one player remains and someone
  is `LEFT`/`OFFLINE`; `NO_WINNER` (no winner, no rewards) when nobody remains; the unchanged `SCORE`
  path otherwise. A repeat call returns the **stored** result with `already_final = true` and pays
  nothing again. Two winners are impossible: one row, one winner column, one partial unique index on
  ACTIVE matches, and rewards keyed by `match_win_<match_id>` (T17/T18/T19).
* The client adds its own `finalizeInFlight` guard so a double tap cannot even send a second request.

---

## 6. Room game-mode selection (Part 3)

Exactly two options are offered, and only two can be stored — the CHECK constraint and
`set_room_game_mode` reject anything else with *"Unknown game mode. Choose ONLY_TABLE or
BALLOON_POPUP."* (T3).

* **ONLY TABLE** — the existing table-question MCQ gameplay, no balloons.
* **BALLOON POP-UP** — the existing Balloon Pop-up section, played from the same server question list.

The choice is saved on the room row, returned to the joiner by `join_room_by_code`, included in every
`get_room_state` snapshot and pushed by Realtime, so both phones hold the same value (T4, T9). Once
the match has started the server refuses changes with *"The match has already started, so the game
mode and speed are locked."* and the UI replaces the picker with a read-only "locked" card (T11).

## 7. Balloon speed control (Part 4)

A **horizontal** Material3 `Slider`, `valueRange = 1f..5f`, `steps = 3` → five labelled positions
**VERY LOW / LOW / MEDIUM / HIGH / VERY HIGH**, default **MEDIUM**, with the selected level printed
as `Selected speed: MEDIUM` and all five labels shown under the track. It appears only when
BALLOON POP-UP is selected.

It genuinely controls movement: the level maps to a multiplier of the existing drift constant, and
the multiplayer balloon field spawns with `speed = speedLevel.baseSpeed() + (idx % 2) * 0.004f` —
the same formula and the same 45 ms tick, wrap point, circle size and colours as the single-player
game.

| level | multiplier | drift per tick |
|---|---|---|
| VERY LOW | 0.45 | 0.0054 |
| LOW | 0.70 | 0.0084 |
| **MEDIUM (default)** | **1.00** | **0.0120 — identical to today's game** |
| HIGH | 1.55 | 0.0186 |
| VERY HIGH | 2.30 | 0.0276 |

A unit test asserts all five drifts are distinct, ordered, and that MEDIUM is exactly `0.012f`, so
the default cannot silently change existing gameplay. Speed is stored on the room, synced before the
start, identical on both phones (T9 `speed_equal=true`) and locked afterwards (T11). Speed 6 is
rejected (T3). Balloon appearance, scoring and collision were not modified.

---

## 8. Android + website tests (AUTOMATED)

CI run **47553657371** (Android) and **47553657388** (Website), both `success` on `ed4ce55`:

```
UNIT TESTS total=159 passed=159 failed=0 skipped=0
  MultiplayerStartSyncTest=27/27        ← new
  AuthEmailVerificationFlowTest=25/25   SupabaseEndpointsTest=23/23
  AuthSignUpFlowTest=18/18              OAuthSignInFlowTest=16/16
  AuthValidationAndErrorMappingTest=15/15  RegistrationValidationTest=9/9
  AdminAccessControlAndUsageTrackerTest=10/10  BackendScalabilityLoadTest=3/3
  MathEngineTest=4/4  SpacedRepetitionAndSmartLearningTest=3/3
  SpokenNumberParserAndUnlockSafetyTest=3/3  AdminSecurityAndTelemetryTest=2/2
  SupabaseClientTest=1/1
✓ Validate Debug APK   ✓ Upload Debug APK Artifact
```

The 27 new tests cover: the two modes only; five ordered speed levels with MEDIUM = `0.012f`;
countdown derived from server timestamps (proved with timestamps a decade out, so a device clock
cannot matter); 3-2-1-START rendering; a start already in the past ⇒ straight in; unparseable
timestamps ⇒ no fake start; the exact Realtime join frame (all three tables, all filtered);
non-change frames ignored; another room's changes dropped; DELETE attribution; presence mapping with
a pre-008 fallback; DISCONNECTED never meaning offline; opponent banners; no email field on any
roster DTO; deserialisation of the real `get_room_state` payload; the game screen opening only when
the server says so; plus source-level pins on the client, port, screen, untouched single-player
balloon game and both migrations.

The first CI run on `2d198e8` failed 2 of these — both were wrong expectations in my own new tests,
not product defects: a sample Realtime frame in the test had one `}` too many (so `parseChange`
correctly returned null), and I had asserted that a MIXED roster offers a forfeit when it must not.
Fixed in `ed4ce55`; the production change there was only the MIXED banner wording, which no longer
promises a forfeit it will not grant.

Website: 287 browser tests across 55 suites, unchanged and green — this task did not touch `web/`.

## 9. Database + security tests (AUTOMATED, run against the live project)

`supabase/tests/match_start_sync.sql` — 23 assertions, run as the table owner, impersonating three
**real** accounts via `request.jwt.claims` and switching to `authenticated` / `anon` for the
privilege checks. No simulated players.

Executed live in two calls after both migrations were applied:

* **T1–T21 and T23 as one script — all PASS.** Verbatim results include:
  `T1 game_mode=BALLOON_POPUP speed=1 match_id=null status=WAITING is_host=true` ·
  `T3 mode: Unknown game mode… | speed: Balloon speed must be between 1 (VERY LOW) and 5 (VERY HIGH)` ·
  `T6 Only the room host can start the match.` ·
  `T7 state: Not a member of this room | start: Not a member of this room` ·
  `T8 status=COUNTDOWN starts_at=2026-12-05T18:06:43.365Z server_now=2026-12-05T18:06:38.365Z questions=20` ·
  `T9 match_equal=true starts_at_equal=true mode_equal=true speed_equal=true roster_equal=true question_hash_equal=true is_self_differs_by_design=true` ·
  `T10 matches_in_room=1 questions=20 starts_at_unchanged=true` ·
  `T11 …game mode and speed are locked. | unchanged_rows=1` ·
  `T13 joiner_state_after_one_heartbeat=DISCONNECTED grace=45s` → `T14 joiner_state=OFFLINE` ·
  `T15 state=CONNECTED score=42 correct=4 question_index=7` ·
  `T17 winner_is_host=true reason=FORFEIT reward_claims=1 xp_granted=80` ·
  `T18 already_final=true same_winner=true reward_claims=1` ·
  `T19 reason=NO_WINNER winner=null` ·
  `T21 duplicate key value violates unique constraint "uq_one_active_match_per_room" | matches_in_room=1` ·
  `T23 test_rooms_left=0 test_players_left=0 reward_claims_left=0`.
* **T22 (added with migration 009) as a separate live query — PASS**, output quoted in §3.

Security results: a participant can read their own room and match (Realtime will therefore deliver
events); a **non-member reads 0 rows** of both; `anon` is denied `multiplayer_rooms` outright;
`match_questions` is not directly readable and is not in the Realtime publication, so
`correct_answer` never reaches a client — only `get_match_questions_safe`, which omits it. No email
address or account detail is present in any room payload, and no new grant was given on
`public.users`.

The suite is self-cleaning **and** self-restoring: it snapshots `user_profiles`, `user_statistics`
and `api_rate_limits` first and puts them back, and deletes every room, player, match, question and
reward claim it created. Confirmed afterwards — the project still has its original 8 rooms, 9 player
rows and 1 real `match_win_*` claim, so no real player's XP, coins, diamonds, level or multiplayer
stats were altered.

---

## 10. Is a new APK required?

**Yes.** The Kotlin client changed substantially (new RPC calls, a new subscription, a new screen
flow), so an APK built before this fix will still show the old behaviour even though the database is
already fixed. The old APK is also *incompatible in one direction*: it never calls `start_match`, so
on an old APK nothing would ever start a private room — both players must update.

Fresh CI artifact: **`TABLE-MASTER-25-Debug-APK`, id `15946194139`, 38,483,272 bytes**, from run
47554062791 on `eff6a77` (current HEAD). Install that build on **both** phones. The previous run
47553657371 on `ed4ce55` produced artifact `15946971321` with the same code plus this report. No
signed release APK was produced (no signing secrets configured), which is unchanged from before.

## 11. Git commit hash and working branch

* Branch: **`arena/dbf0ce98-table-master-25`** (branched from `27265cc` of `main`).
* **`2d198e8`** — `fix(multiplayer): server-authoritative match start, room game mode, balloon speed`
* **`ed4ce55`** — `test(multiplayer): fix the two failing start-sync assertions and the MIXED banner`
* **`eff6a77`** — `docs(multiplayer): report the root cause, test evidence and the remaining device pass` ← current HEAD
* All three pushed to `origin/arena/dbf0ce98-table-master-25`. Working tree clean.
* CI on HEAD: Android run **47554062791** `success` (159/159), Website run **47554062803** `success`.

## 12. Confirmation about `main`

`main` was **not** modified, not merged into, and no pull request was opened. Verified after the
push: `origin/main` is still `27265cc` ("Merge verified admin backend monitoring into main") and
`git rev-list --count 27265cc..origin/main` returns **0**. All work is on the arena branch only, as
instructed.

---

## 13. The 20 test scenarios — honest status

**Legend** — 🟢 AUTOMATED: really executed, output quoted above. 🔴 DEVICE: **not performed**; no
physical phone or emulator was available in this environment.

| # | scenario | how it was tested | status |
|---|---|---|---|
| 1 | Room create + join from two devices | Live DB: two real accounts, `create_private_room` then `join_room_by_code` (T1, T4). Not on phones. | 🟢 DB / 🔴 device |
| 2 | Both devices show the identical player list | T9 `roster_equal=true` (per-viewer `is_self` excluded by design) | 🟢 |
| 3 | Host presses START ⇒ both auto-open the same game | Server: T8 + T9 + T10. Client: `theGameScreenOpensOnlyWhenTheServerStartInstantHasPassed` + source pins. Not on phones. | 🟢 logic / 🔴 device |
| 4 | Same countdown on both | Unit: server-timestamp countdown, 3-2-1-START, wrong-clock proof. T8/T9 supply the shared `starts_at`. | 🟢 |
| 5 | Same start timestamp | T9 `starts_at_equal=true`; T10 `starts_at_unchanged=true` | 🟢 |
| 6 | Identical questions in the same order | T9 `question_hash_equal=true` (md5 over index+table+multiplier+options, ordered) | 🟢 |
| 7 | ONLY TABLE loads correctly on both | T2 default, T4 joiner sees it, T9 equal; runner branch pinned in source. Not on phones. | 🟢 DB / 🔴 device |
| 8 | BALLOON POP-UP loads correctly on both | T1, T4, T9; `MultiplayerBalloonField` branch pinned. Not on phones. | 🟢 DB / 🔴 device |
| 9 | VERY LOW / LOW / MEDIUM / HIGH / VERY HIGH honoured on both | T3 (1–5 accepted, 6 rejected), T9 `speed_equal=true`, unit: five distinct ordered drifts reaching the movement math. Visual speed on a phone not observed. | 🟢 values / 🔴 visual |
| 10 | Opponent explicitly leaves | T16 `player_state=LEFT`, row kept | 🟢 |
| 11 | Opponent loses internet | T13 → T14 by aging `last_heartbeat` (a transaction sees one frozen `NOW()`, so sleeping is not possible). Real radio-off not tested. | 🟢 simulated / 🔴 device |
| 12 | Remaining player sees OFFLINE / LEFT status | Unit: banners for LEFT, OFFLINE, RECONNECTING; MIXED offers no forfeit; source pin on the banner call | 🟢 |
| 13 | Remaining player finishes and wins by forfeit | T17 `reason=FORFEIT winner_is_host=true reward_claims=1 xp_granted=80` | 🟢 |
| 14 | Reconnection within the grace period | T15 `state=CONNECTED score=42 correct=4 question_index=7` | 🟢 |
| 15 | Duplicate start requests do not start multiple matches | T10 (idempotent RPC) + T21 (unique index rejects a second ACTIVE match) | 🟢 |
| 16 | Refresh / reopen does not lose an active match | Server: T12 (`COUNTDOWN`→`ACTIVE` from server time) and `get_room_state` returns the live match. Client: `ON_RESUME` re-read + reconnect refresh, pinned in source. Not on phones. | 🟢 logic / 🔴 device |
| 17 | Results / rewards not duplicated | T18 `already_final=true same_winner=true reward_claims=1`; client `finalizeInFlight` guard | 🟢 |
| 18 | Two winners can never be declared | T17 + T19 (`NO_WINNER`, `winner_id` null) + one winner column + `uq_one_active_match_per_room` | 🟢 |
| 19 | Mode and speed locked after the start | T11 (refused, row unchanged); read-only "locked" card pinned in source | 🟢 |
| 20 | No collateral damage / no data leak | T20 (RLS, anon denied, answers unreadable) + T23 (0 test rows left, progress restored) | 🟢 |

**Not tested at all, and not claimed:** real radio-off / airplane-mode behaviour, real app
backgrounding and process death, real network latency and out-of-order Realtime delivery, deep-link
join from a shared invite, and any two-device run. Scenario 11 in particular was simulated by moving
`last_heartbeat`, which exercises exactly the server rule but not a real dropped connection.

### The device pass that still has to be done (≈15 minutes)

1. Install artifact **15946194139** on **both** phones and sign in as two different real accounts.
2. Phone A: Online Competition → choose **BALLOON POP-UP**, set **VERY HIGH**, → **Create Private
   Room** → share the code. Phone B: enter the code → **Join Private Room**.
3. Check both lobbies list the same two players and the same mode + speed.
4. Phone A: **START MATCH**. Confirm phone B leaves the waiting screen **on its own**, that both show
   3-2-1-START and begin together, and that both show the same first question.
5. Repeat with **ONLY TABLE** and with **MEDIUM** speed; watch the balloons move measurably slower at
   **VERY LOW** and faster at **VERY HIGH**.
6. Mid-match, put phone B in airplane mode: A should show "lost connection… " within ~10 s, then
   **OPPONENT OFFLINE** after ~45 s, then offer **FINISH & WIN BY FORFEIT**. Restore B's network
   inside 45 s instead and confirm it resumes with its score intact.
7. Kill the app on B and reopen it while the match is live: it must land back in the running match,
   not the lobby.
8. Confirm the winner's XP/coins changed exactly once.

---

## 14. Known limitations and follow-ups

* `join_or_create_quick_match` (the Quick 1v1 / 4- / 8- / 10-player buttons) still auto-starts when a
  room fills — **unchanged on purpose**, since it is matchmaking rather than a hosted room and
  changing it was outside this fix. Those rooms therefore have no host START step. If you want the
  same explicit start there, that is a small follow-up.
* The grace period is 45 s and the presence heartbeat 10 s. Both are single constants
  (`room_offline_grace_seconds()` and `SupabaseClient.DB_HEARTBEAT_MS`) if you want them tuned.
* A `multiplayer_matches` Realtime event is attributed locally by match id as well as by `room_id`;
  the row only ever exposes ids, status and the winner.
* Kotlin changes are CI-verified only. This sandbox has no JDK, Android SDK or Gradle, so nothing was
  compiled or run locally, and no emulator exists here — that is why §13's device column is red.
