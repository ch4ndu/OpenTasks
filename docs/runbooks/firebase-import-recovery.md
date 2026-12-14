# Recover an interrupted local upload

An upload reserves an empty Firebase or PocketBase account before writing the library. Other devices should wait while setup is in progress. A reservation can outlive the original device.

1. Keep the source installation, local files and stored credentials intact. Freeze other writes. Do not sign out, clear storage, reinstall or change the destination.
2. On the originating device, restore connectivity, reopen OpenTasks and retry the pending setup. Use the same account. Normal sync must stay blocked until the upload is verified.
3. If setup remains blocked, have the project owner compare the project ID, authenticated UID and operation ID with the importing document at `users/{uid}`. For PocketBase compare the full origin including the scheme, instance, user, import ID and source digest with the matching `ot_accounts` row. Check the expected local inventory against all eight collections, deletion markers and image objects. Protect account identifiers and file contents during diagnosis.
4. Resume only the original operation with a matching source. A lost response after finalization requires the same identity and complete inventory before adoption.
5. If the source was lost or anything differs, keep the reservation locked and preserve both copies. Use a separate fresh account for a new test. Never mark a partial account ready, remove a marker to allow a second upload, or treat elapsed time as proof of abandonment.
