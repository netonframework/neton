plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ksp)
}

repositories { mavenCentral() }

val storage = providers.gradleProperty("service.storage").orNull == "true"

val websocket = providers.gradleProperty("service.websocket").orNull == "true"
require(!storage || !websocket) { "The WebSocket probe uses the memory fixture" }

kotlin {
    val targets = listOf(macosArm64(), linuxX64(), linuxArm64(), mingwX64())
    targets.forEach { target ->
        val platform = target.name.replaceFirstChar { it.uppercaseChar() }
        // Compile the entry and its generated facade in the same target compilation.
        target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/nativeApp/kotlin")
        target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir(
            if (storage) "src/storageMain/kotlin" else "src/memoryMain/kotlin"
        )
        if (websocket) {
            target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/websocketMain/kotlin")
        }
        project.dependencies.add("ksp$platform", project.dependencies.project(mapOf("path" to ":neton-ksp")))
        target.binaries.executable {
            entryPoint = if (websocket) "sample.probe.main" else "sample.main"
            val lib = project(":neton-core").file("build/nativeInterop/${target.name}")
            linkerOpts("-L$lib", "-lenv")
            linkTaskProvider.configure { dependsOn(":neton-core:archivePosixEnv$platform") }
        }
    }
    sourceSets.commonMain.dependencies {
        if (websocket) implementation(project(":neton-websocket"))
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
        implementation(project(":neton-net"))
        implementation(libs.kotlinx.coroutines.core)
    }
}
