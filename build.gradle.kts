import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jlleitschuh.gradle.ktlint.KtlintExtension

plugins {
    base
    alias(libs.plugins.kotlin) apply false
    alias(libs.plugins.ktlint)
}

allprojects {
    group = "no.nav.esyfo.workers"
    version = rootProject.version
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    extensions.configure<KtlintExtension> {
        version.set("1.5.0")
    }
}

subprojects {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "java-library")
    apply(plugin = "maven-publish")
    extensions.configure<KotlinJvmProjectExtension> {
        jvmToolchain(21)
        explicitApi()
        compilerOptions { allWarningsAsErrors.set(true) }
    }
    extensions.configure<JavaPluginExtension> {
        withSourcesJar()
    }
    tasks.withType<Jar>().configureEach {
        from(rootProject.file("LICENSE.md")) { into("META-INF") }
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    val testJvm =
        extensions.getByType<JavaToolchainService>().launcherFor {
            languageVersion = JavaLanguageVersion.of(providers.gradleProperty("testJavaVersion").orElse("21").get())
        }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        inputs.property("postgresImage", providers.environmentVariable("WORKERS_POSTGRES_IMAGE").orElse("postgres:17-alpine"))
        javaLauncher = testJvm
        testLogging { events("failed", "skipped") }
    }
    extensions.configure<PublishingExtension> {
        publications {
            create<MavenPublication>("library") {
                from(components["java"])
                pom {
                    name.set(project.name)
                    description.set(project.description ?: "Ktor background workers and transactional outbox for PostgreSQL")
                    url.set("https://github.com/navikt/esyfo-workers")
                    licenses {
                        license {
                            name.set("MIT")
                            url.set("https://opensource.org/license/mit")
                            distribution.set("repo")
                        }
                    }
                    scm {
                        url.set("https://github.com/navikt/esyfo-workers")
                        connection.set("scm:git:https://github.com/navikt/esyfo-workers.git")
                    }
                }
            }
        }
        repositories {
            maven {
                name = "Staging"
                url = uri(rootProject.layout.buildDirectory.dir("repository"))
            }
        }
    }
}
tasks.check { dependsOn(subprojects.map { "${it.path}:check" }) }
tasks.assemble { dependsOn(subprojects.map { "${it.path}:assemble" }) }
tasks.register("stage") {
    dependsOn(subprojects.map { "${it.path}:publishAllPublicationsToStagingRepository" })
}
