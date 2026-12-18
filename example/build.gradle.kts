import java.util.Properties

plugins {
    application
    alias(libs.plugins.kotlin)
    alias(libs.plugins.ktlint)
}

val libraryVersion =
    Properties()
        .apply {
            file("../gradle.properties").inputStream().use { load(it) }
        }.getProperty("version")

kotlin { jvmToolchain(21) }
ktlint { version.set("1.5.0") }
application { mainClass.set("example.OrdersKt") }
tasks.named<JavaExec>("run") {
    javaLauncher =
        javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(providers.gradleProperty("testJavaVersion").orElse("21").get())
        }
}

dependencies {
    implementation("no.nav.esyfo.workers:esyfo-workers:$libraryVersion")
    implementation("no.nav.esyfo.workers:esyfo-workers-testkit:$libraryVersion")
    implementation(libs.ktor.test)
    implementation(libs.prometheus)
    runtimeOnly(libs.logback)
}
