plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ksp)
}

repositories { mavenCentral() }

val storage = providers.gradleProperty("service.storage").orNull == "true"

kotlin {
    val targets = listOf(macosArm64(), linuxX64(), linuxArm64(), mingwX64())
    (if (storage) targets else targets + macosX64()).forEach { target ->
        val platform = target.name.replaceFirstChar { it.uppercaseChar() }
        // Compile the entry and its generated facade in the same target compilation.
        target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/nativeApp/kotlin")
        target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir(
            if (storage) "src/storageMain/kotlin" else "src/memoryMain/kotlin"
        )
        project.dependencies.add("ksp$platform", project(":neton-ksp"))
        target.binaries.executable {
            entryPoint = "sample.main"
            val lib = project(":neton-core").file("build/nativeInterop/${target.name}")
            linkerOpts("-L$lib", "-lenv")
            linkTaskProvider.configure { dependsOn(":neton-core:archivePosixEnv$platform") }
        }
    }
    sourceSets.commonMain.dependencies {
        if (storage) {
            implementation(project(":neton-database"))
            implementation(project(":neton-redis"))
        }
        implementation(project(":neton-core"))
        implementation(project(":neton-http"))
        implementation(project(":neton-routing"))
        implementation(project(":neton-logging"))
        implementation(project(":neton-validation"))
        implementation(libs.kotlinx.serialization.json)
        implementation("com.netonstream:io:0.4.1")
        implementation(libs.kotlinx.coroutines.core)
    }
}
