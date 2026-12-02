plugins {
    base
    kotlin("jvm") version "2.4.20"
}
subprojects {
    if (path == ":backend") return@subprojects
    if (path == ":backend:android") return@subprojects
    if (path == ":demo-app") return@subprojects
    apply(plugin = "java-library")
    group = "at.gibagym"
    version = "1.0.0"
    extensions.configure<JavaPluginExtension> {
    }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}
dependencies {
    testImplementation(kotlin("test"))
}
kotlin {
    jvmToolchain(8)
}