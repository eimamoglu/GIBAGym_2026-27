plugins { kotlin("jvm"); `java-library` }
kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
dependencies { api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2") }
