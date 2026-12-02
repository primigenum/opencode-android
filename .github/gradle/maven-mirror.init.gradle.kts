import org.gradle.api.artifacts.dsl.RepositoryHandler

fun RepositoryHandler.mavenCentralMirror() = maven {
    name = "GoogleMavenCentralMirror"
    setUrl("https://maven-central.storage-download.googleapis.com/maven2/")
    content {
        excludeGroupAndSubgroups("androidx")
        excludeGroupAndSubgroups("com.android")
        excludeGroupAndSubgroups("com.google.android")
        excludeGroupAndSubgroups("com.google.firebase")
        excludeGroupAndSubgroups("com.google.testing.platform")
    }
}

gradle.beforeSettings {
    pluginManagement.repositories.mavenCentralMirror()
    dependencyResolutionManagement.repositories.mavenCentralMirror()
}

gradle.settingsEvaluated {
    // An explicit repository list drops the implicit Plugin Portal that build-logic resolves from.
    if (pluginManagement.repositories.none { it.name == "Gradle Central Plugin Repository" }) {
        pluginManagement.repositories.gradlePluginPortal()
    }
}
