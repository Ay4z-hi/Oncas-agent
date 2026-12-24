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
        // sherpa-onnx Android AAR (v2.0.4) is published here.
        maven(url = "https://jitpack.io")
    }
}

rootProject.name = "Ahian"
include(":app", ":cursor-test")
