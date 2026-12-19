# Anti-Vocale Plus maintenance

Fork releases use com.antivocale.app.fork, the existing signing key, .fork-version and fork-vX.Y.Z tags. A green push to main can publish an APK. Review before merging. Keep upstreamVersionName for model and release lookup. Keep the fork catalog entry on the renamed repository.

## Operating behavior

* Preferences start with Hebrew, Russian and English. A compatible local model pins the first preferred language for an untouched global setting. The other entries order the picker. Explicit Auto lets the model detect any language. A Hebrew-only streaming transducer cannot transcribe Russian. Its history retry needs the original local audio and a configured multilingual Whisper variant. Retry is manual.
* The automation control leaves accepted work and manual transcription available. It disables voice detection, cancels folder schedules and rejects external automation requests. Resume reconciles saved folders. A scan can finish its current file. No timed wakeup or new permission is required.
* Unknown WhatsApp identities stay separate. Absence of a sender does not establish direction. No new message database access is used.
* Long external transducer input uses bounded chunks. The speaker pass remains optional and memory limited. Missing timing evidence can prevent labels. No speaker names are inferred from the transcript.
* Maintainer reporting and its email and clipboard fallbacks are removed. Normal export, sharing, catalog downloads and configured remote processing still exist. Selecting a remote backend can send audio to the configured endpoint. Local mode needs no extra privacy switch.

## Synchronization

Run the following from the repository root after fetching the relevant refs. This examines Git objects without changing the checkout.

    python scripts/ci/audit-upstream.py plus/upstream-service c7dbfdff e46f3d35 ff0e8306 61cf96df 6ac2bd44 45fd6c02
    python scripts/ci/test_audit_upstream.py

A nonzero audit result flags conflicts, oversized ranges or invocation errors. Counts are upstream ranges only. Check each actual PR with git diff --shortstat BASE...HEAD and repeat after retargeting. Use fewer than 300 files per PR. The nightly APK workflow does not synchronize upstream.

The service branch already integrates through 9c9e6e69. The command above audits the remaining ranges, starting with 9c9e6e69..e46f3d35. Preserve the installed fork Room 17 schema. Upstream b1320100 uses the same version for different tables. Regenerate a combined successor through Room and test upgrades from both fork 16 and 17 before accepting session changes. Preserve source fields through backup, retry and resume. Recheck reporting guards and release workflows after every merge.

## Verification

Run the F-Droid debug tests, assembly and lint. Use synthetic audio to check language selection, silence, long-file continuity, label placement after silence, reopening and export. Check pause through restart, folder edits and duplicate delivery on resume. Use a separate test installation. Never clear an existing installation to resolve a signing mismatch.
