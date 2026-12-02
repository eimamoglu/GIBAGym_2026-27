plugins { kotlin("jvm"); `java-library` }
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
dependencies {
    api(project(":backend:core"))
    implementation("com.google.code.gson:gson:2.13.2")
}
