[User Guide](../README.md) / [Sync](README.md)

# Set up PocketBase for OpenTasks

If you have a server address and an account, [connect to PocketBase](pocketbase-connect.md). To run your own server, start with a private trial on one computer. Connecting a phone also requires an address the phone can reach. This walkthrough still needs confirmation on a live host.

> **Keep any existing installation and backups separate.** Use a fresh, dedicated PocketBase **0.40.6** with the OpenTasks files below. They restrict access even to the **users** collection. A stock server and the older migrations 001–015 are incompatible. Do not upgrade over a connected legacy copy or point it at this server. [Read the upgrade warning](recovery.md#previous-data-on-this-device).

## Prepare a private folder

This example uses an x86-64 Linux computer with `unzip`, a dedicated non-root user and private, persistent disk space. Run the commands one at a time in that user's terminal. Stop on any error. Ask a hosting helper if you need help with accounts, permissions or backups.

1. Get `pocketbase_0.40.6_linux_amd64.zip` and `checksums.txt` from the [PocketBase 0.40.6 release](https://github.com/pocketbase/pocketbase/releases/tag/v0.40.6). Save the ZIP as `~/Downloads/pocketbase.zip`. Run `sha256sum ~/Downloads/pocketbase.zip` and compare the result with the line for that archive in `checksums.txt`. Stop if you cannot verify the download.
2. Get the [fresh OpenTasks server files](../../../pocketbase/fresh) from the same development revision as the app. On GitHub, open that revision at the repository root and choose **Code** → **Download ZIP**. Extract the folder and name it `~/Downloads/OpenTasks`. Check that it contains `pocketbase/fresh`.
3. Create an empty folder. Stop if it already exists. Extract the program and check that it reports **0.40.6**.

   ```sh
   mkdir -m 700 "$HOME/opentasks-server"
   cd "$HOME/opentasks-server"
   unzip "$HOME/Downloads/pocketbase.zip" pocketbase
   ./pocketbase --version
   ```

4. Copy both folders next to the program. The migration sets up the database. The hooks handle OpenTasks requests.

   ```sh
   cp -R "$HOME/Downloads/OpenTasks/pocketbase/fresh/pb_migrations" .
   cp -R "$HOME/Downloads/OpenTasks/pocketbase/fresh/pb_hooks" .
   ```

5. Check that `pb_migrations` contains only [001_opentasks.js](../../../pocketbase/fresh/pb_migrations/001_opentasks.js). In `pb_hooks`, look for [opentasks.pb.js](../../../pocketbase/fresh/pb_hooks/opentasks.pb.js), [opentasks.js](../../../pocketbase/fresh/pb_hooks/opentasks.js) and [files.js](../../../pocketbase/fresh/pb_hooks/files.js). Stop if any are missing or other migrations are present.

## Start the server and create a user

1. In the server folder, apply the migration and start PocketBase. Leave this terminal open. Stop if the migration fails or the server reports a hook error.

   ```sh
   ./pocketbase migrate up
   ./pocketbase serve --http=127.0.0.1:8090
   ```

2. Keep PocketBase bound to `127.0.0.1` (loopback). Only programs on that computer can reach it directly. **Never open port 8090 to the network.** On a remote host, first open a private SSH tunnel from your own computer. Replace the login and host below, keep the tunnel open and use a free local port 8090.

   ```sh
   ssh -N -L 127.0.0.1:8090:127.0.0.1:8090 your-login@your-host
   ```

3. Use the private setup link shown at first start to create a superuser. Keep that link and password private. Return to the dashboard at `http://127.0.0.1:8090/_/` on the same computer or through the tunnel.
4. Open **Collections** → **users** → **New record**. Enter an email, a separate password and its confirmation. Choose **Create** and check that the user appears. Use only this ordinary account in OpenTasks. Leave the `ot_` collections and access rules alone.

## Try it on the same computer

Use a separate Desktop user profile and a test account with disposable data. Keep the account for your real local upload empty. If your server has no desktop, skip this trial. [Back up and restart](#back-up-and-restart), then [set up HTTPS](#connect-other-devices-over-https) before signing in from another device.

1. On Welcome, choose **Connect a backend** → **PocketBase**. Enter `http://127.0.0.1:8090` in **Server address**. HTTP is unencrypted. For this local trial, check **Allow HTTP for this server**, then choose **Test connection**.
2. Check the server on the sign-in form. Enter the ordinary user's **Email** and **Password** and choose **Sign in**. If the form never opens, check the version, files and terminal errors before continuing.
3. [Add a sample task](../tasks.md), open **Tasks** → **Settings** and select the **Sync** row. Wait for **Connected**. This checks the local connection only.
4. **Before changing addresses**, stay online and choose **Settings** → **Account** → **Logout**. Confirm **Logout** and wait for Welcome. This removes the local copy. If blocked, [finish pending work](recovery.md) first. OpenTasks treats HTTP and HTTPS as separate destinations.

## Back up and restart

1. In the same private browser, open `http://127.0.0.1:8090/api/opentasks/v1/capabilities`. Look for `protocol` 1 and `target` `0.40.6`. Note the 32-character `instance` value that identifies this server.
2. Wait for all updates to finish. Press **Ctrl+C** in the PocketBase terminal and wait for it to exit. Copy the entire private server folder to secure separate storage. Include `pb_data` so the database and image files stay together. Repeat regularly.
3. In `~/opentasks-server`, run `./pocketbase serve --http=127.0.0.1:8090` again. Reload the page and compare the `instance` value. Check that the same user remains in the dashboard. If either changed, stop and check the folder and backup before connecting.
4. For ongoing use, arrange for the server to stay running and restart after reboot. Have your helper review [PocketBase deployment guidance](https://pocketbase.io/docs/going-to-production/) for this pinned version. Never replace a running library with an older backup to clear an error.

## Connect other devices over HTTPS

Use Caddy on the **same host** to receive encrypted connections and forward only the four requests OpenTasks needs. You need a dedicated Linux host, a domain you control and permission to configure it. Follow the [Caddy 2 installation instructions](https://caddyserver.com/docs/install) for your distribution and use the [system service](https://caddyserver.com/docs/running#linux-service). Domain and hosting charges may apply.

1. Point your domain's DNS record at the host's public address. For this example, replace `tasks.example.org` with your own name everywhere. Check that the name resolves to this host and that ports 80 and 443 reach Caddy. Keep PocketBase on loopback and all administration private. If these conditions are missing, stop and ask a hosting helper.
2. On a new, dedicated Caddy installation, open `/etc/caddy/Caddyfile` with `sudoedit /etc/caddy/Caddyfile`. Replace the sample site with the following block. If Caddy already serves other sites, ask the host owner to add this site without disturbing them.

   ```caddyfile
   tasks.example.org {
       @capabilities {
           method GET
           path /api/opentasks/v1/capabilities
       }
       @accountAndSync {
           method POST
           path /api/opentasks/v1/sync /api/collections/users/auth-with-password /api/collections/users/auth-refresh
       }
       handle @capabilities {
           reverse_proxy 127.0.0.1:8090
       }
       handle @accountAndSync {
           reverse_proxy 127.0.0.1:8090
       }
       handle {
           respond 404
       }
   }
   ```

3. Save the file. Validate it, then reload Caddy only if validation succeeds.

   ```sh
   sudo caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
   sudo systemctl reload caddy
   ```

4. The [path matchers](https://caddyserver.com/docs/caddyfile/matchers) and [fallback block](https://caddyserver.com/docs/caddyfile/directives/handle) restrict what the [proxy](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy) passes through. Keep every other path blocked, including the dashboard, admin APIs and general record and file APIs. Preserve the request method, `Authorization` header and multipart bodies (images plus their details). Allow room for a 5 MiB image **plus** the rest of the request. Avoid redirects on these HTTPS routes. Keep private responses out of caches and passwords, tokens and request bodies out of logs.
5. Wait for [Caddy to obtain a trusted HTTPS certificate](https://caddyserver.com/docs/automatic-https). From the second device, open `https://tasks.example.org/api/opentasks/v1/capabilities` in a browser. Check that the response matches the private page, including `instance`. Stop on a certificate warning, a changed identity or any public access to administration.
6. If you want to upload a local library, create a separate empty user and [upload from the original device](devices-and-accounts.md#upload-a-local-library) first. Otherwise use your trial account. [Connect to PocketBase](pocketbase-connect.md) with **Server address** `https://tasks.example.org` and **Test connection**. Use the same ordinary account on both devices and [check a task and image](devices-and-accounts.md#check-a-task-and-image-on-two-devices).

**Private network only?** A helper can put a proxy with the same four restrictions on a trusted private IP. Keep PocketBase on loopback. [Read the HTTP risks and consent steps](pocketbase-connect.md#when-the-address-starts-with-http) before using an unencrypted address. A phone's `localhost` cannot reach your computer.
