[Provider operations](../engineering/operations.md) / PocketBase

# PocketBase setup and maintenance

Use a **fresh, dedicated PocketBase 0.40.6** installation. Stock PocketBase and OpenTasks migrations 001–015 lack the current sync API. Preserve any connected legacy client, its server and backups before installing a newer app. There is no in-app transfer. If you see **Replace server data?**, stop before confirmation.

The [setup walkthrough](../user-guide/sync/pocketbase-setup.md) covers a disposable Desktop trial, private administration and an HTTPS proxy. The checks below still require a live operator and clients.

## Install the server package

1. Obtain the [pinned executable](https://github.com/pocketbase/pocketbase/releases/tag/v0.40.6) for the host. Verify its integrity and version. Use a dedicated OS account and an empty directory with persistent private storage.
2. Copy [pb_migrations](../../pocketbase/fresh/pb_migrations) and [pb_hooks](../../pocketbase/fresh/pb_hooks) from the same revision beside the executable. Use only `001_opentasks.js` and all three hook files, `opentasks.pb.js`, `opentasks.js` and `files.js`. The migration locks generic access to `users` too. Never apply it on a shared server.
3. Run `./pocketbase migrate up`, then `./pocketbase serve --http=127.0.0.1:8090`. Stop on migration or hook errors. Keep the dashboard private. On a remote host, use a private administrative connection such as an SSH tunnel. Create ordinary email/password accounts in `users`. Never enter superuser credentials in OpenTasks.
4. Keep PocketBase on loopback. For another device, terminate TLS at a reverse proxy on a trusted origin such as `https://tasks.example.org`. Forward only the exact methods and paths below. Block every other route, including the dashboard and generic collection and file APIs.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/opentasks/v1/capabilities` | Check the package and server identity before sign-in |
| POST | `/api/collections/users/auth-with-password` | Sign in as an ordinary user |
| POST | `/api/collections/users/auth-refresh` | Renew the session |
| POST | `/api/opentasks/v1/sync` | Exchange owned records, operation receipts and images |

Preserve methods, authorization headers, JSON and multipart bodies. Allow room for a 5 MiB image plus multipart overhead. Disable caching of private responses. Keep request bodies, tokens and private content out of logs.

Check the capabilities response at the client origin before and after restart. Expect `protocol` 1, `target` `0.40.6` and the same 32-character `instance`. The target describes the hooks. Verify the binary separately. Review [route bindings](https://github.com/pocketbase/pocketbase/blob/v0.40.6/plugins/jsvm/binds.go), transactions, file handling and [provider checks](sync-provider-verification.md) before any upgrade.

## Connect a client

On a clean installation choose **Connect a backend → PocketBase**. Enter the origin with an optional port and choose **Test connection**. Confirm the destination before **Sign in**. Paths, redirects and untrusted certificates are unsupported. On iOS, allow local network access for a LAN connection. A private server may require a VPN when traveling. Follow [client setup](../user-guide/sync/pocketbase-connect.md) and verify a task and image from another device.

HTTP exposes credentials, tasks and images to interception or modification, including during background sync. For disposable loopback testing or a trusted private network, check **Allow HTTP for this server** before **Test connection**. Editing the address resets consent. Keep the same four-route restriction for LAN access. A private IP may reach a different machine on another network.

`canonicalPocketBaseOrigin` permits HTTP only for private IPv4 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), unique local IPv6 (`fc00::/7`) and loopback (`127.0.0.0/8`, `[::1]`). HTTP `localhost` maps to `127.0.0.1` on the client device. A phone needs a reachable proxy address. Use HTTPS for public addresses and other hostnames.

Keep the original server until every device has synced and signed out online. Do this before changing the address, port or scheme, including after a trial. A rejected session requires the original account. If the instance changed or the sequence regressed, stop and investigate.

## Backups and habit rollout

The authenticated sync handler derives ownership from the signed-in `users` record. Preserve `ot_meta` (instance), `ot_accounts` (sequence and import state), `ot_records`, `ot_operations` (retry receipts) and `ot_images` with its private files. Budget space for receipts and tombstones. Never prune these to free space.

1. Pause client writes and stop the service. Back up the database and files together. Preserve the matching binary, hooks and migration.

   Rehearse restoring the offline backup in an isolated, disposable directory. Use the matching PocketBase version, hooks, migration and private files. Never expose the copy, connect existing clients to it or roll back in place. Read the restored image files. Compare their bytes, the instance ID, each account’s sequence and the records with the original server’s state at backup time. Stop if anything differs or cannot be read.

2. For an existing **fresh-package** server adding habits, replace the complete `pb_hooks` directory with this revision before upgrading clients. No additional migration is needed. Old hooks reject the habit collections and can block sign-in and sync.
3. Restart and recheck the instance, sequence, sign-in and [shared sync contract](../features/common/sync-and-storage.md). Confirm habit checks and a task image on a second device.

An in-place rollback can invalidate client checkpoints and is unsupported. Investigate missing files or changed identity before reconnecting any client. Never redirect an existing library to a fresh server. For a stalled reservation, follow [upload recovery](firebase-import-recovery.md).
