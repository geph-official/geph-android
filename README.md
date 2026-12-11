_Geph Android_

## Android security maintenance

The Android UI uses `addJavascriptInterface` only in the bundled asset document.
`WebSecurity` controls navigation, asset responses, and the document CSP. News and
voucher HTML are sanitized on every render, including data restored from localStorage.
The bridge cannot authenticate a calling frame; keep frames and untrusted scripts
blocked when adding UI features. External links support HTTP/HTTPS only.

Credentials remain in app-private localStorage and daemon data. Billing links retain
the account secret by product decision (GEPH-04/05 accepted). Backup and device
transfer are disabled; a normal upgrade retains the account, but users must retain
their account code for reinstalling or moving devices. Previous backups and already
shared logs cannot be recalled by this update. `SafeLog` filters native output and
support exports, including historical entries, and production UI console calls are
removed at build time.

VPN settings explain Always-on VPN and Block connections without VPN. Status is
queried from the running service on API 29+, and refreshed when returning to the
app. A stopped service or unsupported API reports unavailable. Android lockdown is
required to block direct connectivity after force-stop, reboot, or disconnection.

### Build and validate

Run `npm ci`, `npm run build`, `npm run check`, and `npm run test:security` in
`gephgui`. Browser tests use `/usr/bin/chromium`; override `CHROMIUM_PATH` if needed.
Run `./gradlew :app:testReleaseAPKUnitTest :app:assembleReleaseAPK :app:assembleReleasePlay`.
The normal prebuild builds both ARM architectures with `--locked --features aws_lambda`.
Run `python3 scripts/audit-android.py` with cargo-audit installed (or pass
`--cargo-audit /path/to/cargo-audit`). It checks the exact Android target/feature
graphs and reports two reviewed exceptions: RSA private-key timing (the Android
client uses public-key operations) and SQLx wire encoding (Android uses SQLite).
Re-review these exceptions if those execution paths change. The full workspace
still has additional advisories in dependencies outside the Android graph.

`releaseAPK` is unsigned unless `GEPH_RELEASE_STORE_FILE`,
`GEPH_RELEASE_STORE_PASSWORD`, `GEPH_RELEASE_KEY_ALIAS`, and
`GEPH_RELEASE_KEY_PASSWORD` are supplied. Keep these outside the repository.
The Play build supports the existing external signing process. Debug signing is
never selected by a release build type.

Before publishing, commit the reviewed UI and engine changes and update the parent
submodule pins, then build from those commits. Verify each signed release against a
trusted previously distributed APK for that channel:

```
python3 scripts/verify-release.py path/to/release.apk --trusted-apk path/to/previous-production.apk > build/release-provenance.json
```

The gate rejects unsigned/debug-signed APKs, changed signing certificates, debuggable
packages, enabled backup, missing backup rules, Firebase Analytics DEX, missing ARM
engines, and uncommitted sources. It records source commits, lockfile hashes, APK
hash, certificate fingerprints, and toolchain versions. Run it as the final step in
the external signing/publishing process; this repository has no publishing CI.

### Device acceptance checklist

Before release, test an older supported WebView and Android 15/16, both release
variants, and at least one physical OEM device:

- Registration, login, account-code migration, payment links, app exclusion, and log export.
- Seed a test account code; verify it never appears in logcat or exported diagnostics,
  including after failed RPCs and engine restarts.
- Verify cloud backup and device transfer cannot recover localStorage, preferences,
  daemon data, or logs; verify an ordinary upgrade retains the account.
- Exercise Wi-Fi/mobile changes, airplane mode, Doze, UI termination, reboot,
  force-stop, manual disconnect, and per-app exclusion, with lockdown on and off.
- Reject URL spoofing, frames/srcdoc, script/event-handler HTML, popup attempts,
  malformed RPCs, and replies arriving after navigation/destruction.
- Check signed updates, signer continuity, and both ARM native binaries.

### Privacy disclosure release handoff (GEPH-07)

Firebase Analytics and automatic purchase analytics have been removed from both
Android release variants. The localized in-app disclosure now names authentication,
account creation/last-login, payment processing, local credential storage, backup
exclusion, and optional diagnostic exports.

Publish the following Android-specific policy addition with the release:

> Current Geph Android releases do not include Firebase Analytics or automatically
> send app usage or purchase analytics through that SDK. Account authentication and
> payment processing still require records held by Geph and its payment providers.
> The Android app stores your account secret on your device. App data is excluded
> from Android backup and device transfer. You may choose to export diagnostic logs
> and share them with support.

Replace the policy's legacy-only authentication description with this text after
checking the deployed backend against the source schema:

> We retain account authentication records, account creation and login timestamps,
> and records needed to process payments. Authentication records include verification
> data for account codes or legacy username/password credentials. Account-code
> migration also maintains retired-code verification records and temporary encrypted
> recovery records.

The Play release owner must review the actual Data Safety questionnaire against
account identifiers/authentication, purchase history, payment-provider handling,
retention/deletion behavior, and user-submitted support diagnostics. Removing
Firebase does not by itself justify a “no data collected” declaration. Keep GEPH-07
open until the policy and Play Console disclosures have been reviewed and published.

### Validation of this change

Five Android/Robolectric security tests and two Chromium security tests pass.
The production UI builds and passes Svelte checking with existing CSS warnings.
Both ARM engine builds and both unsigned Android release APK builds succeed.
Packaged manifests disable backups and reference both exclusion rule files;
packaged DEX contains no Firebase Analytics classes. The release verifier rejects
an unsigned APK and an existing debug-signed APK.

The Android RustSec gate passes with the two explicitly reviewed exceptions above.
Compatible npm security updates removed the high/critical audit findings; 11 low or
moderate findings remain in the dependency tree (including build-tool dependencies).
No forced major-version dependency migration was applied.

The device acceptance checklist remains pending: no Android device was connected
for this change. Browser/Robolectric tests do not establish VPN routing behavior,
OEM backup/transfer behavior, or compatibility with every old WebView. Production
signing, publishing, and Play/privacy disclosure publication remain release-owner
steps. Android and UI implementation changes remain uncommitted. Engine dependency
fixes were committed in the top-level geph5 repository as `0067f69` and pulled
into the Android engine submodule. Commit the UI changes and record the parent
submodule pins before release.
