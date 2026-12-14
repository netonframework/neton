plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ksp)
}

repositories { mavenCentral() }

kotlin {
    listOf(macosArm64(), linuxX64(), linuxArm64(), mingwX64()).forEach { target ->
        val platform = target.name.replaceFirstChar { it.uppercaseChar() }
        // Compile the entry and its generated facade in the same target compilation.
        target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/nativeApp/kotlin")
        project.dependencies.add("ksp$platform", project.dependencies.project(mapOf("path" to ":neton-ksp")))
        target.binaries.executable {
            entryPoint = "sample.main"
            val lib = project(":neton-core").file("build/nativeInterop/${target.name}")
            linkerOpts("-L$lib", "-lenv")
            linkTaskProvider.configure { dependsOn(":neton-core:archivePosixEnv$platform") }
        }
    }
    sourceSets.commonMain.dependencies {
        implementation(project(":neton-core"))
        implementation("com.netonstream:io:0.4.1")
        implementation(libs.kotlinx.coroutines.core)
    }
}
