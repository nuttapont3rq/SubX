pluginManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://dl.google.com/dl/android/maven2")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://dl.google.com/dl/android/maven2")
    }
}

rootProject.name = "subx-subtitle-tool"
include(":app")
