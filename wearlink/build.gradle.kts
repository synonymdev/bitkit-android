import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The phone-to-watch link protocol, shared by :app and :wear so both roles run the same code and are tested against
// each other in one process. Plain JVM: no Android, no UI, no Play services. See docs/wear.md, Pairing.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.detekt)
    `java-test-fixtures`
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
        allWarningsAsErrors = true
        // Kotlin 2.5 reports ignored results by default, which allWarningsAsErrors turns into errors.
        freeCompilerArgs.add("-Xreturn-value-checker=disable")
    }
}

dependencies {
    implementation(platform(libs.kotlin.bom))
    implementation(platform(libs.kotlinx.coroutines.bom))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // HKDF and the ASN.1 reader of the key attestation record.
    implementation(libs.bouncycastle.provider.jdk)
    testFixturesImplementation(platform(libs.kotlin.bom))
    testFixturesImplementation(platform(libs.kotlinx.coroutines.bom))
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.test.kotlin)
    testImplementation(libs.test.junit)
    testImplementation(platform(libs.kotlinx.coroutines.bom))
    testImplementation(libs.test.coroutines)
    testImplementation(libs.bouncycastle.pkix.jdk) // test certificates
    detektPlugins(libs.detekt.formatting)
    // The shared detekt config names the Compose rule set, so the plugin must be present for it to load.
    detektPlugins(libs.detekt.compose.rules)
}

tasks.withType<Test>().configureEach {
    testLogging {
        events(TestLogEvent.FAILED, TestLogEvent.PASSED, TestLogEvent.SKIPPED)
        exceptionFormat = TestExceptionFormat.FULL
    }
}

// The repo's checks name the apps' variant tasks (`just test`, `just compile`, CI and scripts/update-verification-
// metadata.sh), which a JVM module does not have, so these run this module's own under the same names.
tasks.register("testDevDebugUnitTest") { dependsOn(tasks.named("test")) }
tasks.register("compileDevDebugKotlin") { dependsOn(tasks.named("compileKotlin")) }
