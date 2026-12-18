plugins { alias(libs.plugins.kotlin.multiplatform) }

repositories { mavenCentral() }

kotlin {
    macosArm64()
    linuxX64()
    linuxArm64()
    mingwX64()
    sourceSets.commonMain.dependencies {
        api(project(":neton-core"))
        api(project(":neton-http"))
        api(libs.kotlinx.serialization.json)
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(project(":neton-routing"))
    }
}
