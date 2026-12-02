plugins {
    base
}
subprojects {
    if (path == ":backend") return@subprojects
    if (path == ":backend:android") return@subprojects
    if (path == ":demo-app") return@subprojects
    apply(plugin = "java-library")
    group = "at.gibagym"
    version = "1.0.0"
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
}
