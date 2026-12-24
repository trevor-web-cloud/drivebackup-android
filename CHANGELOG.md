# Changelog

All notable changes to DriveBackup. Version codes (`vc`) are Android
`versionCode` values; release tags match the GitHub Releases.

## [1.11-r13-fix8] - 2026-12-24 (vc20)

### Fixed
- **WebDAV hardening for PikPak's immature official WebDAV**
  (folders occasionally render as files in Windows Explorer,
  connections fail at random; self-written client hardened instead
  of embedding rclone):
  1. **Retry with backoff** — connect failures, timeouts, dropped
     connections, HTTP 429 and 5xx retry up to 3 times (2s/5s/10s).
     A file still failing does not abort the batch and its state is
     not recorded, so the next scheduled run re-uploads it.
  2. **Folder misjudgement guard** — PROPFIND parsing treats a
     resource as a collection when either `resourcetype` contains
     `<collection/>` or the `href` ends with `/`; neither field is
     trusted alone.
  3. **Post-upload verification re-uploads** — remote size is
     checked after MOVE (existed before, but only threw); a
     mismatch now re-uploads the whole file within the retry
     budget instead of leaving a truncated copy.
  4. **No upload resume (measured unsupported)** — the temp name
     is now the deterministic `<name>.part`; a leftover from an
     interrupted upload is reported to the sync log and the file
     is always re-uploaded whole. No Range probe and no
     Content-Range PUT is attempted (see evidence below).
- **Leftover `.part` reaches the sync log** — one line per
  leftover, e.g. a line noting the leftover size and that PikPak upload resume
  is unsupported (measured HTTP 501), via a pure-Java
  `WebDavClient.LogListener` wired by SyncEngine into the app
  sync log. Normal uploads stay quiet.
- Mock tests grow 29 -> 41 PASS (retry success/exhaustion/drop,
  both malformed-folder shapes, truncated-upload re-upload,
  leftover `.part` whole re-upload with zero Content-Range PUTs
  — the mock answers those 501 like PikPak — oversized stale
  `.part`, clean-upload log silence, and sync-log assertions).
- **PikPak Range evidence (2026-12-24, rclone WebDAV backend on
  the Osaka secondary; test files deleted afterwards):** download
  Range is **supported** — 206 + `Content-Range` +
  `Accept-Ranges: bytes`, content byte-exact. Upload resume is
  **not supported**: a PUT with `Content-Range` answered **501**
  and wrote nothing, and `X-Update-Range` answered **204 (false
  success)** with the size unchanged. Whole-file PUT is the only
  upload path; the post-upload size verification (item 3) is
  retained precisely because it catches false-success responses
  like that 204. On-device verification passed 2026-12-24;
  published to GitHub (source, Release and Pages in sync).
## [1.11-r13-fix7] - 2026-12-24 (vc19)

### Changed
- **Destination label "Drive" renamed to "Google Drive".** The backup
  group list, the add-group toast and the sync log now read
  "Google Drive [name]" instead of "Drive [name]", matching the step 2
  checkbox wording. The app name ("Drive Backup" in Chinese) and the internal
  destination value `drive` are unchanged, so existing mappings keep
  working.

## [1.11-r13-fix6] - 2026-12-24 (vc18)

### Added
- **Delete login data in step 1.** Two new buttons, "Delete Google login data" and
  "Delete PikPak login data" (labels in Chinese in the app), each behind a confirmation
  dialog explaining that the affected destination stops syncing
  until sign-in is repeated, while backup groups and cloud files
  are kept. With nothing stored, the button just toasts that there
  is nothing to delete. Deleting Google data removes the account
  email, OAuth access/refresh tokens, PKCE verifier and cached
  Drive folder ids (so a different account cannot reuse the
  previous account's folder ids; folders re-resolve by name). The
  OAuth client id is app configuration and is kept. Deleting
  PikPak data removes endpoint, account, password, token and
  remote root, so the login dialog returns to the prefilled
  defaults with no "saved" hints. Secrets are Keystore-encrypted
  values in prefs, so removing the key removes the secret.

## [1.11-r13-fix5] - 2026-12-24 (vc17)

### Changed
- **Step 2 destinations are two independent checkboxes.** The single
  "back up to PikPak (unchecked = Google Drive)" toggle is replaced by
  "Back up to Google Drive" and "Back up to PikPak WebDAV"
  (labels in Chinese in the app), both checked by
  default, so dual backup is one add instead of adding the same folder
  twice. Each checked destination creates its own mapping (same local
  folder, same remote name); with neither checked the add buttons
  refuse with a prompt and do not open the picker. Mapping ids now
  carry destination + a nanoTime suffix so two mappings created in the
  same millisecond cannot collide.

## [1.11-r13-fix4] - 2026-12-24 (vc16)

### Added
- **Rename a backup group's remote folder.** Each group row now has
  a Rename button next to Remove (labels in Chinese in the app), opening a dialog prefilled with the
  current name (validated: non-empty after trim, no `/`). Rename
  changes only the mapping's remote name; the mapping id and every
  sync-state key stay, so unchanged files keep being skipped and
  already-uploaded files are neither moved nor deleted — the old
  folder stays (backup semantics) and new files go to the new name.
  WebDAV same-size files already under the new path are adopted
  without re-upload; for Drive groups the cached folder id is
  cleared on rename so the next sync resolves/creates the new name
  instead of reusing the old folder. The WebDAV root folder itself
  is still edited in the PikPak login settings, and the group list
  already renders the live root, so a root change shows immediately.

## [1.11-r13-fix3] - 2026-12-24 (vc15)

### Fixed
- **PikPak auth wire format proven with rclone; Basic now goes
  first.** On device, r13-fix2 reported
  `combined=400 basic=401 bearer=401` — every mode failed. To find
  the real wire format, rclone v1.60.1 on the Osaka secondary host
  listed `dav.pikpak.ai` read-only with `--dump headers` (rclone
  itself masks the Authorization value as `XXXX`; only header names
  were read: one `Authorization`, `Depth`, `Referer`, rclone
  User-Agent, PROPFIND, HTTP 207), then config variants were run
  on-host with only exit codes leaving the machine: full
  user+pass+bearer_token exit 0, **user+pass with bearer_token
  removed exit 0**, bearer-only 401, user+bearer without password
  401. Conclusion: PikPak WebDAV accepts a single Basic
  `account:password` header and the token never goes on the wire;
  the three fields stay required in settings (user ruling), but
  combined dual-header auth is not how the server works. Mode order
  is now `basic` (rclone-proven) -> `basic-token` (Basic with the
  token as the password, covering swapped password/token fields)
  -> `bearer` -> `combined` (last resort), still falling through on
  401/400 and remembering the first mode that works. A device
  `basic=401` therefore means the password field does not match
  that WebDAV client's password on the PikPak page (or the fields
  are swapped, which `basic-token` now covers). Password input is
  also trimmed of surrounding whitespace.

## [1.11-r13-fix2] - 2026-12-24 (vc14)

### Fixed
- **PikPak test connection failed with HTTP 400 on device.** Root
  cause (assessment, not yet device-confirmed): the combined auth
  mode sends two `Authorization` headers and the PikPak gateway
  (`stgw`) rejects the duplicate header with 400 Bad Request; the
  fallback to Basic-only/Bearer-only only triggered on 401, and 400
  was mistaken for a successful mode, so the fallback never ran.
  This is consistent with rclone working with account+password+token
  in its config while actually sending Basic only. Fix: 401 **and**
  400 now fall through to the next auth mode, only a non-401/400
  response marks a mode verified, and when every mode fails the error
  carries a per-mode status summary (e.g.
  `combined=400 basic=401 bearer=401`, no credentials) so a screenshot
  is enough to diagnose. A genuine business 400 now costs two extra
  tries; accepted.
- Login dialog: the account field now hints it must match the
  username on the PikPak WebDAV page, and a remote root containing
  spaces shows a "prefer no spaces" hint (saving still allowed).

## [1.11-r13-fix1] - 2026-12-24 (vc13)

### Added
- **fix1: one-tap DCIM entry (camera photos + videos).** Scoped
  storage forbids reading DCIM without a grant, so the new
  "Add DCIM (camera photos + videos)" button (label in Chinese
  in the app) opens the SAF tree picker
  pre-navigated to `primary:DCIM` (`EXTRA_INITIAL_URI`); the user
  confirms once and the persistable grant makes later syncs
  pick-free. The destination follows the Drive/PikPak checkbox,
  an empty remote-name field defaults to `DCIM`, and the walk
  backs up every file in the tree with no extension filter, so
  photos and videos are both included. No new permissions.
- **PikPak WebDAV as a second backup destination.** A login dialog
  (endpoint prefilled `https://dav.pikpak.ai/`, account, password,
  token, remote root folder prefilled `Backup`) stores the password
  and token Keystore-encrypted like the OAuth tokens; empty secret
  fields on re-open keep the stored values, and only `https://`
  endpoints are accepted. A "test connection" button PROPFINDs the
  remote root (falling back to the endpoint root) and reports the HTTP
  status. Each folder mapping now has a destination: Google Drive
  (default, existing mappings unchanged) or PikPak WebDAV; adding the
  same local folder once per destination gives dual backup. WebDAV
  sync state is keyed separately from Drive state, and a pure-WebDAV
  setup no longer requires Google sign-in.
- **Authentication:** account, password and token are all required
  together (single-user: one credential set, one remote root, no
  account switching). The primary mode sends two Authorization headers
  on every request — Basic base64(account:password) and Bearer token
  ("combined"); on HTTP 401/400 it falls back to Basic-only, then
  Bearer-only, once each, and remembers the mode that succeeded for
  the rest of the run. Test connection reports which mode succeeded.
- **WebDAV limitations:** no standard resumable upload (an interrupted
  large file restarts from zero; uploads still go to a `.part-<ts>`
  temporary name and are MOVE-renamed into place, then size-verified),
  and adoption of an already-existing remote file is by size only
  (WebDAV provides no content checksum). Backup semantics are
  unchanged: local deletions never delete remote files.

## [1.10-r12] - 2026-12-16 (vc11)

### Fixed
- **Sync could stall forever with no visible error.** The OAuth token
  refresh (`DriveClient.postForm`) set no connect/read timeout — the
  only request in the app without one — so a hung connection held the
  single-flight lock indefinitely and every later scheduled or manual
  run was skipped as "already running". On the user's phone no sync
  completed for 19 days (2026-11-27 to 2026-12-16) and the UI showed
  no error, because the scheduled path recorded nothing: failures and
  skips (non-Wi-Fi, no mapping, not signed in) returned silently, and
  `last_sync` only updates on success. `postForm` now uses a 30 s
  connect / 60 s read timeout like the other requests.
- **Every attempt is now recorded and shown.** Scheduled and manual
  runs write the attempt time and outcome (success / failure with
  message / skip with reason) to prefs; the main screen shows
  "last attempt" under "last sync" (labels in Chinese in the app). A run skipped because another sync is
  in progress records how long that run has held the lock, and the
  manual-sync log flags a run held for 30+ minutes as likely stuck
  (force-stop and reopen to clear it).

## [1.9-r11] - 2026-12-03 (vc10)

### Fixed
- **Autostart-settings button now reaches the vendor page on vivo.**
  The button gated every candidate on `PackageManager.resolveActivity()`,
  which since Android 11 returns null for vendor packages not declared
  in `<queries>` — on the user's vivo phone all candidates were skipped
  and the button fell back to the app-info page, which has no autostart
  toggle. Candidates are now launched directly (a failed launch just
  moves to the next candidate), and the manifest declares `<queries>`
  for the vendor permission-manager packages as a second net. No new
  permissions; the permission set is identical to r10.
  Same-day rebuild (asset replaced in place, still vc10 / 1.9-r11):
  removed the vivo SoftPermissionDetailActivity candidate — it opens a
  per-app permission page rather than the autostart list, and its
  "success" stopped the chain before better candidates could run — and
  added the documented iQOO AddWhiteListActivity candidate. On-device
  reference: Funtouch OS 14 (V2104), where the autostart list lives
  under Settings > Apps > Special app access > Autostart.
  Second same-day rebuild (diagnostic): added the iQOO BgStartUpManager
  candidate (no "Activity" suffix) and per-attempt diagnostics — every
  candidate's outcome (OK or exception type) is written to the sync log
  so a failed run shows whether the vendor pages do not exist under
  those names or exist but are not exported on this ROM. On-device
  result: every vendor candidate returned ActivityNotFoundException.
  Third same-day rebuild (final experiment): before the app-info
  fallback, the button now also tries three routes to the Settings
  app's Special app access list (which hosts the Autostart entry on
  Funtouch OS 14), with outcomes recorded in the sync log as well.
  On-device result: SpecialAccessActivity and the action returned
  ActivityNotFoundException; SubSettings exists but is not exported
  (SecurityException). Final rebuild (definitive): conclusion is that
  no third-party-callable deep link to the autostart list exists on
  Funtouch OS 14; the fallback toast no longer claims a toggle exists
  on the app-info page, and the sync section now shows the manual
  path (Settings > Apps > Special app access > Autostart, plus
  Battery > Background power management > Unrestricted).
  Coverage completion (same day): added the Honor MagicOS candidate
  (com.hihonor.systemmanager) and its <queries> entry — the last
  documented vendor autostart page not yet in the chain. Boot-side
  mechanisms were audited complete: BOOT_COMPLETED,
  MY_PACKAGE_REPLACED and QUICKBOOT_POWERON receivers, a persisted
  JobScheduler job, and the battery-optimization exemption request.
  Fourth same-day rebuild: an ADB probe captured on the V2104 with
  the autostart list in the foreground shows the page is the
  ManageApplications fragment inside SubSettings, with arguments
  {classname=com.android.settings.Settings$SelfStartListActivity}.
  That device-named Settings activity is now the first candidate.
  On-device verdict (final): Settings$SelfStartListActivity exists
  but returns SecurityException — not exported. With that, every
  route to the autostart list on Funtouch OS 14 is accounted for by
  device evidence: vendor activities absent, both real doors locked.
  This build is the definitive r11; behavior is unchanged from the
  previous rebuild (documentation of the verdict only).

## [1.8-r10] - 2026-11-27 (vc9)

### Fixed
- **Duplicate uploads when syncs overlap.** Manual sync and the
  15-minute scheduled sync could run at the same time; each engine read
  the same not-yet-uploaded state and created its own Drive copy, so
  every new file landed twice (observed 2026-11-27: 11 new photos,
  22 files). Sync is now single-flight process-wide: a second caller
  is skipped cleanly ("already running" is treated as success by the
  scheduler and shown as a skip, not a failure, in the UI).
- **State file writes are merge-safe.** saveState() now merges this
  run's entries over the on-disk state instead of overwriting it
  wholesale, so records written in the meantime are never rolled back.

## [1.7-r9] - 2026-11-23 (vc8)

### Changed
- **Collapsible section layout.** The main screen no longer shows
  everything expanded: the sign-in, folders, sync and log areas are now
  titled sections (with expand/collapse arrows) that open and close on
  tap. The version line and the status summary stay always visible at
  the top. Each section remembers its open/closed state across launches;
  on first run the sign-in section starts open only when signed out, and
  the log section starts closed.

## [1.6-r8] - 2026-11-23 (vc7)

### Added
- **Version number on the main screen.** The app now shows its software
  version at the top of the main screen, read from the installed package
  at runtime (e.g. "1.6-r8 (vc7)"), so the displayed version always
  matches the APK actually installed - nothing is hard-coded.

## [1.5-r7] - 2026-11-23 (vc6)

### Security
- **Tokens are now encrypted at rest.** Access token, refresh token and
  the transient PKCE verifier are stored encrypted with AES-256-GCM,
  using a key generated and held in the Android Keystore (the key never
  leaves the device's secure storage). Previously they were plaintext in
  the app's private preferences. Existing plaintext values are migrated
  to encrypted form automatically on first read after upgrade - no
  re-login needed. If the Keystore key is ever invalidated, the stored
  value is dropped and the user simply signs in again once.

## [1.4-r6] - 2026-11-23 (vc5)

### Added
- **Autostart settings shortcut.** Many OEM systems (vivo/iQOO, Xiaomi,
  OPPO, Huawei, ...) gate the BOOT_COMPLETED broadcast behind a per-app
  autostart whitelist; without it, nothing wakes the app after reboot
  until the user opens it once. The main screen now has an autostart
  button that deep-links to the vendor's autostart management page
  (nine known vendor pages are tried in order), falling back to the
  app-info page. The grant itself must be made by the user in system
  settings - no app can grant it programmatically.

## [1.3-r5] - 2026-11-23 (vc4)

### Added
- **Reliable resume after reboot.** The boot receiver now also handles
  `MY_PACKAGE_REPLACED` (app updates) and HTC's `QUICKBOOT_POWERON`, and
  records when it last re-registered the schedule (shown on the status
  screen as verifiable evidence).
- **Post-boot catch-up sync.** In addition to the persisted 15-minute
  periodic job, a one-off job now runs about one minute after boot
  (Wi-Fi only), so backups resume promptly without opening the app.
- **Battery-optimization exemption button.** The main screen shows whether
  the app is exempt from battery optimization and can request the
  exemption (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), which keeps OEM
  battery managers from killing the schedule after reboot. The status
  screen shows the current state.

## [1.2-r4] - 2026-11-23 (vc3)

### Added
- **Resumable uploads.** Uploads now use Drive resumable-upload sessions
  with 8 MiB chunks. Session URIs and file fingerprints are persisted
  (`upload_sessions.json`); after an interruption, the next sync queries
  the server for the received byte offset and resumes from there. Expired
  sessions (HTTP 404/410) are restarted automatically. Progress is logged
  for files of 16 MiB and larger.
- **Multiple folder mappings.** Any number of local folders can be backed
  up, each mapped to its own Drive folder (created automatically at sync
  time). Mappings can be added and removed individually; removing one
  never deletes anything in Drive.

### Changed
- The single-mapping configuration from earlier releases is migrated
  automatically to the first mapping; sign-in and folder grants carry over.
- Sync state keys are prefixed per mapping so mappings stay independent.

## [1.0.1-r3] - 2026-11-23 (vc2)

### Fixed
- **Sign-in blocked with `400 invalid_request`** ("doesn't comply with
  Google's OAuth 2.0 policy for keeping apps secure"). Root cause: an
  Android-type OAuth client ID only accepts authorization flows started
  through Google Play services and rejects the browser + custom-scheme
  flow this app uses. Switched to an iOS-type OAuth client (public client,
  PKCE, reversed-client-ID redirect scheme), embedded the client ID, and
  removed the manual "paste your Client ID" step.

### Added
- **Upload de-duplication.** When local state has no record of a file
  (new phone, reinstall, new mapping), the target Drive folder is checked
  for a same-name file first; if its MD5 matches, the file is adopted
  into local state without re-uploading. If content differs, the existing
  Drive file is updated instead of creating a same-name duplicate.

## [1.0-v1-r2] - 2026-11-23 (vc1)

### Changed
- **De-identification.** Package renamed from a personal-name-based id to
  the neutral `com.drivebackup.app` (sources, manifest, OAuth redirect
  scheme). Verified zero personal-identifier hits in the rebuilt APK.

## [1.0-v1] - 2026-11-23 (vc1)

### Added
- Initial release.
- Pick a local folder via the Storage Access Framework (persisted grant);
  recursive one-way backup to a chosen Google Drive folder.
- Backup semantics: local deletions never propagate to Drive.
- Change detection by size + modification time, confirmed by MD5.
- OAuth 2.0 authorization-code flow with PKCE through the system browser;
  `drive.file` scope only; automatic token refresh.
- Automatic sync via JobScheduler every 15 minutes on unmetered
  (Wi-Fi) networks, re-registered after boot; manual sync with a
  long-press option to bypass the Wi-Fi check.
- Framework-only implementation (no third-party dependencies); Drive
  REST API v3 over `HttpURLConnection`.
