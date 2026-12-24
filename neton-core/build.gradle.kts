plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

repositories {
    mavenCentral()
}

// 平台目标与 clang 编译参数映射
data class NativeTarget(val name: String, val clangTarget: String)

val nativeTargets = listOf(
    NativeTarget("MacosArm64", "arm64-apple-macosx"),
    NativeTarget("LinuxX64", "x86_64-linux-gnu"),
    NativeTarget("LinuxArm64", "aarch64-linux-gnu"),
    NativeTarget("MingwX64", "x86_64-w64-mingw32"),
)

val hostOs = System.getProperty("os.name").lowercase()
val isMacOs = hostOs.contains("mac")
val isLinux = hostOs.contains("linux")
val isWindows = hostOs.contains("windows")

/** [compilerArgs] 是放在源文件之前的额外参数（如 --sysroot / -target）。 */
data class NativeTools(val compiler: String, val archiver: String, val compilerArgs: List<String> = emptyList())

fun configuredTool(property: String, environment: String, default: String): String =
    providers.gradleProperty(property)
        .orElse(providers.environmentVariable(environment))
        .getOrElse(default)

val konanDependencies = File(System.getProperty("user.home"), ".konan/dependencies")

fun kotlinNativeMingwTool(name: String): String? =
    konanDependencies.listFiles()
        ?.asSequence()
        ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64-") }
        ?.map { File(it, "bin/$name.exe") }
        ?.filter { it.isFile }
        ?.maxByOrNull { it.lastModified() }
        ?.absolutePath

/** Kotlin/Native 为 mingw 交叉编译下载的 msys2 sysroot（含 signal.h 等 CRT 头文件）。 */
fun kotlinNativeMingwSysroot(): File? =
    konanDependencies.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("msys2-mingw-w64-x86_64-") }
        ?.maxByOrNull { it.lastModified() }

/** Kotlin/Native 自带的 llvm-ar，能正确归档 COFF 目标（Apple ar 不认 COFF）。 */
fun kotlinNativeLlvmTool(name: String): String? =
    konanDependencies.listFiles()
        ?.asSequence()
        ?.filter { it.isDirectory && it.name.startsWith("llvm-") }
        ?.map { File(it, "bin/$name${if (isWindows) ".exe" else ""}") }
        ?.filter { it.isFile }
        ?.maxByOrNull { it.lastModified() }
        ?.absolutePath

/** Reuse Kotlin/Native's pinned sysroot instead of requiring a third-party brew tap. */
fun appleLinuxCrossTools(architecture: String, target: String, environment: String): NativeTools {
    val cc = providers.gradleProperty("neton.$target.cc").orElse(providers.environmentVariable("${environment}_CC")).orNull
    if (cc != null) return NativeTools(cc, configuredTool("neton.$target.ar", "${environment}_AR", "$architecture-linux-gnu-ar"))
    val triple = "$architecture-unknown-linux-gnu"
    val sysroot = konanDependencies.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("$triple-gcc-") }
        ?.maxByOrNull { it.lastModified() }
        ?.resolve("$triple/sysroot")
        ?: error("Kotlin/Native Linux sysroot is not installed for $target")
    check(sysroot.isDirectory) { "Kotlin/Native Linux sysroot is not installed for $target" }
    return NativeTools(
        kotlinNativeLlvmTool("clang") ?: "clang",
        configuredTool("neton.$target.ar", "${environment}_AR", kotlinNativeLlvmTool("llvm-ar") ?: "llvm-ar"),
        listOf("--target=$triple", "--sysroot=${sysroot.absolutePath}"),
    )
}

fun targetTools(targetName: String): NativeTools? = when {
    isLinux && targetName == "LinuxArm64" && System.getProperty("os.arch") !in listOf("aarch64", "arm64") -> NativeTools(
        compiler = configuredTool("neton.linuxArm64.cc", "NETON_LINUX_ARM64_CC", "aarch64-linux-gnu-gcc"),
        archiver = configuredTool("neton.linuxArm64.ar", "NETON_LINUX_ARM64_AR", "aarch64-linux-gnu-ar"),
    )
    isMacOs && targetName == "LinuxX64" -> appleLinuxCrossTools("x86_64", "linuxX64", "NETON_LINUX_X64")
    isMacOs && targetName == "LinuxArm64" -> appleLinuxCrossTools("aarch64", "linuxArm64", "NETON_LINUX_ARM64")
    isWindows && targetName == "MingwX64" -> {
        val sysroot = kotlinNativeMingwSysroot()
            ?: error("Kotlin/Native MinGW sysroot is not installed")
        // Use the same LLVM compiler as Kotlin/Native; the bundled legacy GCC
        // crashes while parsing Windows SDK intrinsic headers on Windows runners.
        NativeTools(
            compiler = configuredTool("neton.mingwX64.cc", "NETON_MINGW_X64_CC",
                kotlinNativeLlvmTool("clang") ?: "clang"),
            archiver = configuredTool("neton.mingwX64.ar", "NETON_MINGW_X64_AR",
                kotlinNativeLlvmTool("llvm-ar") ?: "llvm-ar"),
            compilerArgs = listOf("-target", "x86_64-w64-mingw32", "--sysroot=${sysroot.absolutePath}"),
        )
    }
    // 非 Windows 主机为 mingw 交叉编译：clang -target x86_64-w64-mingw32 + K/N 已下载的 msys2 sysroot。
    // 这让 macOS / Linux 能产出全部五个 target 的 cinterop klib，成为可以发布根 publication 的主机。
    !isWindows && targetName == "MingwX64" -> {
        val sysroot = kotlinNativeMingwSysroot()
        if (sysroot == null) null else NativeTools(
            compiler = configuredTool("neton.mingwX64.cc", "NETON_MINGW_X64_CC", "clang"),
            archiver = configuredTool("neton.mingwX64.ar", "NETON_MINGW_X64_AR", kotlinNativeLlvmTool("llvm-ar") ?: "llvm-ar"),
            compilerArgs = listOf("-target", "x86_64-w64-mingw32", "--sysroot=${sysroot.absolutePath}"),
        )
    }
    else -> null
}

fun resolveCommand(command: String): String? {
    val executable = File(command)
    if (executable.isAbsolute || command.contains('/')) {
        return executable.takeIf { it.canExecute() }?.absolutePath
    }
    val names = if (isWindows && executable.extension.isEmpty()) {
        val extensions = System.getenv("PATHEXT")
            ?.split(';')
            ?.filter { it.isNotBlank() }
            ?: listOf(".COM", ".EXE", ".BAT", ".CMD")
        listOf(command) + extensions.map { command + it.lowercase() } + extensions.map { command + it.uppercase() }
    } else {
        listOf(command)
    }
    val searchPaths = buildList {
        System.getenv("PATH")?.split(File.pathSeparatorChar)?.let(::addAll)
        add("/opt/homebrew/bin")
        add("/usr/local/bin")
    }
    return searchPaths.asSequence()
        .flatMap { path -> names.asSequence().map { File(path, it) } }
        .firstOrNull { it.canExecute() }
        ?.absolutePath
}

// macOS 默认使用 Kotlin/Native 的 LLVM + Linux sysroot；显式 GCC 配置仍可覆盖。
// 缺少工具链时明确失败，不能静默产出宿主架构的对象文件。
fun canBuildTarget(targetName: String): Boolean = when (targetName) {
    "MacosArm64" -> isMacOs
    "LinuxX64", "LinuxArm64" -> isLinux || isMacOs
    // Windows 原生构建，或非 Windows 主机上有 K/N 下载的 msys2 sysroot 可供 clang 交叉编译
    "MingwX64" -> isWindows || kotlinNativeMingwSysroot() != null
    else -> false
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    val includePath = project.file("src/nativeInterop/c").invariantSeparatorsPath

    // 辅助函数：为每个 Native 目标配置 cinterop 和 linker
    fun org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget.configurePosixEnv() {
        val targetName = this.name
        val targetCapital = targetName.replaceFirstChar { it.uppercase() }
        val interopDir = "build/nativeInterop/$targetName"

        val defFile = layout.buildDirectory.file("posixenv-$targetName.def").get().asFile
        tasks.register("writePosixenvDef$targetCapital") {
            dependsOn("archivePosixEnv$targetCapital")
            outputs.file(defFile)
            if (targetCapital == "MingwX64") {
                doFirst { check(canBuildTarget(targetCapital)) { "Missing MinGW sysroot for $targetCapital" } }
            } else {
                val supported = canBuildTarget(targetCapital)
                doFirst {
                    check(supported) {
                        "$targetCapital must be built on its native host because the C bridge requires platform system headers"
                    }
                }
            }
            doLast {
                defFile.parentFile.mkdirs()
                defFile.writeText("""
                    language = C
                    package = neton.env
                    headers = env.h
                    staticLibraries = libenv.a
                    libraryPaths = $interopDir
                """.trimIndent())
            }
        }

        compilations.getByName("main").cinterops {
            create("posixenv") {
                defFile(defFile)
                compilerOpts.add("-I$includePath")
                extraOpts("-Xproject-dir", project.projectDir.invariantSeparatorsPath)
            }
        }
    }

    macosArm64 { configurePosixEnv() }
    linuxX64 { configurePosixEnv() }
    linuxArm64 { configurePosixEnv() }
    mingwX64 { configurePosixEnv() }

    sourceSets {
        // 源集层级：commonMain → nativeMain → posixMain → macOS/Linux 目标
        //                                  → mingwX64Main
        val nativeMain = create("nativeMain") {
            dependsOn(commonMain.get())
        }
        val posixMain = create("posixMain") {
            dependsOn(nativeMain)
        }
        val macosArm64Main = getByName("macosArm64Main") { dependsOn(posixMain) }
        val linuxX64Main = getByName("linuxX64Main") { dependsOn(posixMain) }
        val linuxArm64Main = getByName("linuxArm64Main") { dependsOn(posixMain) }
        val mingwX64Main = getByName("mingwX64Main") { dependsOn(nativeMain) }

        commonMain {
            dependencies {
                implementation(project(":neton-logging"))
                implementation("com.github.ajalt.clikt:clikt-core:5.2.1")
                implementation(libs.kotlin.stdlib.common)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
                // No engine here. Five ktor-server dependencies used to sit in this
                // block with nothing in neton-core referencing them; every binary
                // built on the aggregate linked Ktor anyway. CI now greps for it.
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}

// KSP 配置
dependencies {
    add("kspCommonMainMetadata", project(":neton-ksp"))
}

// 框架版本从 gradle.properties 的 netonVersion 生成，不再手写常量：
// 1.0.0-beta2 和 beta3 都发出去了才发现 banner 还在报 beta1。
val generateBuildInfo = tasks.register("generateBuildInfo") {
    val version = project.version.toString()
    val outDir = layout.buildDirectory.dir("generated/buildinfo/commonMain/kotlin")
    inputs.property("version", version)
    outputs.dir(outDir)
    doLast {
        val dir = outDir.get().asFile.resolve("neton/core")
        dir.mkdirs()
        dir.resolve("BuildInfo.kt").writeText(
            """
            package neton.core

            /** Generated from the Gradle project version. Do not edit. */
            internal const val NETON_VERSION: String = "$version"
            """.trimIndent() + "\n"
        )
    }
}

// 确保生成的代码包含在编译中
kotlin.sourceSets.commonMain {
    kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
    kotlin.srcDir(generateBuildInfo)
}



// 为每个目标注册 C bridge 编译 + 归档任务
for (target in nativeTargets) {
    val targetLower = target.name.replaceFirstChar { it.lowercase() }
    val outDir = "build/nativeInterop/$targetLower"

    // Host tools require no late distribution lookup. Keep script references out of cached task actions.
    val hostTools = (isMacOs && target.name == "MacosArm64") ||
        (isLinux && target.name.startsWith("Linux") && targetTools(target.name) == null)
    tasks.register<Exec>("compilePosixEnv${target.name}") {
        val out = file(outDir)
        inputs.files("src/nativeInterop/c/env.c", "src/nativeInterop/c/env.h")
        outputs.file("$outDir/env.o")
        if (hostTools) {
            commandLine(resolveCommand("clang") ?: "clang", "-target", target.clangTarget,
                "-c", "src/nativeInterop/c/env.c", "-I", "src/nativeInterop/c", "-o", "$outDir/env.o")
            doFirst { out.mkdirs() }
            return@register
        }
        onlyIf { canBuildTarget(target.name) }
        if (target.name == "MingwX64" || (isMacOs && target.name.startsWith("Linux"))) {
            dependsOn("downloadKotlinNativeDistribution")
        }
        doFirst {
            val tools = targetTools(target.name)
            val configuredCompiler = tools?.compiler ?: "clang"
            val compiler = resolveCommand(configuredCompiler) ?: configuredCompiler
            check(resolveCommand(configuredCompiler) != null) {
                "Missing compiler '$configuredCompiler' for ${target.name}. See the cross-compilation section in README.md."
            }
            out.mkdirs()
            commandLine(
                if (tools != null)
                    listOf(compiler) + tools.compilerArgs + listOf("-c", "src/nativeInterop/c/env.c", "-I", "src/nativeInterop/c", "-o", "$outDir/env.o")
                else
                    listOf(compiler, "-target", target.clangTarget, "-c", "src/nativeInterop/c/env.c", "-I", "src/nativeInterop/c", "-o", "$outDir/env.o")
            )
        }
    }

    tasks.register<Exec>("archivePosixEnv${target.name}") {
        dependsOn("compilePosixEnv${target.name}")
        inputs.file("$outDir/env.o")
        inputs.property("archiveFormat", "deterministic-v1")
        outputs.file("$outDir/libenv.a")
        environment("ZERO_AR_DATE", "1")
        if (hostTools) {
            commandLine(resolveCommand("ar") ?: "ar", "rcs", "$outDir/libenv.a", "$outDir/env.o")
            return@register
        }
        onlyIf { canBuildTarget(target.name) }
        doFirst {
            val tools = targetTools(target.name)
            val configuredArchiver = tools?.archiver ?: "ar"
            val archiver = resolveCommand(configuredArchiver) ?: configuredArchiver
            check(resolveCommand(configuredArchiver) != null) {
                "Missing archiver '$configuredArchiver' for ${target.name}. See the cross-compilation section in README.md."
            }
            file(outDir).mkdirs()
            commandLine(archiver, "rcs", "$outDir/libenv.a", "$outDir/env.o")
        }
    }
}

// cinterop 任务依赖对应平台的 writePosixenvDef
tasks.matching { it.name.contains("cinterop") && it.name.contains("Posixenv") }.configureEach {
    inputs.files("src/nativeInterop/c/env.h")
    for (target in nativeTargets) {
        if (name.contains(target.name)) {
            dependsOn("writePosixenvDef${target.name}")
        }
    }
}

// link 任务依赖对应平台的 archivePosixEnv
tasks.matching {
    it.name.contains("link") && nativeTargets.any { t -> name.contains(t.name) }
}.configureEach {
    for (target in nativeTargets) {
        if (name.contains(target.name)) {
            dependsOn("archivePosixEnv${target.name}")
        }
    }
}
