plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    api(project(":yuuka-bot-sdk"))
    implementation(libs.spring.boot)
    implementation(libs.spring.context)
    implementation(libs.spring.webmvc)
    implementation(libs.pf4j)
    implementation(libs.java.websocket)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.slf4j.api)
    compileOnly(libs.jakarta.servlet.api)
    compileOnly(libs.spring.boot.starter.webmvc)

    testImplementation(libs.spring.context)
    testImplementation(libs.spring.webmvc)
    testImplementation(libs.jakarta.servlet.api)
    testImplementation(libs.spring.boot.starter.webmvc)
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.logback.classic)
    testRuntimeOnly(libs.junit.platform.launcher)
}
