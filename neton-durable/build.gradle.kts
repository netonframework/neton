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
        api(project(":neton-database"))
        api(project(":neton-http"))
        api(project(":neton-logging"))
        implementation(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotlinx.coroutines.core)
        implementation(project(":neton-core"))
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    val fixture = providers.environmentVariable("NETON_PAYLOAD_TEST_URI").orNull
    if (fixture != null) {
        environment("NETON_PAYLOAD_TEST_URI", fixture)
    }
    inputs.property("payloadFixtureEnabled", fixture != null)
    outputs.upToDateWhen { fixture == null }
    outputs.doNotCacheIf("Payload integration tests require this run's isolated services") { fixture != null }
}
