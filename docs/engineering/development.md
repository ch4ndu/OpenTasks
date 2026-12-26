[Engineering Guide](README.md) / Development

# Build OpenTasks from source

You can build and run the app without a backend, account or production signing key. The same app lets you choose Firebase or PocketBase at runtime.

> **Protect existing data before you run a build.** Use a separate test device, profile or Desktop user. Keep any connected legacy PocketBase installation, its server and backups intact. The development build upgrades the local database to Room 19. Never open an upgraded library with an older binary. Read [Before you install](../user-guide/getting-started.md) if you already use OpenTasks.

## Prepare the checkout

1. Open the repository root, which contains [`settings.gradle.kts`](../../settings.gradle.kts) and the Gradle wrapper. Set your shell and IDE Gradle JVM to JDK 17.
2. For Android, install Android Studio and Android SDK Platform 37. Select the SDK location in the IDE or set `sdk.dir` in your untracked root `local.properties`. The app compiles against API 37, targets API 36 and requires API 26 (Android 8.0) or later.
3. For iOS, use a Mac with Xcode and an iOS SDK that can build the 18.2 deployment target. The project defines ARM64 targets for device and simulator.
4. Allow the first build to download the wrapper distribution, plugins and dependencies. Run commands from the root. On Windows use `gradlew.bat` in place of `./gradlew`.

Compile the shared and Desktop Kotlin sources without launching the app.

```bash
./gradlew :composeApp:compileKotlinJvm
```

## Choose a platform

### Android

```bash
./gradlew :androidApp:assembleDebug
```

Find the APK in `androidApp/build/outputs/apk/debug/`. To run it from Android Studio, select the **androidApp** application and a test target, then choose **Run**. The `composeApp` Android target builds a library. Debug and release share the application ID, so keep your everyday installation separate.

### Desktop

Use a separate OS user for test data. Both the development launcher and packaged app use the same user's `~/.opentasks/` directory.

```bash
./gradlew :composeApp:run
```

If startup stops with `OpenTasks could not acquire the application instance lock.`, close any other OpenTasks window for that user and check access to the directory. Leave the lock file and database in place.

### iOS

1. Open [the Xcode project](../../iosApp/iosApp.xcodeproj) and select the **iosApp** scheme.
2. Choose an ARM64 destination. For a device, configure signing for the app and its share extension with the same App Group. See [iOS signing](release.md#ios).
3. Choose **Product → Build**. Xcode invokes `:composeApp:embedAndSignAppleFrameworkForXcode` for the static `ComposeApp` framework and embeds the share extension. Choose **Product → Run** on a test target to open the app.

If the framework step fails, check the Gradle output in Xcode and confirm that Xcode can find JDK 17. A Kotlin compile alone leaves Swift compilation, embedding and signing unchecked.

## Check the first launch

On a clean profile, look for **Get started** and **Connect a backend** on Welcome. To try local use, choose **Get started** and [create a first task](../user-guide/getting-started.md). To open an existing test account, choose **Connect a backend** directly and follow [the connection guide](../user-guide/sync/README.md).

The older **v1.2.0** tag shows **Use without sync** at sign-in and **Connect to PocketBase** in Settings. Both revisions can display 1.2.0. Stop at **Replace server data?** because confirmation can erase server records. For **Previous data on this device** or **Sign in again**, follow [account recovery](../user-guide/sync/recovery.md) before proceeding.

## Find the code to change

| Location | Responsibility |
| --- | --- |
| [Shared Kotlin](../../composeApp/src/commonMain/kotlin/com/udnahc/opentasks) and [Compose resources](../../composeApp/src/commonMain/composeResources) | Screens, navigation, ViewModels, domain operations, storage, sync, strings and images |
| [Android library](../../composeApp/src/androidMain) and [application](../../androidApp/src/main) | Platform services and previews in the library. Manifest, launcher, receivers, workers, widgets and Android resources in the application |
| [iOS bindings](../../composeApp/src/iosMain) and [Xcode host](../../iosApp) | UIKit bridge and native services in Kotlin. App lifecycle, signing and share extension in Xcode |
| [Desktop](../../composeApp/src/jvmMain) | Window, platform services, files and desktop resources |
| [Room schemas](../../composeApp/schemas) | Exported database history for migration review |
| [Firebase resources](../../firebase) and [PocketBase package](../../pocketbase/fresh) | Separately deployed rules, indexes and server code. See [provider operations](operations.md) |

## Change dependencies

Use the [version catalog](../../gradle/libs.versions.toml) for dependency versions, plugins and Android SDK levels. The [wrapper properties](../../gradle/wrapper/gradle-wrapper.properties) pin Gradle and its distribution checksum. Review Gradle, the Android Gradle plugin and Kotlin together.

The [root build](../../build.gradle.kts) declares shared plugins. The [shared module](../../composeApp/build.gradle.kts) and [Android shell](../../androidApp/build.gradle.kts) select plugins and dependencies for each target.

Keep updates small. Check the resolved production dependencies and compile each affected target. Keep Compose, Material 3 and RichEditor compatible, then check formatting after saving and reopening a note and a task description. Keep the Ktor clients and mock engine on the same bill of materials. See [dependency and lint policy](../ai/audit.md#phase-5-dependency-and-lint-policy).

## Prepare a contribution

Trace one change through [the architecture](../ARCHI.md) and follow the [implementation conventions](../ai/feature-implementation.md). Choose [verification steps](verification.md) for the behavior and target you changed. When you finish running Gradle, stop its daemons with `./gradlew --stop`.
