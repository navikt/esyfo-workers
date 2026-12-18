import org.gradle.api.publish.maven.tasks.GenerateMavenPom

plugins {
    `maven-publish`
}

// This build has no application plugins, dependencies or compilation tasks.
val release = providers.gradleProperty("releaseVersion").get()
require(release.matches(Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)""")))
val staging = file(providers.gradleProperty("staging").get())
val github = "https://maven.pkg.github.com/navikt/esyfo-workers"
val target = providers.gradleProperty("destination").getOrElse(github)
require(target == github || target.startsWith("file:"))

publishing {
    repositories {
        maven {
            url = uri(target)
            if (target == github) {
                credentials {
                    username = providers.environmentVariable("GITHUB_ACTOR").get()
                    password = providers.environmentVariable("GITHUB_TOKEN").get()
                }
            }
        }
    }
    mapOf("runtime" to "esyfo-workers", "testkit" to "esyfo-workers-testkit").forEach { (id, module) ->
        fun verified(suffix: String): File =
            staging.resolve("no/nav/esyfo/workers/$module/$release/$module-$release$suffix").also {
                require(it.isFile && it.length() > 0) { "Missing staged file: ${it.name}" }
            }

        publications.create<MavenPublication>(id) {
            groupId = "no.nav.esyfo.workers"
            artifactId = module
            version = release
            artifact(verified(".jar"))
            artifact(verified("-sources.jar")) { classifier = "sources" }
            artifact(verified(".module")) { extension = "module" }
        }
        // Point the publication at the original POM, including its Gradle metadata marker.
        tasks.named<GenerateMavenPom>("generatePomFileFor${id.replaceFirstChar { it.uppercase() }}Publication") {
            destination = verified(".pom")
            enabled = false
        }
    }
}
