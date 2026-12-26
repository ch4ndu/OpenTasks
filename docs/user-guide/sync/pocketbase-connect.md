[User Guide](../README.md) / [Sync](README.md)

# Connect to PocketBase

Ask the server owner for a trusted address such as `https://tasks.example.org` and your own email and password from the **users** collection. Never enter a superuser password in OpenTasks. If you run the server, [prepare PocketBase for OpenTasks](pocketbase-setup.md) first.

> If sign-in offers **Use without sync** or Settings shows **Connect to PocketBase**, you have the older flow. If you see **Replace server data?**, stop. Confirming can delete server data. For **Previous data on this device**, [preserve your old installation](recovery.md#previous-data-on-this-device). For **Sign in again**, [restore the original account](recovery.md#sign-in-again).

## Test the address and sign in

1. In the development build, choose **Connect a backend** → **PocketBase** on Welcome to open your account. If you already have a **Local only** library, use **Tasks** → **Settings** (gear) → **Sync** → **Connect a backend** → **PocketBase** to check an empty account for upload.
2. In **Server address**, enter the full address including `https://` and the port if one was supplied. Leave out `/_/`, `/api` and other paths. For an address starting with `http://`, [read the warning below](#when-the-address-starts-with-http) first.
3. Select **Test connection**. A successful check opens the sign-in form. Check **PocketBase server** before entering credentials. If the address is wrong, choose **Back**.
4. Enter **Email** and **Password** and select **Sign in**. From Welcome, wait for the library to open. From Settings, [review the upload](devices-and-accounts.md#upload-a-local-library). Once you select **Upload and connect**, you cannot cancel it.
5. From **Tasks**, open **Settings**. Under **Sync**, check the address and select **Sync**. Look for **Connected**. With a server reachable from both devices, [check a task and image on the second device](devices-and-accounts.md#check-a-task-and-image-on-two-devices).

## When the address starts with HTTP

HTTP leaves your password, tasks and images open to anyone who can read or change traffic along the way. This also applies to background sync. Prefer HTTPS. Use HTTP only for a same-computer trial or on a trusted private network with [restricted server access](pocketbase-setup.md#connect-other-devices-over-https).

- On the computer running PocketBase, `http://127.0.0.1:8090` reaches that computer. On a phone, `localhost` and `127.0.0.1` point to the phone itself.
- On a private network, ask the owner for the private address of the restricted proxy, such as `http://192.168.1.10:8080`. The same address can lead to another computer on a different network. Public addresses and hostnames other than `localhost` require HTTPS.
- If you accept the risk, check **Allow HTTP for this server** before **Test connection**. Editing the address clears your choice. Check it again only after verifying the address.

## If the test stops

Check your connection and any required VPN. On iOS, allow local network access for a private server. Ask the owner to check the certificate, exact address and OpenTasks server package. The app needs a direct connection without redirects. If the destination has changed, [stop and check the original server](recovery.md#sign-in-again).
