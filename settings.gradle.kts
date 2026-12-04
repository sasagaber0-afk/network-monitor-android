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

rootProject.name = "NetworkMonitorAndroid"

include(
    ":core:model",
    ":core:security",
    ":core:database",
    ":core:network",
    ":core:monitoring",
    ":core:router",
    ":core:vodafone",
    ":core:vpn",
    ":core:companion",
    ":core:analytics",
    ":core:updater",
    ":app"
)
