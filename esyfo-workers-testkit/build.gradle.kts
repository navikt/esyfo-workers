plugins {
    alias(libs.plugins.kotlin)
    `java-library`
}
dependencies {
    api(project(":esyfo-workers"))
    implementation(libs.testcontainers)
    implementation(libs.postgres)
    implementation(libs.flyway)
}
