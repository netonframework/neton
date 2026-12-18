plugins { id("org.jetbrains.kotlin.jvm") }
repositories { mavenCentral() }
dependencies {
    compileOnly("com.google.devtools.ksp:symbol-processing-api:${libs.versions.ksp.get()}")
}
