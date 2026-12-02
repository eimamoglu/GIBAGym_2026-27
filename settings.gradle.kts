pluginManagement {
    repositories { gradlePluginPortal(); mavenCentral(); google() }
    plugins { id("org.jetbrains.kotlin.jvm") version "2.4.21" }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral(); google() }
}
rootProject.name = "GIBAGym"
include(":backend:core", ":backend:storage", ":backend:jvm", ":backend:tests")
// The desktop test suite can run on hosts without an Android SDK.
val androidEnabled = providers.gradleProperty("android")
    .map { it.isEmpty() || it.toBooleanStrict() }.getOrElse(false)
if (androidEnabled) include(":backend:android", ":demo-app")
