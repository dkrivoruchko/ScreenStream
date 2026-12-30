pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "ScreenStream"

include(":app")
include(":shared")
include(":analytics")
include(":verifier")
include(":capture:engine")
include(":capture:encoder-jpeg")
include(":capture:encoder-vnc")
include(":streaming:core")
include(":streaming:mjpeg")
include(":streaming:rtsp")
include(":streaming:vnc")
include(":streaming:webrtc")
include(":streaming:webrtc-runtime")