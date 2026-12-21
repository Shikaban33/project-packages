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
    }
}

rootProject.name = "project-packages"

// One line per Android/Kotlin package (a folder with its own README, <package>-v* tag and
// .github/workflows/<package>-publish.yml). Packages in other languages build on their own.
include(":torrent-engine")
// include(":release-picker") // coming
