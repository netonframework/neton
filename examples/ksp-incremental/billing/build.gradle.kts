plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}

repositories { mavenCentral() }

// Keep the route-cache acceptance run separate from the HTTP wire fixture.
providers.gradleProperty("gate.contractOutput").orNull?.let {
    layout.buildDirectory.set(file(it))
}

val gateTarget = providers.gradleProperty("gate.target").getOrElse("macosArm64")
val capital = gateTarget.replaceFirstChar { it.uppercase() }
kotlin {
    when (gateTarget) {
        "macosArm64" -> macosArm64()
        "linuxX64" -> linuxX64()
        "linuxArm64" -> linuxArm64()
        "mingwX64" -> mingwX64()
        else -> error("Unsupported fixture target: $gateTarget")
    }
    sourceSets.commonMain {
        kotlin.setSrcDirs(listOf(providers.gradleProperty("gate.billingSources").getOrElse("src/commonMain/kotlin")))
        dependencies {
            implementation(project(":neton-core"))
            implementation(project(":neton-validation"))
            implementation(libs.kotlinx.serialization.json)
        }
    }
}
dependencies {
    add("ksp$capital", project(":neton-ksp"))
    if (providers.gradleProperty("gate.lateProcessor").orNull == "true") {
        add("ksp$capital", project(":examples:ksp-incremental:late-processor"))
    }
}
ksp {
    arg("neton.moduleId", "billing")
    arg("neton.contractMetadata", "true")
}
