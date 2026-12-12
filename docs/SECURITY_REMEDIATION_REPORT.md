# Security Remediation Report — Untouched: Privacy Lock

Date: 2026-12-12. Baseline: PR #45 branch `engineering/privacy-lock-2-security-baseline`
(head 13d7781, version 2.0.0-rc.3), local branch `remediation/security-hardening`.
Nothing pushed, merged or published.

## Finding traceability

| # | Original finding (main) | Status on PR #45 baseline | Evidence |
|---|---|---|---|
| 1 | No PIN gate on app launch | NOT remediated in PR #45 (sensitive changes were gated, app opened freely); implemented in this branch | MainActivity PrivacyLockApp session gate, relock on ON_STOP, in-memory session only |
| 2 | Settings/PIN change without auth | Remediated in PR #45 | requestSecurityChange, changePrimaryPin verifies current PIN via AuthenticationGate |
| 3 | Default PIN 123456 in code/UI | Remediated in code; stale wiki docs fixed in this branch | No 123456 in app source; wiki FAQ/Getting-Started/User-Guide corrected |
| 4 | Unlimited PIN attempts | Remediated in PR #45 | AuthenticationGate + AttemptDelayPolicy, persistent lockout tests |
| 5 | Weak PIN hashing (SHA-256 fixed salt) | Remediated: PBKDF2-HMAC-SHA256 600,000 rounds (SHA1 1,300,000 on API 24–25), 16-byte random salt, versioned format, constant-time compare | PinCredentials.kt |
| 6 | Database not encrypted | Remediated: SQLCipher with Keystore-backed key | AppDatabase.kt SupportOpenHelperFactory |
| 7 | Weak biometric accepted | Remediated: BIOMETRIC_STRONG only | LockActivity.kt, PrivacyViewModel.kt, BiometricKey.kt |
| 8 | Backup export contained hashed PINs | Remediated: export contains theme/vibrate only | PrivacyViewModel.exportBackup |
| 9 | Release minify off | Remediated: isMinifyEnabled = true | app/build.gradle.kts |
| 10 | Unused network dependencies | Not in app dependencies (catalog entries only); no INTERNET permission | app/build.gradle.kts, AndroidManifest.xml |

## Changes in this branch

- Weak/default PIN enrolment rejection: `PinCredentials.isWeakPin()` rejects
  123456, 654321, repeated-digit, ascending/descending sequences and other
  common PINs at credential creation and in `changePrimaryPin`.
  Legacy weak PINs still verify (no lockout of existing users) but cannot be
  re-enrolled; upgrade-on-verify is skipped for weak PINs.
- Regression test `weakAndDefaultPinsAreRejected` in PinCredentialsTest.
- Wiki documentation corrected: no default PIN claims remain.
- App-level PIN gate in MainActivity: protected screens are not composed until PIN verification succeeds; dismissal fails closed; backgrounding (ON_STOP) and process recreation relock.

## Known limitations / blockers

- Argon2id not adopted: PBKDF2-HMAC-SHA256 at OWASP-recommended 600,000
  iterations with per-credential random salt plus persistent rate limiting is
  retained to avoid a new native dependency in an offline app. Revisit if a
  maintained Argon2id Android library is approved.
- Local build/test not executed: this VM has no JDK, Gradle or Android SDK,
  and the repo has no checked-in Gradle wrapper (BUILDING.md requires JDK 21,
  Gradle 9.3.1, SDK 36.1). CI on PR #45 is the build evidence; exact-head
  validation was pending per PR description.
- Physical-device testing, production signing and store submission remain
  outstanding and require Indrajith's separate authorization.
- Release status remains release-candidate (2.0.0-rc.3), not production-ready,
  until CI exact-head, device tests and signing gates pass.
