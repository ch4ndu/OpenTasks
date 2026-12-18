import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.JavaExec

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    alias(libs.plugins.jetbrains.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kover)
    alias(libs.plugins.room)
}

kotlin {
    jvmToolchain(17)

    android {
        namespace = "com.udnahc.opentasks.shared"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
        androidResources {
            enable = true
        }
    }
    
    listOf(
        iosArm64(),
        iosSimulatorArm64()
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            binaryOption("bundleId", "com.udnahc.opentasks.composeapp")
            isStatic = true
        }
    }
    
    jvm()
    
    sourceSets {
        androidMain.dependencies {
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.exifinterface)
            implementation(libs.koin.android)
            implementation(libs.ktor.client.okhttp)
        }
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)

            implementation(libs.androidx.navigation3.runtime)
            implementation(libs.jetbrains.navigation3.ui)
            implementation(libs.jetbrains.lifecycle.viewmodel.navigation3)
            implementation(libs.kotlinx.serialization.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.jetbrains.material3.adaptive.navigation3)
            api(libs.kmlog)

            // DateTime
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.coroutines.core)

            // Room
            implementation(libs.androidx.room.runtime)
            implementation(libs.androidx.sqlite.bundled)

            // Koin
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)

            // Rich Text Editor
            implementation(libs.richeditor.compose)
            // Pick up parser fixes beyond the version bundled by RichEditor.
            implementation(libs.markdown)

            // Keep sync clients and the test mock engine on the same Ktor version.
            implementation(project.dependencies.platform(libs.ktor.bom))
            implementation(libs.ktor.client.core)

            implementation(libs.slf4j.api)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.turbine)
            implementation(libs.ktor.client.mock)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        jvmMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutinesSwing)
            implementation(libs.logback.classic)
            implementation(libs.java.keyring)
        }
    }
}

dependencies {
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspIosArm64", libs.androidx.room.compiler)
    add("kspIosSimulatorArm64", libs.androidx.room.compiler)
    add("kspJvm", libs.androidx.room.compiler)
}

room {
    schemaDirectory("$projectDir/schemas")
}

compose.resources {
    publicResClass = true
}

kover {
    reports {
        filters {
            excludes {
                classes(
                    "*.BuildConfig",
                    "*.ComposableSingletons*",
                    "*.MainActivity",
                    "*.OpenTasksApplication",
                    "*.Platform*",
                    "*.Res",
                    "*.Res\$*",
                    "*.ThemeKt",
                    "*.SystemThemeKt",
                    "*.Preview*",
                    "*.PlatformModule*",
                    "*.AppModuleKt",
                    "*.AppDatabaseConstructor*",
                )
                packages(
                    "com.udnahc.opentasks.di",
                    "com.udnahc.opentasks.ui",
                    "com.udnahc.opentasks.ui.*",
                    "com.udnahc.opentasks.widget",
                    "com.udnahc.opentasks.widget.*",
                    "opentasks.composeapp.generated.resources",
                )
            }
        }
    }
}

compose.desktop {
    application {
        mainClass = "com.udnahc.opentasks.MainKt"

        buildTypes.release.proguard {
            configurationFiles.from(project.file("proguard-desktop-release.pro"))
            optimize.set(false)
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "OpenTasks"
            packageVersion = "1.2.0"
            macOS {
                bundleID = "com.udnahc.opentasks"
                iconFile.set(project.file("src/jvmMain/resources/opentasks-macos.icns"))
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>OpenTasks connects to the PocketBase server you choose on your local network to sync tasks and images.</string>
                    """.trimIndent()
                }
            }
            windows {
                iconFile.set(project.file("src/jvmMain/resources/ic_launcher.png"))
            }
            linux {
                packageName = "opentasks"
                iconFile.set(project.file("src/jvmMain/resources/ic_launcher.png"))
            }
        }
    }
}

// Both macOS DMGs consume the app image after Compose has signed it.
tasks.withType<AbstractJPackageTask>().configureEach {
    if (targetFormat == TargetFormat.AppImage && System.getProperty("os.name") == "Mac OS X") {
        val launcherScript = layout.projectDirectory.file("packaging/macos/set-launcher-uuid.py").asFile
        inputs.file(launcherScript)
        doLast {
            val app = destinationDir.get().asFile.resolve("${packageName.get()}.app")
            val process = ProcessBuilder("python3", launcherScript.absolutePath, app.absolutePath)
                .inheritIO().start()
            check(process.waitFor() == 0) { "Could not set the macOS launcher UUID for $app" }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    if (name == "run") {
        jvmArgs("-Dopentasks.dev.debug=true")
    }
}
