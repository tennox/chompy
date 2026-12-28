pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // dev.txlab:ota-diff-android — the delta-OTA client this fork's updater downloads with
        // (gitlab.com/txlab/ipfs/ota-diff is a PUBLIC project, so the registry reads anonymously).
        maven {
            name = "GitLabOtaDiff"
            url = uri("https://gitlab.com/api/v4/projects/85285544/packages/maven")
            content { includeGroup("dev.txlab") }
        }
    }
}
rootProject.name = "chompy"
include(":app", ":terminal", ":baselineprofile")
