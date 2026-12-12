pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    gradlePluginPortal()
    mavenCentral()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    exclusiveContent {
      forRepository {
        maven("https://jitpack.io")
      }
      filter {
        includeGroup("com.github.topjohnwu.libsu")
      }
    }
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    maven("https://jitpack.io")
    mavenCentral()
  }
}

rootProject.name = "RevBackup"

include(":app", ":revcore")
