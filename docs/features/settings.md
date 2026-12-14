# Settings

## Overview

Settings centralizes Local only and Firebase account controls, app preferences, sync status, permissions, and import/export entry points.

## User Flow

Users can:

- Choose **Use without sync** without creating an account.
- In a configured build, sign in to Firebase or connect a local library to an empty account. Review the destination and local counts first. If the destination already has data, keep using the local library or try another account.
- Under **Sync → Review changes**, resolve conflicting values or recover a draft. The entry is available while changes are pending, even after dismissing the banner.
- Sync, switch accounts or log out when signed in. Finish pending work before switching or signing out.
- Change theme mode.
- Choose Classic or Reimagined interface. The installation preference defaults to Classic and does not switch accounts or duplicate data.
- Change text size.
- Check notification and exact reminder permission status.
- Check calendar permission status.
- Start calendar, ICS, or CSV imports.
- Export tasks to CSV or ICS.

## Technical Design

`SettingsViewModel` observes installation preferences through settings use cases and writes through Actions such as `TriggerSyncAction`, `SaveThemePreferenceAction`, and `SaveTextSizePreferenceAction`. Account identity, switching, and logout are supplied by `AuthViewModel`, which uses account UseCases and Actions rather than repositories.

Installation preferences live in Room. Each active cache has a binding and an epoch. Connecting a library first authenticates a candidate separately, checks the destination and reserves it only after confirmation. A confirmed upload can resume after interruption. A reserved or populated account cannot be replaced. Open an existing cloud account on a clean installation to leave a separate local library intact.

A previous PocketBase cache or an ambiguous installation stays blocked. Inspect the warning before choosing a device-only reset. Reset erases local records and files, including changes that never synced. It leaves the old server untouched.

Local-only mode has no manual Sync action, connection-error status, or network pull-to-refresh. Clear Local Data writes a durable transition before resetting Room and separately records pending attachment-file cleanup, so process death cannot remount a cleared cache as active.

Import dialogs are opened from Settings but handled by dedicated import ViewModels and actions. Export uses `GenerateCsvExportAction`, `GenerateIcsExportAction`, and platform `FileSaver` implementations.

## Shared Capabilities

- [Sync and Storage](common/sync-and-storage.md) for Firebase setup, sync behavior, migrations, and local data reset.
- [Import and Export](common/import-export.md) for calendar, ICS, CSV, and shared task intake.
- [Reminders](common/reminders.md) for notification and exact reminder permissions.

## Current Limitations

Account creation, invitations, password reset, account administration, shared tasks, and a discard-pending-data switch path are not supported. The project owner creates accounts in Firebase Authentication.
