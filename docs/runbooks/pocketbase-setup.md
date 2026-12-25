# PocketBase setup

Use a **fresh, dedicated PocketBase 0.40.6** installation. Existing OpenTasks migrations 001–015 and a stock server do not implement the required sync API. Keep any existing installation and backups separate. These instructions need operator verification before production use.

## Operator setup

1. Obtain the [pinned PocketBase release](https://github.com/pocketbase/pocketbase/releases/tag/v0.40.6) for your host. Verify its integrity. Use a dedicated OS account and an empty directory with persistent, private storage.
2. Copy only [pb_migrations](../../pocketbase/fresh/pb_migrations) and [pb_hooks](../../pocketbase/fresh/pb_hooks) from this revision next to the executable. Keep the helper files alongside `opentasks.pb.js`. Never run this migration on a shared server. It locks generic access to the users collection too.
3. Apply migrations with `./pocketbase migrate up`. Start the service with `./pocketbase serve --http=127.0.0.1:8090`. Check the logs for migration or hook errors. Use the private admin interface to provision ordinary email/password users in `users`. Keep superuser access private. Do not put administrator credentials in the app.
4. Prefer a trusted HTTPS origin, for example `https://tasks.example.org`. Terminate TLS at a reverse proxy, preserve authorization headers, allow multipart requests larger than a 5 MiB image, and disable caching of private responses. Keep request bodies, tokens and private content out of logs. Expose the OpenTasks routes and the users password and refresh endpoints. Restrict administrative access separately.
5. Verify `GET /api/opentasks/v1/capabilities` at that exact origin returns protocol 1, target `0.40.6` and a stable 32-character instance ID after restart. This declares the package target. Verify the actual executable version separately. Review every upgrade against the [route bindings](https://github.com/pocketbase/pocketbase/blob/v0.40.6/plugins/jsvm/binds.go), transactions, file handling and [acceptance checks](sync-provider-verification.md).

## Update for habits

Back up the server, stop it, replace `pb_hooks` with this revision and restart. No migration is needed. Do this before installing an app version with habits. On Firebase, deploy `firebase/firestore.rules` instead.

## Connect a device

Choose **Connect a backend → PocketBase**, enter the server address with an optional port and choose **Test connection**. Check the destination before signing in. Paths, redirects and self-signed certificates without a trusted chain are unsupported. On iOS, allow local network access when connecting on a LAN. A private server may require your VPN while traveling.

For a trusted private network, you can enter an address such as `http://192.168.1.10:8090`. Read the warning and check **Allow HTTP for this server** before testing. Editing the address resets the checkbox. Once connected, background sync also uses HTTP. Anyone on the network path could read or change credentials, tasks and images. The same private IP can lead to another machine when you change networks. Use HTTPS whenever possible.

HTTP accepts private IPv4 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), unique local IPv6 (`fc00::/7`) and loopback (`127.0.0.0/8`, `[::1]`). OpenTasks maps HTTP `localhost` to `127.0.0.1` on the device running the app. To connect from a phone to a computer, expose only the required routes on the computer’s private interface and use its LAN IP. The loopback listener in step 3 alone cannot accept connections from another device. Use HTTPS for hostnames and public addresses.

An expired token requires sign-in to the original account. If the instance changed, stop and check the server and its backups. Changing the server requires a successful online sign-out first. Preserve the original server until all devices have synced and signed out.

## Data and recovery

The authenticated `POST /api/opentasks/v1/sync` handler derives ownership from the users record. Keep generic access locked. Preserve `ot_meta` (instance), `ot_accounts` (sequence and import state), `ot_records`, `ot_operations` (retry receipts) and `ot_images` with its private files. Plan storage for receipts and deletion markers. Never clear markers or receipts to free space.

Back up database and files together while writes are stopped. An in-place rollback can invalidate clients’ checkpoints and is unsupported. Lost files, an older sequence or a changed instance require investigation before reconnecting devices. Do not repoint a library to a fresh server. Follow [interrupted upload recovery](firebase-import-recovery.md) for a reservation.
