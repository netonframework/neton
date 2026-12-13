plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

repositories { mavenCentral() }

kotlin {
    listOf(macosArm64(), linuxX64(), linuxArm64()).forEach { target ->
        val platform = target.name.replaceFirstChar { it.uppercaseChar() }
        target.binaries.executable {
            entryPoint = "sample.main"
            val lib = project(":neton-core").file("build/nativeInterop/${target.name}")
            linkerOpts("-L$lib", "-lenv")
            linkTaskProvider.configure { dependsOn(":neton-core:archivePosixEnv$platform") }
        }
    }
    sourceSets.commonMain.dependencies {
        implementation(project(":neton-core"))
        implementation(libs.kotlinx.coroutines.core)
        implementation("com.netonstream:actor:0.1.0-SNAPSHOT")
        implementation("com.netonstream:msgtrans:0.5.1")
    }
}
