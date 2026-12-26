[Provider operations](../engineering/operations.md) / Release checks

# Sync provider release checks

These manual checks require operator access and test devices before distribution. Record the revision, platform, build variant and observed results without credentials or personal data. Compare results with the [shared sync contract](../features/common/sync-and-storage.md) and [account walkthrough](../user-guide/sync/devices-and-accounts.md).

## Prepare independent profiles

Use synthetic users A and B on [Firebase](firebase-verification.md) and a separate [PocketBase server](pocketbase-setup.md). Update Firestore rules and PocketBase hooks for habits before upgrading clients. Use the same unconfigured app build for all three modes. Check Classic and Reimagined on Android, iOS and Desktop. Verify **Get started** works offline. Use separate clean profiles for **Connect a backend**.

Keep original installations and backups intact. On disposable upgrade profiles, check that Local only survives and an unverified legacy cache stays blocked at **Previous data on this device**. Stop before **Start fresh on this device** or **Erase device data**. That reset permanently removes local records and files, including unsynced work.

## Check each provider

- **Firebase** · Exercise manual entry and JSON import, cancellation, invalid and ambiguous files, wrong-project keys, account lookup, token refresh and private storage rules. Repair a bound library with the original account and a rotated key. Pending edits and drafts must survive. Complete the [Firebase release cases](firebase-verification.md#release-checks).
- **PocketBase over HTTPS** · Use **Test connection**. Try an incompatible host, redirect, expired token, unavailable LAN, different instance and older server sequence. Verify a failed connection test never sends a password. Recheck after restart. Confirm generic APIs deny reads and writes. User B must have no access to A’s records, operation receipts or files.
- **PocketBase over HTTP** · On an isolated LAN, test a private IP behind the same route restrictions. Verify **Test connection** requires **Allow HTTP for this server**. Changing the IP or port must reset consent. Check the warning at sign-in, sync and restart. Reject public HTTP and HTTP hostnames except `localhost`. Verify HTTPS never falls back to HTTP.

## Repeat on both providers

1. Run the [two-device scenarios](firebase-verification.md#exercise-two-devices). Include same-field review, deletion during an offline edit with image recovery, repeated completion, page boundaries with tied timestamps and a lost commit reply. Check convergence and one history entry per completed occurrence. Try a valid image, an oversized image and interrupted upload, download and cleanup. Open the image on the receiving device.
2. From **Settings → Sync → Connect a backend**, preview a local library. Try a populated account, a tombstone-only account and simultaneous claims. Verify both copies remain separate and the losing device stays local. Interrupt the winning upload, restart and [resume on that device](firebase-import-recovery.md). Verify all ten collections, including habits and habit checks, and compare file bytes before normal sync resumes.
3. Confirm pending reviews or uploads block **Logout** and **Switch account**. Resolve, sync and switch within the same backend. After online logout, connect the other provider. Reuse matching record and account IDs where possible. Old widgets, editors, notifications, background sync, private images, drafts and credentials must have no effect on the new library.
4. On a separate disposable Local only profile, check that a deliberate **Clear local data** forgets the last backend settings. This permanently deletes the local library. Never use it to troubleshoot a failed sync.

## Before distribution

Repeat on [release artifacts](../engineering/release.md), including minified builds. Review permissions, billing, data disclosure and support instructions. In Play Console supply [review access](https://support.google.com/googleplay/android-developer/answer/15748846?hl=en) with English instructions, working demo destinations, reusable synthetic credentials and access from outside your network. Keep reviewer access separate from real user data.
