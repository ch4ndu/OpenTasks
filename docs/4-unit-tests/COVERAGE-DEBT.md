[Engineering Guide](../engineering/README.md) / [Tests](TESTING.md) / Coverage debt

# Coverage debt

These gaps need evidence beyond the [host suites](TESTING.md). Record individual runs in [verification](../engineering/verification.md). Retire a gap when a focused, maintainable test or an agreed equivalent check covers the risk. Get separate approval before adding a platform host or persistent server fixture.

## iOS share extension and app

`SharedTaskPayloadTest` exercises readiness, stale account rejection and one review at a time. It cannot exercise `NSItemProvider` completion order, extension alerts, protected App Group files or interruptions between [the native claim](../../iosApp/Shared/ShareHandoffStore.swift) and [app delivery](../../iosApp/iosApp/SharedTaskURLHandler.swift).

An extension and app check needs to cover these cases.

- Cancel before **Save**. Save with the app closed, queue several items and check oldest-first delivery. Try signed out, then open a library.
- Save and cancel a task. Confirm and dismiss a calendar import. Background the app during a claim and again during each open review. A stale claim must never reach another account. An established review should survive ordinary resume.
- Change accounts during a claim. Interrupt the process before and after publication. Check for duplicate delivery, expired items after 24 hours, a full queue, and feedback and retry after an App Group write failure.
- Distinguish ambiguous ownership from a corrupt journal. Retain the original content and follow [share recovery guidance](../known-issues.md). Expiry cannot repair a malformed journal.

## Android content providers

`FileContractTest` covers byte limits and malformed UTF-8. `SharedTaskPayloadTest` covers stale account and host changes. A focused Android `ContentResolver` check still needs a provider with misleading size metadata, a cancelled stream and a late result after the receiving request changes. Check that the app rejects oversized or stale input without opening an editor.

## macOS Calendar

`JvmProcessRunnerTest` covers output, nonzero exit, timeout, cancellation, overflow and child termination. On macOS, passive permission checks return `NOT_DETERMINED` without opening Calendar or prompting for access. To exercise JavaScript for Automation (JXA), open **Settings → Import → Import from Calendar**, choose a range containing a test event and select **Import**. With access denied, check that the error directs you to System Settings. With access allowed, verify the imported task’s dates against the event.

## Live Firebase and PocketBase

MockEngine, Room and session tests cover client requests, conditional writes, recovery and owner checks. They cannot establish deployed rules, hook compatibility, file access or concurrent behavior on a real service. The opt-in Firebase checkpoint is separate from ordinary JVM coverage.

Use [both provider procedures](../runbooks/sync-provider-verification.md) with approved test accounts and isolated data. Check access isolation, concurrent claims on an empty account, interruption and resume, deleted-note activation, conflict recovery and opening an image on a second device. Keep the gap open for any unexercised provider or client platform.

## iOS simulator deployment warning

An earlier native link reported that bundled `libicu.icudtl_dat.o` targeted iOS Simulator 18.5 while the project targeted 18.2. Recheck the linker output with the current toolchain. Keep 18.2 unless a separate compatibility decision changes it. Avoid patching generated binaries or changing tool versions solely to hide the warning. Retire this entry when the upstream artifact no longer triggers it or a reviewed target change resolves it.

See [outstanding device and provider checks](../engineering/verification.md#verification-still-needed) before release.
