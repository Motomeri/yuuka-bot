plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `maven-publish`
}

group = rootProject.group
version = rootProject.version

java {
    withSourcesJar()
}

dependencies {
    api(libs.jackson.databind)

    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "yuuka-bot-api"
            from(components["java"])
        }
    }
}
