import com.android.build.api.variant.BuildConfigField
import io.gitlab.arturbosch.detekt.Detekt
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.detekt)
}

// Same signing as :app, which the Wear Data Layer and Play require of a watch app sharing the phone app's id.
val keystoreProperties by lazy {
    val keystorePropertiesFile = rootProject.file("keystore.properties")
    val keystoreProperties = Properties()

    if (keystorePropertiesFile.exists()) {
        keystoreProperties.load(FileInputStream(keystorePropertiesFile))
    } else {
        keystoreProperties["storeFile"] = System.getenv("KEYSTORE_FILE") ?: ""
        keystoreProperties["storePassword"] = System.getenv("KEYSTORE_PASSWORD") ?: ""
        keystoreProperties["keyAlias"] = System.getenv("KEY_ALIAS") ?: ""
        keystoreProperties["keyPassword"] = System.getenv("KEY_PASSWORD") ?: ""
    }

    keystoreProperties
}

apply(from = rootProject.file("gradle/bitkit-env.gradle.kts"))

@Suppress("UNCHECKED_CAST")
val sparkBuildConfig = extra["bitkitSparkBuildConfig"] as (String?) -> Map<String, Pair<String, Provider<String>>>

// The watch app shares the phone app's application id, so the two must never use the same version code. The watch's
// code is this offset plus the phone's code times 100 plus wearVersionPatch, and its name is the phone's;
// docs/wear.md has the scheme.
val wearVersionCodeOffset = 1_000_000_000

// Raise by one for a watch release that keeps the phone's version code, since Play takes each version code once.
// Set back to 0 when the phone's version code moves.
val wearVersionPatch = 0

// Mainnet on the watch, for the Play testing track (WEAR_MAINNET=true in release-wear.yml). Off unless set, so a
// local or CI build opens no mainnet wallet; with it on, the mainnet flavor carries the Breez API
// key and the other flavors stay as they are.
val isWearMainnetEnabled = providers.environmentVariable("WEAR_MAINNET")
    .orElse(providers.gradleProperty("WEAR_MAINNET"))
    .map {
        it.toBooleanStrictOrNull() ?: throw GradleException("WEAR_MAINNET must be 'true' or 'false', not '$it'.")
    }
    .orElse(false)
    .get()
val phoneBuildScript = providers
    .fileContents(rootProject.layout.projectDirectory.file("app/build.gradle.kts"))
    .asText
    .get()

fun phoneVersion(name: String, value: String): String {
    val match = Regex("""^\s*$name\s*=\s*$value\s*$""", RegexOption.MULTILINE).find(phoneBuildScript)
    return requireNotNull(match) { "Unable to read '$name' from app/build.gradle.kts." }.groupValues[1]
}

// The locales :app ships, in the Android resource qualifier format for androidResources.localeFilters.
val androidLocales = listOf(
    "en", "ar", "b+es+419", "ca", "cs", "de", "el", "es", "es-rES", "fr", "it", "nl", "pl", "pt", "pt-rBR", "ru"
)

// Tasks of this module that package an app bundle: bundle* and the bundle-built universal APK.
val isBuildingBundle = gradle.startParameter.taskNames
    .map { it.removePrefix(":") }
    // A project part may be abbreviated (`:a:bundleDevRelease`), as Gradle allows.
    .filter { project.path.removePrefix(":").startsWith(it.substringBeforeLast(':', "")) }
    .any {
        val name = it.substringAfterLast(':')
        name.startsWith("bundle") || name.endsWith("UniversalApk")
    }

val requestedNdkVersion = providers.environmentVariable("NDK_VERSION").orNull?.takeIf { it.isNotBlank() }

android {
    namespace = "to.bitkit.wear"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    requestedNdkVersion?.let { ndkVersion = it }
    defaultConfig {
        applicationId = "to.bitkit"
        minSdk = 34
        targetSdk = 36
        val phoneVersionCode = phoneVersion("versionCode", """(\d+)""").toInt()
        require(wearVersionPatch in 0..99) { "wearVersionPatch must be 0 to 99, not $wearVersionPatch." }
        // Play's largest version code is 2 100 000 000.
        require(phoneVersionCode < 11_000_000) { "The phone's version code $phoneVersionCode leaves no watch code." }
        versionCode = wearVersionCodeOffset + phoneVersionCode * 100 + wearVersionPatch
        val phoneVersionName = phoneVersion("versionName", """"([^"]+)"""")
        versionName = if (wearVersionPatch == 0) phoneVersionName else "$phoneVersionName-wear.$wearVersionPatch"
    }

    flavorDimensions += "network"
    productFlavors {
        create("dev") {
            dimension = "network"
            applicationIdSuffix = ".dev"
            resValue("string", "app_name", "Bitkit Regtest")
            manifestPlaceholders["app_icon"] = "@mipmap/ic_launcher_regtest"
            manifestPlaceholders["app_icon_round"] = "@mipmap/ic_launcher_regtest_round"
        }
        create("mainnet") {
            dimension = "network"
            applicationIdSuffix = ""
            resValue("string", "app_name", "Bitkit")
            manifestPlaceholders["app_icon"] = "@mipmap/ic_launcher_orange"
            manifestPlaceholders["app_icon_round"] = "@mipmap/ic_launcher_orange_round"
        }
        create("tnet") {
            dimension = "network"
            applicationIdSuffix = ".tnet"
            resValue("string", "app_name", "Bitkit Testnet")
            manifestPlaceholders["app_icon"] = "@mipmap/ic_launcher_testnet"
            manifestPlaceholders["app_icon_round"] = "@mipmap/ic_launcher_testnet_round"
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("app/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val keystoreFile = keystoreProperties.getProperty("storeFile").takeIf { it.isNotEmpty() }
                ?.let { rootProject.file(it) }
            storeFile = if (keystoreFile?.exists() == true) keystoreFile else null
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            ndk {
                // noinspection ChromeOsAbiSupport
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
            ndk {
                debugSymbolLevel = "FULL"
                // noinspection ChromeOsAbiSupport
                abiFilters += listOf("armeabi-v7a", "arm64-v8a")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }
    androidResources {
        @Suppress("UnstableApiUsage")
        localeFilters.addAll(androidLocales)
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
    splits {
        abi {
            // AGP cannot shrink resources for an app bundle while it also builds split APKs
            // (https://issuetracker.google.com/402800800), and a bundle is split by Play anyway.
            isEnable = !isBuildingBundle
            reset()
            // x86_64 only for the emulator
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true // mockito
            isIncludeAndroidResources = true // robolectric
            all { it.maxHeapSize = "1g" }
        }
    }
    lint {
        abortOnError = true
        warningsAsErrors = true
        disable += setOf(
            // Version bumps are handled by dependency updates, translations by the localization flow.
            "GradleDependency",
            "NewerVersionAvailable",
            "AndroidGradlePluginVersion",
            "MissingTranslation",
            // targetSdk bumps are planned work; this check would fail CI on every new SDK release.
            "OldTargetApi",
            // Copy style is set by the designs.
            "TypographyEllipsis",
            "TypographyDashes",
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
        allWarningsAsErrors = true
        freeCompilerArgs.addAll(
            listOf(
                // Kotlin 2.5 reports ignored results by default, which allWarningsAsErrors turns into errors.
                "-Xreturn-value-checker=disable",
                // Library deprecations stay visible without breaking the build.
                "-Xwarning-level=DEPRECATION:warning",
            )
        )
    }
}

androidComponents {
    onVariants { variant ->
        val buildConfigFields = requireNotNull(variant.buildConfigFields) {
            "buildFeatures.buildConfig must stay enabled for '${variant.name}'."
        }
        val isMainnetOn = isWearMainnetEnabled && variant.flavorName == "mainnet"
        // The watch runs no on-chain wallet, so it reads no Esplora URL.
        sparkBuildConfig(variant.flavorName).filterKeys { it != "ESPLORA_URL" }.forEach { (name, field) ->
            // Regtest needs no Breez API key, so the key stays out of every build but a mainnet one with mainnet on.
            val value = if (name == "BREEZ_API_KEY" && !isMainnetOn) provider { "\"\"" } else field.second
            buildConfigFields.put(name, value.map { BuildConfigField(type = field.first, value = it, comment = null) })
        }
        buildConfigFields.put(
            "IS_MAINNET_ENABLED",
            BuildConfigField(type = "boolean", value = isMainnetOn.toString(), comment = null),
        )
    }
}

configurations.configureEach {
    // Hilt 2.61 brings a kotlin-metadata-jvm that cannot read Kotlin 2.5 classes; see google/dagger#5415.
    resolutionStrategy.force(libs.kotlin.metadata.jvm)
}

dependencies {
    implementation(libs.jna) { artifact { type = "aar" } }
    implementation(platform(libs.kotlin.bom))
    implementation(libs.core.ktx)
    implementation(libs.core.splashscreen)
    implementation(libs.activity.compose)
    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.bitkit.core)
    implementation(libs.zxing)
    implementation(libs.breez.sdk.spark) { exclude(group = "net.java.dev.jna", module = "jna") }
    // Read-only import of the phone's settings backup; see docs/wear.md, Settings sync.
    implementation(libs.vss.client)
    // Lifecycle
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.process)
    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.compose.ui.test.junit4)
    // Wear
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.navigation)
    implementation(libs.wear.tooling.preview)
    // Phone link: the shared protocol (which brings BouncyCastle for HKDF) and the Wear Data Layer that carries it.
    implementation(project(":wearlink"))
    implementation(libs.play.services.wearable)
    // The debug socket carrier and the in-process fakes; no release variant depends on them.
    debugImplementation(testFixtures(project(":wearlink")))
    testImplementation(testFixtures(project(":wearlink")))
    // Tile
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.material3)
    implementation(libs.concurrent.futures.ktx)
    // Hilt - DI
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    implementation(libs.hilt.navigation.compose)
    // Ktor - Networking
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    // Test
    testImplementation(libs.test.kotlin)
    testImplementation(libs.test.coroutines)
    testImplementation(libs.test.junit)
    testImplementation(libs.test.mockito.kotlin)
    testImplementation(libs.test.robolectric)
    testImplementation(libs.test.turbine)
    detektPlugins(libs.detekt.formatting)
    detektPlugins(libs.detekt.compose.rules)
}

tasks.withType<Detekt>().configureEach {
    reports {
        html.required.set(true)
        sarif.required.set(true)
        md.required.set(false)
        txt.required.set(false)
        xml.required.set(false)
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events(TestLogEvent.FAILED, TestLogEvent.PASSED, TestLogEvent.SKIPPED)
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
    // JDK 21+ prints warnings when ByteBuddy loads a dynamic Java agent during tests.
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}
