plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// Kotlin 版本下限 2.5.0：低于它（包括 2.5.0 的 Beta / RC）直接拒绝编译。
// Neton 各仓走同一条 Kotlin 线 —— 混用时 K/N klib 与 KSP 产物会以很难看懂的方式失败。
run {
    val required = KotlinVersion(2, 5, 0)
    val actual = org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion(logger)
    val parts = actual.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 } + listOf(0, 0, 0)
    val parsed = KotlinVersion(parts[0], parts[1], parts[2])
    require(parsed > required || (parsed == required && '-' !in actual)) {
        "Kotlin $actual is below the required minimum $required. Upgrade the Kotlin Gradle plugin."
    }
}

repositories {
    mavenCentral()
}

kotlin {
    macosArm64 {
        binaries {
            executable {
                entryPoint = "main"
            }
        }
    }
    
    sourceSets {
        commonMain {
            dependencies {
                // 基础依赖
            }
        }
    }
}

/** 当前 macOS SDK 里的 Swift 库目录；非 Apple 主机返回 null。 */
val appleSwiftLibDir: String? by lazy {
    if (!org.gradle.internal.os.OperatingSystem.current().isMacOsX) return@lazy null
    runCatching {
        providers.exec {
            commandLine("xcrun", "--sdk", "macosx", "--show-sdk-path")
        }.standardOutput.asText.get().trim()
    }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { "$it/usr/lib/swift" }
}

// ---------- Maven Central 发布（仅库模块，排除示例） ----------
val netonVersion = project.property("netonVersion") as String
val netonGroup = project.property("netonGroup") as String
val unreleasedProjects = setOf("neton-durable", "neton-saga", "neton-doc")
extra["neton.unreleasedProjects"] = unreleasedProjects

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
            targets.withType(org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget::class.java).configureEach {
                compilerOptions.freeCompilerArgs.add("-Xklib-relative-path-base=${rootProject.projectDir.invariantSeparatorsPath}")
            }
        }
    }
    configurations.configureEach {
        resolutionStrategy.eachDependency {
            require(!requested.name.contains("openssl3", ignoreCase = true) &&
                requested.group != "dev.whyoleg.cryptography") {
                "Neton uses its own OpenSSL 4 runtime; incompatible crypto dependency: $requested"
            }
        }
    }
    if (path.startsWith(":examples")) return@subprojects

    group = netonGroup
    version = netonVersion

    // Track the compiled public surface, not a source-text approximation. Baseline
    // updates are explicit review actions; CI only checks the committed dumps.
    listOf("org.jetbrains.kotlin.multiplatform", "org.jetbrains.kotlin.jvm").forEach { pluginId ->
        plugins.withId(pluginId) {
            extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinBaseExtension> {
                @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
                abiValidation {
                    // A release check must not synthesize an uncompiled target's ABI.
                    keepLocallyUnsupportedTargets.set(false)
                }
            }
        }
    }

    // Apple 目标链接 Swift 互操作库所需的搜索路径。
    //
    // 保留 Apple 依赖可能使用的 Swift SDK 搜索路径；加密本身已统一为 OpenSSL 4。
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        val swiftLibDir = appleSwiftLibDir
        if (swiftLibDir != null) {
            extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension> {
                targets.withType(org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget::class.java).configureEach {
                    if (konanTarget.family.isAppleFamily) {
                        binaries.all { linkerOpts("-L$swiftLibDir") }
                    }
                }
            }
        }
    }

    // These modules are built and tested, but not in the current release inventory.
    if (name in unreleasedProjects) return@subprojects

    apply(plugin = "maven-publish")
    apply(plugin = "signing")

    tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>().configureEach {
        doFirst {
            require(rootProject.providers.gradleProperty("netonstream.local").orNull != "true") {
                "Publishing requires released dependencies. Disable netonstream.local, then validate the artifact build."
            }
        }
    }

    afterEvaluate {
        val sub = this@subprojects
        val publishing = sub.extensions.findByType<org.gradle.api.publish.PublishingExtension>() ?: return@afterEvaluate
        // JVM-only 模块（如 neton-ksp）需手动创建 publication
        if (sub.plugins.hasPlugin("org.jetbrains.kotlin.jvm") && publishing.publications.isEmpty()) {
            val javadocJar = sub.tasks.register<Jar>("javadocJar") { archiveClassifier.set("javadoc") }
            val javaExt = sub.extensions.findByType<org.gradle.api.plugins.JavaPluginExtension>()
            val sourcesJar = sub.tasks.register<Jar>("sourcesJar") {
                archiveClassifier.set("sources")
                from(javaExt?.sourceSets?.getByName("main")?.allSource ?: sub.file("src/main"))
            }
            publishing.publications.create<MavenPublication>("maven") {
                from(sub.components["java"])
                artifactId = sub.name
                groupId = netonGroup
                version = netonVersion
                artifact(sourcesJar.get())
                artifact(javadocJar.get())
                pom { configurePom(sub, this) }
            }
        }

        // java-platform（neton-bom）没有自动 publication，手动建
        if (sub.plugins.hasPlugin("java-platform") && publishing.publications.isEmpty()) {
            publishing.publications.create<MavenPublication>("javaPlatform") {
                from(sub.components["javaPlatform"])
                artifactId = sub.name
                groupId = netonGroup
                version = netonVersion
                pom { configurePom(sub, this) }
            }
        }

        // 只统一 group / version / POM，不动 artifactId：KMP 每个 target 的 publication
        // 有自己的 artifactId（neton-core-macosarm64 等），全部改成 sub.name 会让它们互相覆盖，
        // 根坐标上留下的是某个 target 的 .module，消费方按元数据解析就拿到坏包。
        publishing.publications.withType<MavenPublication>().configureEach {
            groupId = netonGroup
            version = netonVersion
            pom { configurePom(sub, this) }
        }

        publishing.repositories {
            // 本地文件仓库：产出可直接打成 Central Portal bundle 的目录树（含签名与校验和）
            maven {
                name = "stagingLocal"
                url = rootProject.providers.gradleProperty("neton.stagingRepository").orNull
                    ?.let { rootProject.uri(it).also { uri -> require(uri.scheme == "file") { "stagingLocal must be a local file repository" } } }
                    ?: uri(rootProject.layout.buildDirectory.dir("staging-repo"))
            }
            maven {
                name = "sonatypeCentral"
                url = uri("https://ossrh-staging-api.central.sonatype.com/service/local/staging/deploy/maven2/")
                credentials {
                    username = sub.findProperty("sonatypeUsername") as String? ?: ""
                    password = sub.findProperty("sonatypePassword") as String? ?: ""
                }
            }
        }

        // Central 强制签名。优先内存 key（CI / 无 keyring 的机器），其次本地 keyring。
        val signing = sub.extensions.getByType<org.gradle.plugins.signing.SigningExtension>()
        val inMemoryKey = sub.findProperty("signingInMemoryKey") as String?
        when {
            !inMemoryKey.isNullOrBlank() -> {
                signing.useInMemoryPgpKeys(inMemoryKey, sub.findProperty("signingInMemoryKeyPassword") as String? ?: "")
                signing.sign(publishing.publications)
            }
            sub.hasProperty("signing.keyId") -> signing.sign(publishing.publications)
        }
    }
}

// 各模块的 POM description。Maven Central 的制品页直接显示这段文字，
// 所以入口坐标 neton 用完整的定位句，而不是「Neton Framework - neton」这种占位。
val pomDescriptions = mapOf(
    "neton" to "Neton - A modern Kotlin/Native web framework. The components a production " +
        "service actually needs \u2014 routing, data access, caching, security, scheduled jobs, " +
        "domain events \u2014 and nothing more. Compiled to a native binary: no JVM, no " +
        "reflection, millisecond startup.",
)

fun configurePom(proj: org.gradle.api.Project, pom: org.gradle.api.publish.maven.MavenPom) {
    pom.name.set(proj.name)
    pom.description.set(pomDescriptions[proj.name] ?: "Neton Framework - ${proj.name}")
    pom.url.set("https://github.com/netonframework/neton")
    pom.licenses {
        license {
            name.set("Apache-2.0")
            url.set("https://opensource.org/licenses/Apache-2.0")
        }
    }
    pom.developers {
        developer {
            name.set("Netonstream")
            organization.set("Netonstream")
            organizationUrl.set("https://netonstream.com")
        }
    }
    pom.scm {
        url.set("https://github.com/netonframework/neton")
        connection.set("scm:git:git://github.com/netonframework/neton.git")
        developerConnection.set("scm:git:ssh://git@github.com/netonframework/neton.git")
    }
}
