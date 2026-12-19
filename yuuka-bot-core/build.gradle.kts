plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":yuuka-bot-api"))
    implementation(libs.spring.boot)
    implementation(libs.spring.context)
    implementation(libs.slf4j.api)

    testImplementation(libs.spring.context)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.logback.classic)
    testRuntimeOnly(libs.junit.platform.launcher)
}
