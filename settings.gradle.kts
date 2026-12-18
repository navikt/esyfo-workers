pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://github-package-registry-mirror.gc.nav.no/cached/maven-release") {
            content { includeGroup("no.nav.esyfo.observability") }
        }
    }
}

rootProject.name = "workers"
include("esyfo-workers", "esyfo-workers-testkit")
