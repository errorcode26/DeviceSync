import java.util.Properties

plugins {
    // Kotlin 2.1.0 bundles the Compose compiler at the same version.
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0"
}

val localProps = Properties().apply {
    val propsFile = rootProject.file("local.properties")
    if (propsFile.isFile) propsFile.inputStream().use { load(it) }
}
val githubClientId = (
    System.getenv("DEVICESYNC_GITHUB_CLIENT_ID")?.takeIf { it.isNotBlank() }
        ?: localProps.getProperty("DEVICESYNC_GITHUB_CLIENT_ID")
    )?.trim().orEmpty()
val escapedClientId = githubClientId.replace("\\", "\\\\").replace("\"", "\\\"")

// Integer version. Bump on every change that must reach a device.
version = 31

android {
    namespace = "com.devicesync"

    buildFeatures {
        buildConfig = true
        compose = true
    }

    defaultConfig {
        // Generated from the same value that stamps manifest.json, so the
        // diagnostic dialog reports exactly which build is installed.
        buildConfigField("int", "PLUGIN_VERSION", "${project.version}")
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$escapedClientId\"")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

dependencies {
    // Provided by the app at runtime; only needed to compile the suspend calls.
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.1")

    // Compose is provided by CloudStream at runtime. Compiling against the
    // AndroidX 1.7 line keeps this module on Kotlin 2.1.0 / compileSdk 35
    // while the app ships a newer Compose; the stable APIs used here keep
    // binary compatibility. The UI deliberately avoids Material3, whose
    // alpha APIs are the most likely thing to move under a plugin.
    compileOnly("androidx.compose.runtime:runtime:1.7.6")
    compileOnly("androidx.compose.ui:ui:1.7.6")
    compileOnly("androidx.compose.ui:ui-graphics:1.7.6")
    compileOnly("androidx.compose.ui:ui-text:1.7.6")
    compileOnly("androidx.compose.ui:ui-unit:1.7.6")
    compileOnly("androidx.compose.foundation:foundation:1.7.6")
    compileOnly("androidx.compose.foundation:foundation-layout:1.7.6")

    // Already present in the app; only used to intercept Back while the
    // full-screen overlay is open.
    compileOnly("androidx.activity:activity:1.9.3")

    // Provided by CloudStream at runtime; declared explicitly so standalone CI builds resolve them.
    compileOnly("com.fasterxml.jackson.core:jackson-databind:2.13.1")
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.13.1")
    testImplementation("com.squareup.okhttp3:okhttp:4.12.0")

    // The Compose compiler plugin is applied to every Kotlin source set, so
    // the unit-test compilation also needs the runtime on its classpath even
    // though the tests themselves are plain JVM code.
    testImplementation("androidx.compose.runtime:runtime:1.7.6")

    testImplementation("org.junit.jupiter:junit-jupiter-api:5.10.0")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.10.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.0")
}

cloudstream {
    authors = listOf("PluginAuthor")
    description = "Local network sync for installed plugins, watch history and bookmarks between devices."
    language = "en"

    // 0 while developing, 1 once ready for users to install.
    status = 1

    // Utility plugin: no video provider, only a settings entry.
    tvTypes = listOf("Others")

    iconUrl = "https://raw.githubusercontent.com/google/material-design-icons/master/png/action/sync/materialicons/48dp/2x/baseline_sync_black_48dp.png"

    // Uses Android Context and raw sockets, so it is not cross-platform.
    isCrossPlatform = false
    requiresResources = false
}
