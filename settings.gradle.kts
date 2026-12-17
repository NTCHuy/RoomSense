pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            mavenContent { releasesOnly() }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven {
            name = "GoogleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
            mavenContent { releasesOnly() }
        }
        mavenCentral()
    }
}

rootProject.name = "RoomSense"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

include(":app")
include(":core:common")
include(":core:spatial")
include(":core:sensors")
include(":core:permissions")
include(":core:export")
include(":feature:scanner")
include(":sensor:visual")
include(":sensor:rf")
include(":sensor:acoustic")
include(":sensor:vision-human")
