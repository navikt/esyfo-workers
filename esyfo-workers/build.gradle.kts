plugins {
    alias(libs.plugins.kotlin)
    `java-library`
}
dependencies {
    api(libs.ktor.server)
    api(libs.ktor.di)
    api(libs.coroutines)
    api(libs.micrometer)
    api(libs.exposed.jdbc)
    api(libs.exposed.time)
    implementation(libs.exposed.json)
    api(libs.json)
    implementation(libs.logger)
    testImplementation(project(":esyfo-workers-testkit"))
    testImplementation(libs.logtest)
    testImplementation(libs.logback)
    testRuntimeOnly(libs.logstash)
    testImplementation(libs.ktor.test)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.prometheus)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit)
    testRuntimeOnly(libs.launcher)
}
