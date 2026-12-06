pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "SurgeBridge"
include(":core")
// JVM tests can run without installing an Android SDK.
if (!providers.gradleProperty("coreOnly").isPresent) include(":app")
