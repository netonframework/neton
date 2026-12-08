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
        implementation(project(":neton-logging"))
        implementation(libs.kotlinx.serialization.json)
    }
}
