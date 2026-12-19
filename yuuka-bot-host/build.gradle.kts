plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))

    implementation(project(":yuuka-bot-core"))
    implementation(libs.kotlin.reflect)
    implementation(libs.spring.boot.starter.webmvc)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.spring.boot.starter.webmvc.test)
    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    systemProperty(
        "yuuka.home",
        layout.buildDirectory.dir("test-home").get().asFile.absolutePath,
    )
    doFirst {
        delete(layout.buildDirectory.dir("test-home"))
    }
}
