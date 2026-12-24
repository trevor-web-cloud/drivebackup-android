# DriveBackup

One-way folder backup from an Android phone to your own Google Drive.

Pick one or more local folders; DriveBackup uploads new and changed files to
matching folders in your Google Drive. It is a **backup**, not a mirror:
deleting a file on the phone never deletes the copy in Drive.

## Features

- **Multiple folder mappings** — each local folder maps to its own Drive
  folder; mappings can be added or removed independently.
- **PikPak WebDAV destination (r13)** — step 2 has two independent
  destination checkboxes, **Google Drive** and **PikPak WebDAV**
  (`https://dav.pikpak.ai/`, remote root prefilled `Backup`); both can
  be checked at once (the default) so adding a folder creates one
  mapping per checked destination for dual backup. Login (endpoint/account/password/
  token — all three required together, single-user) is entered in an
  in-app dialog, secrets are Keystore-encrypted,
  and only https endpoints are accepted. Auth sends a single Basic
  Authorization header first (the wire format proven with rclone
  against dav.pikpak.ai on 2026-12-24: account+password alone lists
  fine, the token is not sent), then Basic with the token as password
  (swapped fields), Bearer-only, and combined last, falling through
  on HTTP 401 or 400 (the PikPak gateway rejects duplicate Authorization
  headers with 400). Existing-file adoption is by size only.
  r13-fix8 hardens the client against PikPak's immature WebDAV
  (folders shown as files, random connection failures): transient
  failures retry 3 times with backoff, folder detection checks both
  `resourcetype` and the `href` trailing slash, post-upload size
  mismatches re-upload, and a leftover `<name>.part` is reported
  to the sync log (the log line notes the leftover size and that PikPak upload
  resume is unsupported, measured HTTP 501) and re-uploaded whole. PikPak
  evidence (2026-12-24, rclone WebDAV backend on the Osaka
  secondary, test files deleted): download Range supported
  (206 + `Content-Range` + `Accept-Ranges: bytes`, byte-exact);
  upload resume not supported — PUT `Content-Range` answered
  501 with nothing written, `X-Update-Range` answered 204 false
  success with size unchanged — so whole-file PUT is the only
  upload path and no resume is attempted. Post-upload size
  verification is retained to catch such false successes.
- **Rename and login-data deletion (r13-fix4/fix6)** — each mapping can
  be renamed in place (already-uploaded files stay in the old folder;
  new files go to the new name), and step 1 can delete the stored
  Google or PikPak login data (local credentials only; mappings and
  cloud files are untouched).
- **Resumable uploads** — Drive resumable-upload sessions with 8 MiB chunks.
  An interrupted upload resumes from the server-reported byte offset on the
  next run instead of restarting from zero.
- **No duplicate uploads** — change detection by size + modification time,
  confirmed by MD5. If a file already exists in Drive with identical content
  (for example after switching phones or reinstalling), it is adopted into
  the local state instead of being uploaded again.
- **Wi-Fi only** — automatic sync runs on unmetered networks only
  (JobScheduler, every 15 minutes, re-registered on boot). A manual sync can
  be forced with a long press.
- **Minimal scope** — OAuth 2.0 with PKCE and the `drive.file` scope only:
  the app can access nothing in Drive except files and folders it created.
- **No dependencies** — framework-only Android app (no AndroidX, no Google
  Play services SDK). Drive REST API v3 is called directly over HTTPS.

## How sign-in works

The app signs in through the system browser using an **iOS-type** OAuth
client ID (embedded in `OAuthHelper.java`). This is deliberate: an
Android-type client ID rejects plain browser authorization flows
(on-device error `400 invalid_request`, "doesn't comply with Google's
OAuth 2.0 policy"), while the iOS-type public client with its
reversed-client-ID redirect scheme is the documented pattern for
browser-based PKCE flows. The client ID of a native app is a public
identifier, not a secret.

To use your own Google Cloud project instead:

1. Create a project and enable the **Google Drive API**.
2. Configure the OAuth consent screen (External) and publish it
   (Testing mode expires refresh tokens after 7 days). Publishing requires
   a homepage URL and a privacy policy URL; the ones used by the reference
   deployment live in the separate `drivebackup` site repository.
3. Create an **iOS-type** OAuth client with bundle ID `com.drivebackup.app`.
4. Put its client ID in `OAuthHelper.CLIENT_ID`, set the redirect scheme in
   `AndroidManifest.xml` to the reversed client ID, and rebuild.

## Build

Framework-only manual build (aapt2 → javac → d8 → zipalign → apksigner),
the same route used because the Gradle daemon is unreliable in the build
environment used for this project:

```sh
./build.sh   # writes DriveBackup-v1-r4.apk to ~/workspace/your_files/
```

Requires a JDK 21 and Android SDK platform 34 under `~/workspace/toolchain`
(paths are set at the top of `build.sh`).

- Package: `com.drivebackup.app`
- minSdk 30, targetSdk 34

## Privacy

No analytics, no ads, no servers. Files travel directly from the device to
the user's own Google Drive or PikPak WebDAV over HTTPS. OAuth tokens and sync state are
stored in the app's private storage on the device.
Privacy policy: https://trevor-web-cloud.github.io/drivebackup/privacy.html

## Changelog

See [CHANGELOG.md](CHANGELOG.md).
