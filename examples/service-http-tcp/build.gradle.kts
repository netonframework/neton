plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ksp)
}

repositories { mavenCentral() }

kotlin {
    listOf(macosArm64(), macosX64(), linuxX64(), linuxArm64(), mingwX64()).forEach { target ->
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
        implementation(project(":neton-http"))
        implementation(project(":neton-routing"))
        implementation(project(":neton-logging"))
        implementation(project(":neton-validation"))
        implementation(libs.kotlinx.serialization.json)
        implementation("com.netonstream:io:0.4.1")
        implementation(libs.kotlinx.coroutines.core)
    }
}
// KSP: 仅用 macosArm64 生成，输出共享到 commonMain
dependencies {
    add("kspMacosArm64", project(":neton-ksp"))
}

afterEvaluate {
    // 延迟配置：将 KSP 生成的代码添加到 commonMain 源码集
    val kspOut = file("build/generated/ksp/macosArm64/macosArm64Main/kotlin")
    kotlin.sourceSets.named("commonMain") {
        kotlin.srcDir(kspOut)
    }

    // 从 macosArm64Main 中移除 KSP 生成的代码（避免重复）
    val ss = kotlin.sourceSets.findByName("macosArm64Main")
    if (ss != null) {
        val filtered = ss.kotlin.srcDirs.filter { !it.path.contains("generated/ksp") }
        if (filtered.size < ss.kotlin.srcDirs.size) ss.kotlin.setSrcDirs(filtered)
    }
}

// 关键修复：确保所有编译任务都依赖 KSP 生成
tasks.matching { it.name == "compileCommonMainKotlinMetadata" }.configureEach {
    dependsOn("kspKotlinMacosArm64")
}

tasks.matching { it.name.matches(Regex("compileKotlin(MacosArm64|MacosX64|LinuxX64|LinuxArm64|MingwX64)")) }.configureEach {
    dependsOn("kspKotlinMacosArm64")
}
