[Engineering Guide](README.md) / Operations

# Run and verify sync

Use the [shared sync and storage contract](../features/common/sync-and-storage.md) for account ownership, the ten collections, conflict handling and upload verification. For an existing installation, [identify the build and protect its data](../user-guide/getting-started.md) before upgrading.

| Job | Firebase | PocketBase |
| --- | --- | --- |
| Set up a new destination | [Project, billing, rules and indexes](../user-guide/sync/firebase-setup.md) | [Desktop trial and HTTPS hosting](../user-guide/sync/pocketbase-setup.md) |
| Connect a client | [Client settings and sign-in](../user-guide/sync/firebase-connect.md) | [Test the address and sign in](../user-guide/sync/pocketbase-connect.md) |
| Prepare an upgrade | [Deploy rules and verify access](../runbooks/firebase-verification.md) | [Check the package, backups and hooks](../runbooks/pocketbase-setup.md) |

- **Interrupted upload** · [Recover the original operation on either provider](../runbooks/firebase-import-recovery.md). For sign-in problems or conflicting edits, use [account recovery](../user-guide/sync/recovery.md).
- **Release** · Run the [shared provider checks](../runbooks/sync-provider-verification.md), including the [two-device scenarios](../runbooks/firebase-verification.md#exercise-two-devices). Record live results separately from [host verification](verification.md).
- **Legacy PocketBase** · The [historical migration records](history.md) describe an incompatible server. Preserve the old installation and backups. There is no in-app transfer to the current package or between providers.
