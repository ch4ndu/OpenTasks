[Engineering Guide](README.md) / Release

# Prepare a release

Start with a known source revision, the [development prerequisites](development.md) and separate test profiles. Record the revision alongside every artifact. A version label alone cannot identify this build.

## Check compatibility before rollout

The development build has **Get started** and **Connect a backend** on Welcome. The **v1.2.0** tag has **Use without sync** at sign-in and **Connect to PocketBase** in Settings. Stop at **Replace server data?** on that tag. Confirmation can delete server data.

1. Preserve legacy installations, servers and backups. There is no in-app transfer from legacy PocketBase or between providers. Test upgrades on disposable copies. Room 19 adds habits and checks. Keep older binaries away from upgraded databases.
2. Coordinate [provider updates](operations.md) **before** distributing a build with habits. For Firebase, apply the current [Firestore rules](../../firebase/firestore.rules) and check the [Storage rules](../../firebase/storage.rules) and [index exemptions](../../firebase/firestore.indexes.json) against the [Firebase procedure](../runbooks/firebase-verification.md).
3. For PocketBase, use the [dedicated 0.40.6 package](../runbooks/pocketbase-setup.md). On an existing compatible installation, pause client writes and stop PocketBase. [Back up the database and files together](../runbooks/pocketbase-setup.md#backups-and-habit-rollout). Replace the entire [hook directory](../../pocketbase/fresh/pb_hooks), restart PocketBase and recheck the instance, sequence and sign-in before upgrading clients. The habits update needs no new server migration. A stock server or legacy migrations 001–015 cannot serve this client.
4. Run the [provider release checks](../runbooks/sync-provider-verification.md) against the candidate artifacts. Include all ten collections and an image opened on a second device. Keep the original stores available if a check fails.

## Check versions and identifiers

The development sources still declare 1.2.0 on all three platforms. Android uses version code 3 and iOS uses build 3. Review each location separately when preparing a release. Changing a Git tag will leave these values unchanged.

| Product | Version source | Identity to preserve |
| --- | --- | --- |
| Android | [Application build](../../androidApp/build.gradle.kts) · `versionCode`, `versionName` | `com.udnahc.opentasks`, signing identity and manifest component names |
| iOS app and share extension | [Xcode configuration](../../iosApp/Configuration/Config.xcconfig) · `CURRENT_PROJECT_VERSION`, `MARKETING_VERSION` | Provisioned bundle IDs, App Group, URL scheme and background task identifier |
| Desktop | [Desktop distribution block](../../composeApp/build.gradle.kts) · `packageVersion` | OpenTasks package name, Linux `opentasks`, macOS bundle ID `com.udnahc.opentasks` and per-user data location |

## Android

The release variant uses optimized R8 minification and resource shrinking. Signing depends on four external inputs. For each input a nonblank Gradle property takes precedence over its environment fallback.

| Gradle property | Environment fallback |
| --- | --- |
| `opentasks.android.signing.storeFile` | `OPENTASKS_ANDROID_KEYSTORE_PATH` |
| `opentasks.android.signing.storePassword` | `OPENTASKS_ANDROID_KEYSTORE_PASSWORD` |
| `opentasks.android.signing.keyAlias` | `OPENTASKS_ANDROID_KEY_ALIAS` |
| `opentasks.android.signing.keyPassword` | `OPENTASKS_ANDROID_KEY_PASSWORD` |

- With **all four inputs**, Gradle uses the supplied keystore. Use an absolute path or one relative to `androidApp/`. Keep the keystore and values outside the repository and logs.
- With **no inputs**, Gradle uses the debug key for local release testing. **Do not distribute that APK.** Shrinking still runs.
- With **only some inputs**, Gradle stops during configuration and names the missing inputs. Complete the set for production or remove the partial configuration for a local build.

```bash
./gradlew :androidApp:assembleRelease
```

Inspect the APK in `androidApp/build/outputs/apk/release/`. Check its version and signer against the intended distribution identity. Exercise the minified app, including database startup, sync and widget entry points. Add rules to [the Android R8 file](../../androidApp/proguard-rules.pro) only for a demonstrated failure.

## iOS

1. Open the [Xcode project](../../iosApp/iosApp.xcodeproj) and select **iosApp**. Keep iOS 18.2 as the deployment target for the app and **ShareExtension**.
2. Check the team, bundle IDs and provisioning profiles for both targets. Both [app entitlements](../../iosApp/iosApp/iosApp.entitlements) and [extension entitlements](../../iosApp/ShareExtension/ShareExtension.entitlements) need `group.com.udnahc.opentasks`. The static framework's ID, `com.udnahc.opentasks.composeapp`, belongs to the shared code.
3. Select a device build destination and choose **Product → Archive**. Inspect the archive for the embedded extension, matching versions and expected signing. Check [Info.plist](../../iosApp/iosApp/Info.plist) for the URL scheme, local network declaration and permitted background task. The background mode is `fetch`.
4. On an authorized test installation, check share delivery, notification actions and background refresh. Record archive validation and distribution separately.

## Desktop

Build each native installer on its target OS with a JDK for the intended architecture. The release build uses ProGuard shrinking with optimization disabled. The [desktop rules](../../composeApp/proguard-desktop-release.pro) preserve Room implementations, SQLite native bindings and the logging provider.

| Host | Release task | Artifact |
| --- | --- | --- |
| macOS | `./gradlew :composeApp:packageReleaseDmg` | DMG under `composeApp/build/compose/binaries/main-release/dmg/` |
| Windows | `gradlew.bat :composeApp:packageReleaseMsi` | MSI |
| Linux | `./gradlew :composeApp:packageReleaseDeb` | DEB |

Use Python 3 and the Xcode Command Line Tools on macOS. The [launcher helper](../../composeApp/packaging/macos/set-launcher-uuid.py) gives OpenTasks a distinct UUID so macOS can identify the app for Local Network permissions. It renews only an ad hoc signature and refuses to overwrite a certificate signature. The build leaves the DMG unsigned and unnotarized. For Developer ID distribution, set the UUID before certificate signing and notarization.

For macOS packaging changes, build both app images with the same JDK.

```bash
./gradlew :composeApp:createDistributable :composeApp:createReleaseDistributable
```

Use `dwarfdump --uuid` on both launchers. Their UUIDs must match each other and differ from the stock `jpackage` launcher. Check the PocketBase local network description in each app's plist. Run `codesign --verify --deep --strict` with each app bundle path.

## Hand off the candidate

Launch each candidate in a separate test profile. Save a task, reopen the app and check its attachment. Follow the relevant [platform and provider scenarios](verification.md). Stop distribution if identity, upgrades, access isolation or data recovery fail.

Record build, signing, runtime and publication results separately for each artifact. The [Verify workflow](../../.github/workflows/verify.yml) builds a debug APK and does not publish installers.

Finish Gradle work with `./gradlew --stop`. For previous versions, see [release history](history.md).
