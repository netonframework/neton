plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

repositories { mavenCentral() }

kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
    mingwX64()

    sourceSets {
        commonMain.dependencies {
            api(project(":neton-core"))
            api("com.netonstream:io:0.4.1")
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
