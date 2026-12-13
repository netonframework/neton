plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

repositories { mavenCentral() }

kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
    mingwX64()
    sourceSets.commonMain.dependencies {
        api(project(":neton-durable"))
        api(libs.kotlinx.serialization.json)
        implementation(libs.kotlinx.coroutines.core)
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotlinx.coroutines.test)
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    val uri = providers.environmentVariable("NETON_SERIAL_SAGA_TEST_DB").orNull
    environment("NETON_SERIAL_SAGA_TEST_DB", uri.orEmpty())
    inputs.property("serialSagaPostgresEnabled", uri != null)
    outputs.upToDateWhen { uri == null }
    outputs.doNotCacheIf("Real Saga PostgreSQL tests must run against the current database") { uri != null }
}
