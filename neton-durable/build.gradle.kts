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
        api(project(":neton-storage"))
        implementation(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotlinx.coroutines.core)
        implementation(project(":neton-core"))
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    providers.environmentVariable("NETON_INBOX_TEST_URI").orNull?.let {
        environment("NETON_INBOX_TEST_URI", it)
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Inbox tests require this run's isolated PostgreSQL") { true }
    }
    val fixture = listOf("NETON_PAYLOAD_TEST_URI", "NETON_MULTIPART_TEST_URI", "NETON_MULTIPART_TEST_ENDPOINT",
        "NETON_MULTIPART_TEST_ACCESS", "NETON_MULTIPART_TEST_SECRET").mapNotNull { key ->
        providers.environmentVariable(key).orNull?.let { key to it }
    }.toMap()
    fixture.forEach { (key, value) -> environment(key, value) }
    inputs.property("payloadFixtureEnabled", fixture.isNotEmpty())
    outputs.upToDateWhen { fixture.isEmpty() }
    outputs.doNotCacheIf("Payload integration tests require this run's isolated services") { fixture.isNotEmpty() }
}
