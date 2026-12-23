import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.BuiltArtifactsLoader
import com.android.build.api.variant.FilterConfiguration
import io.gitlab.arturbosch.detekt.Detekt
import org.gradle.api.artifacts.MinimalExternalModuleDependency
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.stability.analyzer)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt.android)
    alias(libs.plugins.google.services)
    alias(libs.plugins.room)
    alias(libs.plugins.detekt)
}

// https://developer.android.com/studio/publish/app-signing#secure-key
// Init keystoreProperties variable from keystore.properties file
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
val localProp = extra["bitkitLocalProp"] as (String) -> Provider<String>

@Suppress("UNCHECKED_CAST")
val envFlag = extra["bitkitEnvFlag"] as (String, Boolean) -> Provider<String>

@Suppress("UNCHECKED_CAST")
val sparkBuildConfig = extra["bitkitSparkBuildConfig"] as (String?) -> Map<String, Pair<String, Provider<String>>>

// Tasks of this module that package an app bundle: bundle*, the AAB copy and the bundle-built universal APK.
val isBuildingBundle = gradle.startParameter.taskNames
    .map { it.removePrefix(":") }
    // A project part may be abbreviated (`:a:bundleDevRelease`), as Gradle allows.
    .filter { project.path.removePrefix(":").startsWith(it.substringBeforeLast(':', "")) }
    .any {
        val name = it.substringAfterLast(':')
        name.startsWith("bundle") || name.startsWith("collectBitkitBundle") || name.endsWith("UniversalApk")
    }

// Android resource qualifier format for androidResources.localeFilters
val androidLocales = listOf(
    "en", "ar", "b+es+419", "ca", "cs", "de", "el", "es", "es-rES", "fr", "it", "nl", "pl", "pt", "pt-rBR", "ru"
)
// BCP 47 format for BuildConfig.LOCALES (used with Locale.forLanguageTag())
val bcp47Locales = listOf(
    "en", "ar", "es-419", "ca", "cs", "de", "el", "es", "es-ES", "fr", "it", "nl", "pl", "pt", "pt-BR", "ru"
)
val e2eLocalHostEnv = providers.environmentVariable("E2E_LOCAL_HOST").orElse("10.0.2.2")
val e2eHomegateUrlEnv = providers.environmentVariable("E2E_HOMEGATE_URL")
    .orElse(e2eLocalHostEnv.map { "http://$it:6288" })
val e2eHomeserverPubkyEnv = providers.environmentVariable("E2E_HOMESERVER_PUBKY").orElse("")
val e2eHomegateOverrideEnv = providers.environmentVariable("E2E_HOMEGATE_URL").orElse("")
val pubkySwapsRoutesEnv = envFlag("PUBKY_SWAPS_ROUTES", false)
val pubkySwapsProvidersEnv = providers.environmentVariable("PUBKY_SWAPS_PROVIDERS").orElse("")
val paykitUiDisabledEnv = envFlag("PAYKIT_UI_DISABLED", false)
val trezorBridgeEnv = localProp("TREZOR_BRIDGE").map { it.toBoolean().toString() }.orElse("false")
val trezorBridgeUrlEnv = localProp("TREZOR_BRIDGE_URL").orElse("http://10.0.2.2:21325")
val jadeEmulatorEnv = localProp("JADE_EMULATOR").map { it.toBoolean().toString() }.orElse("false")
val jadeEmulatorUrlEnv = localProp("JADE_EMULATOR_URL").orElse("10.0.2.2:30121")
val requestedNdkVersion = providers.environmentVariable("NDK_VERSION").orNull?.takeIf { it.isNotBlank() }
val androidTestAnnotationPackage = "to.bitkit.test.annotations"
val androidTestTaskPrefix = "connectedDevDebug"
val androidTestTaskSuffix = "AndroidTest"
val baseAndroidTestTaskName = "$androidTestTaskPrefix$androidTestTaskSuffix"
val androidTestAnnotationNames = file("src/androidTest/java/to/bitkit/test/annotations")
    .listFiles()
    ?.mapNotNull { file ->
        file.nameWithoutExtension.takeIf {
            file.isFile &&
                file.extension == "kt"
        }
    }
    ?.sorted()
    .orEmpty()
val requestedTaskNames = gradle.startParameter.taskNames.map { it.substringAfterLast(":") }

fun androidTestTaskName(annotationName: String): String {
    return "$androidTestTaskPrefix$annotationName$androidTestTaskSuffix"
}

fun isTaskNameAbbreviation(taskName: String, fullTaskName: String): Boolean {
    if (taskName.isEmpty() || taskName == fullTaskName) return false
    return fullTaskName.startsWith(taskName) ||
        taskName.any { it.isUpperCase() } &&
        taskName.isSubsequenceOf(fullTaskName)
}

fun String.isSubsequenceOf(value: String): Boolean {
    var searchIndex = 0
    for (char in this) {
        searchIndex = value.indexOf(char, startIndex = searchIndex)
        if (searchIndex == -1) return false
        searchIndex++
    }
    return true
}

val androidTestTaskNames = androidTestAnnotationNames.map { androidTestTaskName(it) }
val requestedBaseAndroidTestTaskNames = requestedTaskNames.filter { taskName ->
    taskName == baseAndroidTestTaskName ||
        isTaskNameAbbreviation(taskName, baseAndroidTestTaskName)
}
val abbreviatedAndroidTestTaskNames = requestedTaskNames.filter { taskName ->
    taskName !in requestedBaseAndroidTestTaskNames &&
        taskName !in androidTestTaskNames &&
        androidTestTaskNames.any { isTaskNameAbbreviation(taskName, it) }
}
require(abbreviatedAndroidTestTaskNames.isEmpty()) {
    "Use full generated Android test lane task names. Abbreviated lane tasks are unsupported: " +
        abbreviatedAndroidTestTaskNames.joinToString(", ")
}
val requestedAndroidTestAnnotationTaskNames = requestedTaskNames.filter { taskName ->
    taskName in androidTestTaskNames
}
require(requestedBaseAndroidTestTaskNames.isEmpty() || requestedAndroidTestAnnotationTaskNames.isEmpty()) {
    "Do not combine '$baseAndroidTestTaskName' with generated Android test lane tasks. Requested lanes: " +
        requestedAndroidTestAnnotationTaskNames.joinToString(", ")
}
require(requestedAndroidTestAnnotationTaskNames.size <= 1) {
    "Run only one generated Android test lane per Gradle invocation. Requested lanes: " +
        requestedAndroidTestAnnotationTaskNames.joinToString(", ")
}
val requestedAndroidTestAnnotationTask = requestedAndroidTestAnnotationTaskNames.singleOrNull()
val requestedAndroidTestAnnotationTaskName = requestedAndroidTestAnnotationTask?.let { taskName ->
    androidTestAnnotationNames.first { androidTestTaskName(it) == taskName }
}
val requestedAndroidTestAnnotation = providers.gradleProperty("bitkitAndroidTestAnnotation")
    .orNull
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?.also {
        require('.' !in it) {
            "Use a simple Android test annotation name, e.g. 'ComposeUi'."
        }
        require(it in androidTestAnnotationNames) {
            "Unsupported bitkitAndroidTestAnnotation '$it'. Supported annotations: " +
                androidTestAnnotationNames.joinToString(", ")
        }
    }
requestedAndroidTestAnnotationTaskName?.let { annotationName ->
    requestedAndroidTestAnnotation?.let {
        require(it == annotationName) {
            "Do not combine bitkitAndroidTestAnnotation '$it' with generated lane '$annotationName'."
        }
    }
}
val bitkitAndroidTestAnnotationName = requestedAndroidTestAnnotation
    ?: requestedAndroidTestAnnotationTaskName
val bitkitAndroidTestAnnotation = bitkitAndroidTestAnnotationName?.let {
    "$androidTestAnnotationPackage.$it"
}

// Instrumentation also selects the E2E backend. Only external Appium builds request R8.
val shrinkE2e = envFlag("E2E", false).get().toBoolean() &&
    providers.environmentVariable("E2E_MINIFY").orElse("false").get().toBooleanStrict()

android {
    namespace = "to.bitkit"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    requestedNdkVersion?.let { ndkVersion = it }
    defaultConfig {
        applicationId = "to.bitkit"
        minSdk = 28
        targetSdk = 36
        versionCode = 202
        versionName = "3.2.1"
        testInstrumentationRunner = "to.bitkit.test.HiltTestRunner"
        bitkitAndroidTestAnnotation?.let {
            testInstrumentationRunnerArguments["annotation"] = it
        }
        vectorDrawables {
            useSupportLibrary = true
        }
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
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            val keystoreFile = keystoreProperties.getProperty("storeFile").takeIf { it.isNotEmpty() }
                ?.let { rootProject.file(it) }
            storeFile = if (keystoreFile?.exists() == true) keystoreFile else null
            // storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
        }
    }
    fun com.android.build.api.dsl.ApplicationBuildType.enableReleaseShrinking() {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(
            getDefaultProguardFile("proguard-android-optimize.txt"),
            "proguard-rules.pro",
        )
    }

    buildTypes {
        debug {
            if (shrinkE2e) {
                // AGP disables R8 optimization for debuggable variants. The debug manifest
                // keeps the installed test APK debuggable for adb run-as diagnostics.
                isDebuggable = false
                enableReleaseShrinking()
            }
            signingConfig = signingConfigs.getByName("debug")
            ndk {
                // noinspection ChromeOsAbiSupport
                abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
            }
        }
        release {
            enableReleaseShrinking()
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
            // Only architectures supported by native libs (ldk-node, bitkit-core)
            // x86 not supported; x86_64 only for debug/emulator
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true // mockito
            isIncludeAndroidResources = true // robolectric
            all { it.maxHeapSize = "2g" }
        }
    }
    lint {
        abortOnError = true
        warningsAsErrors = true
        disable += setOf(
            // Crashes on ScreenDeepLinkRuntime.kt.
            "EmptyNavDeepLink",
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
        buildConfigFields.put(
            "USDT_BUNDLER_URL",
            localProp("USDT_BUNDLER_URL").orElse("https://api.bitkit.to/v1/usdt/rpc").stringField(),
        )
        buildConfigFields.put(
            "USDT_BRIDGES_URL",
            localProp("USDT_BRIDGES_URL").orElse("https://api.bitkit.to/v1/usdt/bridges").stringField(),
        )
        buildConfigFields.put(
            "USDT_DEPOSITS_URL",
            localProp("USDT_DEPOSITS_URL").orElse("https://api.bitkit.to/v1/usdt/deposits").stringField(),
        )
        buildConfigFields.put("USDT_BRIDGE_NETWORKS", localProp("USDT_BRIDGE_NETWORKS").orElse("").stringField())
        buildConfigFields.put(
            "USDT_RPC_URL",
            localProp("USDT_RPC_URL").orElse("https://api.bitkit.to/v1/usdt/chain-rpc").stringField(),
        )
        sparkBuildConfig(variant.flavorName).forEach { (name, field) ->
            buildConfigFields.put(name, field.second.map { BuildConfigField(type = field.first, value = it, comment = null) })
        }
        buildConfigFields.put("E2E_HOMEGATE_URL", e2eHomegateUrlEnv.stringField())
        buildConfigFields.put("E2E_HOMESERVER_PUBKY", e2eHomeserverPubkyEnv.stringField())
        buildConfigFields.put("E2E_HOMEGATE_OVERRIDE", e2eHomegateOverrideEnv.stringField())
        buildConfigFields.put("PUBKY_SWAPS_ROUTES", pubkySwapsRoutesEnv.booleanField())
        buildConfigFields.put("PUBKY_SWAPS_PROVIDERS", pubkySwapsProvidersEnv.stringField())
        val debugOnlyFields = listOf(
            "E2E_VSS_SERVER_URL",
            "E2E_LNURL_AUTH_SERVER_URL",
            "E2E_BLOCKTANK_API_URL",
            // A local wake gateway to test wakes against; see Env.wakeGatewayUrl.
            "WAKE_GATEWAY_URL",
        )
        for (key in debugOnlyFields) {
            val value = if (variant.buildType == "debug") localProp(key).orElse("") else provider { "" }
            buildConfigFields.put(key, value.stringField())
        }
        buildConfigFields.put("TREZOR_BRIDGE", trezorBridgeEnv.booleanField())
        buildConfigFields.put("TREZOR_BRIDGE_URL", trezorBridgeUrlEnv.stringField())
        val isDebug = variant.buildType == "debug"
        buildConfigFields.put(
            "JADE_EMULATOR",
            (if (isDebug) jadeEmulatorEnv else provider { "false" }).booleanField(),
        )
        buildConfigFields.put("JADE_EMULATOR_URL", jadeEmulatorUrlEnv.stringField())
        buildConfigFields.put("FEATURE_PAYKIT_UI_DISABLED", paykitUiDisabledEnv.booleanField())
        buildConfigFields.put("LOCALES", provider { bcp47Locales.joinToString(",") }.stringField())

        val variantSuffix = variant.name.replaceFirstChar { it.uppercase() }
        val outputDir = layout.buildDirectory.dir("outputs/bitkit/${variant.name}")
        val mainOutput = variant.outputs.firstOrNull { it.filters.isEmpty() } ?: variant.outputs.first()

        val collectApks = tasks.register<CollectBitkitApks>("collectBitkitApks$variantSuffix") {
            group = "build"
            description = "Publishes deterministically named copies of the ${variant.name} APKs."
            outputDirectory.set(outputDir)
            flavorName.set(variant.flavorName.orEmpty())
            buildTypeName.set(variant.buildType.orEmpty())
            fallbackVersionCode.set(mainOutput.versionCode)
            builtArtifactsLoader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
        variant.artifacts.use(collectApks)
            .wiredWith { it.apkDirectory }
            .toListenTo(SingleArtifact.APK)

        val collectBundle = tasks.register<CollectBitkitBundle>("collectBitkitBundle$variantSuffix") {
            group = "build"
            description = "Publishes a deterministically named copy of the ${variant.name} AAB."
            flavorName.set(variant.flavorName.orEmpty())
            buildTypeName.set(variant.buildType.orEmpty())
            versionCode.set(mainOutput.versionCode)
            outputFile.set(
                outputDir.zip(mainOutput.versionCode) { dir, code ->
                    dir.file("bitkit-${variant.flavorName.orEmpty()}-${variant.buildType.orEmpty()}-$code.aab")
                }
            )
        }
        variant.artifacts.use(collectBundle)
            .wiredWith { it.bundleFile }
            .toListenTo(SingleArtifact.BUNDLE)
    }
}

fun Provider<String>.stringField(): Provider<BuildConfigField<String>> =
    map { BuildConfigField(type = "String", value = "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"", comment = null) }

fun Provider<String>.booleanField(): Provider<BuildConfigField<String>> =
    map { BuildConfigField(type = "boolean", value = it, comment = null) }

@DisableCachingByDefault(because = "Copies existing artifacts, cheaper to redo than to cache")
abstract class CollectBitkitApks : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val apkDirectory: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @get:Input
    abstract val flavorName: Property<String>

    @get:Input
    abstract val buildTypeName: Property<String>

    @get:Input
    abstract val fallbackVersionCode: Property<Int>

    @get:Internal
    abstract val builtArtifactsLoader: Property<BuiltArtifactsLoader>

    @TaskAction
    fun collect() {
        val target = outputDirectory.get().asFile
        target.listFiles { file -> file.extension == "apk" }?.forEach { it.delete() }
        target.mkdirs()

        val builtArtifacts = requireNotNull(builtArtifactsLoader.get().load(apkDirectory.get())) {
            "Unable to load APK metadata from '${apkDirectory.get().asFile}'."
        }

        builtArtifacts.elements.forEach { artifact ->
            val abi = artifact.filters
                .firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
                ?: "universal"
            val versionCode = artifact.versionCode ?: fallbackVersionCode.get()
            val name = "bitkit-${flavorName.get()}-${buildTypeName.get()}-$versionCode-$abi.apk"

            Files.copy(
                File(artifact.outputFile).toPath(),
                target.resolve(name).toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}

@DisableCachingByDefault(because = "Copies an existing artifact, cheaper to redo than to cache")
abstract class CollectBitkitBundle : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bundleFile: RegularFileProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @get:Input
    abstract val flavorName: Property<String>

    @get:Input
    abstract val buildTypeName: Property<String>

    @get:Input
    abstract val versionCode: Property<Int>

    @TaskAction
    fun collect() {
        val target = outputFile.get().asFile
        target.parentFile
            .listFiles { file -> file.extension == "aab" }
            ?.forEach { Files.delete(it.toPath()) }
        target.parentFile.mkdirs()

        Files.copy(
            bundleFile.get().asFile.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
        )
    }
}

composeCompiler {
    reportsDestination = layout.buildDirectory.dir("compose_compiler")
}

val nativeDebugSymbols = configurations.create("nativeDebugSymbols") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

fun Provider<MinimalExternalModuleDependency>.nativeDebugSymbolsArtifact(): String {
    val dependency = get()
    val version = dependency.versionConstraint.requiredVersion
        .ifBlank { dependency.versionConstraint.preferredVersion }

    require(version.isNotBlank()) {
        "Native debug symbols dependency '${dependency.module}' must declare an explicit version."
    }

    return "${dependency.module.group}:${dependency.module.name}:$version:native-debug-symbols@zip"
}

tasks.register<Sync>("syncNativeDebugSymbolArtifacts") {
    group = "build"
    description = "Downloads native debug symbol archives for release native dependencies."

    from(nativeDebugSymbols)
    into(layout.buildDirectory.dir("intermediates/native-debug-symbol-artifacts"))
}

/**
 * Drops the rustls platform verifier classes from the paykit AAR. bitkit-core bundles a newer copy of the same classes
 * with the same JNI interface, and an app can hold only one. Paykit 0.2 no longer bundles them: remove this then.
 */
@DisableCachingByDefault(because = "Only copies a zip")
abstract class DropPaykitRustlsVerifier : TransformAction<TransformParameters.None> {
    private companion object {
        const val VERIFIER_JAR = "libs/rustls-platform-verifier.jar"
    }

    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val aar: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val input = aar.get().asFile
        if (!input.name.startsWith("paykit-android-")) {
            outputs.file(aar)
            return
        }
        ZipFile(input).use { source ->
            checkNotNull(source.getEntry(VERIFIER_JAR)) {
                "'${input.name}' no longer bundles '$VERIFIER_JAR': remove DropPaykitRustlsVerifier."
            }
            ZipOutputStream(outputs.file(input.name).outputStream().buffered()).use { target ->
                source.entries().asSequence().filter { it.name != VERIFIER_JAR }.forEach { entry ->
                    target.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                    source.getInputStream(entry).use { it.copyTo(target) }
                    target.closeEntry()
                }
            }
        }
    }
}

val singleRustlsVerifier = Attribute.of("to.bitkit.singleRustlsVerifier", Boolean::class.javaObjectType)

configurations.configureEach {
    if (isCanBeResolved && (name.endsWith("CompileClasspath") || name.endsWith("RuntimeClasspath"))) {
        attributes.attribute(singleRustlsVerifier, true)
    }
}

configurations.configureEach {
    // Hilt 2.61 brings a kotlin-metadata-jvm that cannot read Kotlin 2.5 classes; see google/dagger#5415.
    resolutionStrategy.force(libs.kotlin.metadata.jvm)
}

dependencies {
    attributesSchema { attribute(singleRustlsVerifier) }
    artifactTypes.maybeCreate("aar").attributes.attribute(singleRustlsVerifier, false)
    registerTransform(DropPaykitRustlsVerifier::class) {
        from.attribute(singleRustlsVerifier, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
        to.attribute(singleRustlsVerifier, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
    }
    implementation(fileTree("libs") { include("*.aar", "*.jar") })
    implementation(libs.jna) { artifact { type = "aar" } }
    implementation(platform(libs.kotlin.bom))
    implementation(libs.core.ktx)
    implementation(libs.core.splashscreen)
    implementation(libs.appcompat)
    implementation(libs.webkit)
    implementation(libs.activity.compose)
    implementation(libs.browser)
    implementation(libs.material)
    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.biometric)
    implementation(libs.zxing)
    implementation(libs.barcode.scanning)
    // CameraX
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    // Crypto
    implementation(libs.bouncycastle.provider.jdk)
    // Watch link: the shared protocol, the Wear Data Layer that carries it, and opening the watch app from here.
    implementation(project(":wearlink"))
    implementation(libs.play.services.wearable)
    implementation(libs.wear.remote.interactions)
    // The debug socket carrier and the in-process fakes; no release variant depends on them.
    debugImplementation(testFixtures(project(":wearlink")))
    testImplementation(testFixtures(project(":wearlink")))
    testImplementation(libs.bouncycastle.pkix.jdk) // test certificates
    implementation(libs.ldk.node.android) { exclude(group = "net.java.dev.jna", module = "jna") }
    val localBitkitCoreAar = providers.gradleProperty("bitkitCoreAar").orNull
    if (localBitkitCoreAar != null) {
        debugImplementation(files(localBitkitCoreAar))
        debugImplementation("org.jetbrains.kotlinx:atomicfu:0.33.0")
        releaseImplementation(libs.bitkit.core)
    } else {
        implementation(libs.bitkit.core)
    }
    implementation(libs.paykit)
    implementation(libs.breez.sdk.spark) { exclude(group = "net.java.dev.jna", module = "jna") }
    implementation(libs.vss.client)
    if (localBitkitCoreAar == null) nativeDebugSymbols(libs.bitkit.core.nativeDebugSymbolsArtifact())
    nativeDebugSymbols(libs.ldk.node.android.nativeDebugSymbolsArtifact())
    nativeDebugSymbols(libs.paykit.nativeDebugSymbolsArtifact())
    nativeDebugSymbols(libs.vss.client.nativeDebugSymbolsArtifact())
    // Firebase
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.installations)
    implementation(libs.firebase.messaging)
    // Lifecycle
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.viewmodel.compose) // ViewModel utils for Compose
    implementation(libs.lifecycle.process) // ProcessLifecycleOwner
    implementation(libs.lifecycle.runtime.ktx) // Lifecycles wo ViewModel/LiveData
    implementation(libs.lifecycle.runtime.compose) // Lifecycle utils for Compose
    implementation(libs.lifecycle.viewmodel.savedstate) // Saved state for ViewModel
    // Compose
    implementation(platform(libs.compose.bom))
    androidTestImplementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    // Its manifest exports a receiver without a permission, so keep it out of release builds.
    debugImplementation(libs.compose.runtime.tracing)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.compose.ui.test.junit4)
    implementation(libs.accompanist.pager.indicators)
    implementation(libs.accompanist.permissions)
    implementation(libs.constraintlayout.compose)
    implementation(libs.lottie)
    implementation(libs.charts)
    implementation(libs.haze)
    implementation(libs.haze.materials)
    // Image Loading
    implementation(platform(libs.coil.bom))
    implementation(libs.coil.compose)
    // Compose Navigation
    implementation(libs.navigation.compose)
    androidTestImplementation(libs.navigation.testing)
    implementation(libs.hilt.navigation.compose)
    // Hilt - DI
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    ksp(libs.hilt.compiler)
    androidTestImplementation(libs.hilt.android.testing) // instrumented tests
    kspAndroidTest(libs.hilt.android.compiler)
    testImplementation(libs.hilt.android.testing) // robolectric tests
    kspTest(libs.hilt.android.compiler)
    // WorkManager
    implementation(libs.hilt.work)
    implementation(libs.work.runtime.ktx)
    // Glance - AppWidgets
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)
    // Ktor - Networking
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.logging)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.ktor.client.mock)
    // Logging
    runtimeOnly(libs.slf4j.simple)
    implementation(libs.slf4j.api)
    // Room - DB
    implementation(libs.room.ktx)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    testImplementation(libs.room.testing)
    // Test + Debug
    androidTestImplementation(libs.test.kotlin)
    androidTestImplementation(libs.test.core)
    androidTestImplementation(libs.test.coroutines)
    androidTestImplementation(libs.test.espresso.core)
    androidTestImplementation(libs.test.junit.ext)
    testImplementation(libs.test.kotlin)
    testImplementation(libs.test.kotlin.reflect)
    testImplementation(libs.test.core)
    testImplementation(libs.test.coroutines)
    testImplementation(libs.test.junit)
    testImplementation(libs.test.junit.ext)
    testImplementation(libs.test.mockito.kotlin)
    testImplementation(libs.test.robolectric)
    testImplementation(libs.test.turbine)
    detektPlugins(libs.detekt.formatting)
    detektPlugins(libs.detekt.compose.rules)
}
// https://developer.android.com/jetpack/androidx/releases/room#gradle-plugin
room {
    schemaDirectory("$projectDir/schemas")
}

// region Tasks

tasks.withType<Detekt>().configureEach {
    reports {
        html.required.set(true)
        sarif.required.set(true)
        md.required.set(false)
        txt.required.set(false)
        xml.required.set(false)
    }
}

tasks.withType<Test> {
    testLogging {
        events(
            TestLogEvent.FAILED,
            TestLogEvent.PASSED,
            TestLogEvent.SKIPPED,
            TestLogEvent.STANDARD_OUT,
            TestLogEvent.STANDARD_ERROR,
        )

        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}

// JDK 21+ prints warnings when ByteBuddy loads a dynamic Java agent during tests.
// Our test stack triggers this automatically.
// Explicitly enabling dynamic agent loading silences the warning without altering behavior.
tasks.withType<Test>().configureEach {
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

androidTestAnnotationNames.forEach { annotationName ->
    tasks.register(androidTestTaskName(annotationName)) {
        group = "verification"
        description = "Runs devDebug Android tests annotated with '$annotationName'."
        dependsOn("connectedDevDebugAndroidTest")
    }
}

// endregion
