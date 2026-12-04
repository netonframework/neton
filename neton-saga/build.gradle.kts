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
        api(libs.kotlinx.serialization.json)
        implementation(libs.kotlinx.coroutines.core)
    }
    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}
