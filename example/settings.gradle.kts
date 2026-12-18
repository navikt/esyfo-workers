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
        exclusiveContent {
            forRepository {
                maven {
                    url =
                        uri(
                            if (providers.gradleProperty("published").isPresent) {
                                "https://github-package-registry-mirror.gc.nav.no/cached/maven-release"
                            } else {
                                "../build/repository"
                            },
                        )
                }
            }
            filter { includeGroup("no.nav.esyfo.workers") }
        }
        mavenCentral()
        maven("https://github-package-registry-mirror.gc.nav.no/cached/maven-release") {
            content { includeGroup("no.nav.esyfo.observability") }
        }
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}
rootProject.name = "orders"
