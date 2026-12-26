[Engineering Guide](../engineering/README.md) / Tests

# Testing guidelines

Start with the smallest test that observes the outcome you changed. Use the [verification guide](../engineering/verification.md) to decide when to add a platform build, manual check or live provider check.

## Test framework

Use `kotlin.test` for assertions and annotations, `kotlinx-coroutines-test` for dispatchers and time, and Turbine for flow emissions. JVM tests use JUnit. The [version catalog](../../gradle/libs.versions.toml) tracks the libraries, including Ktor MockEngine and Kover.

## Running tests

Run from the repository root with [JDK 17 and the Gradle wrapper](../engineering/development.md). These host suites use test doubles for provider traffic.

```bash
# Portable and JVM tests
./gradlew :composeApp:jvmTest

# Android application-shell unit tests
./gradlew :androidApp:testDebugUnitTest

# One JVM test for duplicate submissions
./gradlew :composeApp:jvmTest --tests 'com.udnahc.opentasks.data.auth.QuickAddTaskViewModelTest.rapidButtonAndImeSubmissionsCreateOnlyOneTask'

# One Android worker test class
./gradlew :androidApp:testDebugUnitTest --tests 'com.udnahc.opentasks.data.sync.SyncWorkerTest'
```

If a filter finds no tests, check the package declaration, class, method and owning module. Confirm the intended cases ran in the task report under the module's `build/reports/tests/` directory. Record skipped tests separately.

## Test organization

| Source set | Good starting points |
| --- | --- |
| [Portable tests](../../composeApp/src/commonTest) | Parsers, time and recurrence, reminder identity, account and share state. `SyncServiceTest` exercises initial pull, ordering, failed dependencies and stale sessions. |
| [JVM tests](../../composeApp/src/jvmTest) | Room, migrations, sync adapters, Koin resolution, Actions, ViewModels and navigation helpers. `AccountUpgradeTest` covers legacy ownership. `ServerSeedExecutorTest` covers occupied accounts, changed files and interrupted uploads. |
| [Android shell tests](../../androidApp/src/test) | Worker policy, reminder rebuilding, widget boundaries and data selection. `SyncWorkerTest` covers local maintenance after network failure. |

## Writing tests

1. Choose the most portable source set that can exercise the contract. Use a `*Test.kt` file and `@Test` methods named for observable behavior.
2. Reuse fake repositories for domain and ViewModel tests. Control the clock and dispatcher. Assert successful and rejected actions, then cover relevant boundaries such as an empty input, cancellation, a stale result or a retry after partial failure.
3. For storage behavior, use a temporary Room database with the bundled SQLite driver. Reopen it to check durable state. Separate a failed transaction from a successful write followed by a reminder or sync warning.
4. For authentication, use the existing Ktor MockEngine helpers in [Firebase tests](../../composeApp/src/commonTest/kotlin/com/udnahc/opentasks/data/auth/FirebaseAccountAuthenticatorTest.kt) and [PocketBase tests](../../composeApp/src/commonTest/kotlin/com/udnahc/opentasks/data/auth/PocketBaseSessionTest.kt). Check the request, owner, credential lifecycle and handling of rejected or stale responses.

The [Firebase checkpoint](../../composeApp/src/jvmTest/kotlin/com/udnahc/opentasks/data/sync/FirebaseCheckpointTest.kt) is ignored by default. It requires separate approval and a disposable environment. Keep live service work out of routine host runs. See [coverage debt](COVERAGE-DEBT.md) before proposing a larger fixture.

## Coverage requirements

Run `./gradlew :composeApp:koverHtmlReport` for coverage-sensitive changes and inspect the affected branches in the HTML report. There is no numeric minimum. The [Kover filters](../../composeApp/build.gradle.kts) exclude UI, widget and dependency injection packages, generated resources, previews and selected platform and generated classes. Check those paths separately.

After the last Gradle command run `./gradlew --stop`. Continue with the [platform checks](../engineering/verification.md#exercise-the-affected-behavior) for the paths your tests cannot exercise.
