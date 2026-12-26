[Engineering Guide](README.md) / Verification

# Verify a change

Start with the action a reader or operator needs to perform. Trace the control, state change, stored result and return path. Identify what should happen on cancellation, retry or a change of account. For a bug fix, reproduce the failure with the smallest available check.

Keep source inspection, automated results, observed behavior and user acceptance separate. Record the revision, platform, variant, steps, expected result, actual result and anything skipped. Use synthetic data and omit credentials, personal content and private paths.

## Choose host checks

Use the [development setup](development.md) and [focused test commands](../4-unit-tests/TESTING.md). For a code change, apply the [audit checklist](../ai/audit.md) to the changed files and callers. Include [Compose rules](../ai/ui.md) for screens and [data rules](../ai/data-sync-time.md) for storage, sync or time handling.

| Change | What to check |
| --- | --- |
| Shared code | Start with `:composeApp:compileKotlinJvm`. Run `:composeApp:jvmTest` for domain, ViewModel, settings, import, export and sync behavior. Include affected Android and iOS builds for cross-platform changes. |
| Room, account or sync | Check migrations and reopen, pending writes, interrupted uploads, conflict recovery, stale callbacks and the relevant provider adapters. Compare the [schema history](../../composeApp/schemas) with the migration and registration. |
| UI or navigation | Check state and intent tests, then trace each control to its visible outcome. Include Back, re-entry, interrupted work and both layouts where relevant. Check mode-specific collection and lazy list identity. |
| Android host | Run the shell tests, debug lint and assembly below. For release behavior also check signing and shrinking on the [release APK](release.md#android). |
| iOS host or shared native code | Compile the relevant Kotlin targets on macOS. Build the **iosApp** scheme in Xcode for Swift, framework and extension changes. |
| Desktop packaging | Follow the [packaging checks](release.md#desktop) on each affected OS. Launch the installed candidate to exercise shrinking, resources, native libraries and permissions. |
| Documentation | Follow the entry links, check labels against the matching revision and trace commands to build definitions. Check relative paths, anchors and historical warnings. |

### Continuous integration

[Verify](../../.github/workflows/verify.yml) runs on pull requests and manual dispatch using Ubuntu and Temurin 17. Reproduce its four tasks from the repository root.

```bash
./gradlew --no-daemon :composeApp:jvmTest :androidApp:testDebugUnitTest :androidApp:lintDebug :androidApp:assembleDebug
```

This covers shared and JVM tests, Android host unit tests, debug lint and a debug APK. It uses no live provider credentials. Review warnings even when lint exits successfully. Fix them or justify narrow exceptions under the [lint policy](../ai/audit.md#phase-5-dependency-and-lint-policy).

### Native compilation and tests

On a configured Mac, compile the device and simulator targets without launching either.

```bash
./gradlew :composeApp:compileKotlinIosArm64 :composeApp:compileKotlinIosSimulatorArm64
```

For broad shared changes, prefer `./gradlew :composeApp:allTests` when the native toolchain is available and simulator execution is authorized. It can run native tests. Check which targets actually ran. Build the [Xcode host](development.md#ios) separately. Stop Gradle daemons with `./gradlew --stop` after the last command.

## Exercise the affected behavior

Run device, simulator, packaged app and live-service checks only with the relevant access and approval. Use isolated profiles. Record pending checks when a target or service is unavailable.

1. **Local use.** On a clean profile offline, choose **Get started** and open **Tasks**. Select **Add task** in Classic or **+** in the Reimagined top bar. Choose **Quick add**, enter `Buy milk today` and select **Add**. Find one task in **Today**, reopen the app and check again. Repeat in both layouts. On a separate clean profile, check that **Connect a backend** is available directly on Welcome.
2. **Android.** Check notification permission, delivery and actions against the correct occurrence. Check task, calendar and week widgets after an edit, while offline and after an account change. During a bulk update, tap a widget or notification. Navigation should wait for the update and discard a stale tap. After a failed widget settings write, rotate, retry and confirm the saved choice. See [widgets](../features/widgets.md) and [reminders](../features/common/reminders.md).
3. **iOS.** Save a text share with the app closed. Open the app and check that one review appears when the active library is ready. Try a calendar share, cancel and confirm on separate attempts, and switch accounts during handoff. Check background refresh expiration, notification actions and permission denial. See [native checks still needed](../4-unit-tests/COVERAGE-DEBT.md).
4. **Desktop.** Check single-instance startup, save and reopen, file dialogs and import cancellation. On macOS, check Calendar permission denial and a permitted import. Desktop reminder delivery is disabled.
5. **Upgrades.** On disposable profiles, verify a local library survives migration and unverified legacy data stays blocked. Stop at **Previous data on this device**. **Start fresh on this device** followed by **Erase device data** permanently removes local files and unsynced work. For **Sign in again**, use the [original account recovery path](../user-guide/sync/recovery.md).

### Both sync providers

Follow the [release scenarios](../runbooks/sync-provider-verification.md) separately for Firebase and PocketBase after the [provider prerequisites](operations.md). Use two clients with the same synthetic account and another account for isolation checks.

- Verify an edit and a small image on the other client. **Connected** alone cannot establish transfer. Repeat after offline work and restart.
- Check activation with a remotely deleted note. The initial pull should complete and the deleted note should stay out of the library. Exercise a conflicting task edit, defer **Review changes**, then reopen and recover the draft.
- Check that a populated destination receives no upload. Interrupt a confirmed upload to an empty account and [resume it on the original device](../runbooks/firebase-import-recovery.md). Compare all ten collections, including habits and their checks. Verify the image bytes separately.
- Confirm outstanding reviews and files block account changes. After a successful online switch, verify that old editors, reminders, widgets and share handoffs cannot affect the new library.

Stop rollout on data loss, exposure across accounts, unexpected resurrection, duplicate completion or unsafe recovery. Preserve the original data and record the failing step.

## Verification still needed

The **December 24, 2026** host snapshot left these checks open. It provides no current device or service result.

- **Devices and UI.** Actual iOS share delivery across account changes, Android widget and notification taps during bulk work, and widget save retries after rotation. Check visible results in Classic and Reimagined where applicable.
- **Live sync.** Activation with a remotely deleted note and conflict recovery on both providers. The opt-in [Firebase checkpoint](../runbooks/firebase-verification.md) was skipped.
- **Android lint.** Debug lint reported 29 warnings and no errors in that snapshot. Refresh with `./gradlew :androidApp:lintDebug` before quoting current counts.

See [coverage debt](../4-unit-tests/COVERAGE-DEBT.md) for limits of host evidence and [known issues](../known-issues.md) for user-facing workarounds.
