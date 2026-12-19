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
    implementation(platform(libs.spring.boot.bom))
    api(project(":yuuka-bot-api"))
    compileOnly(libs.pf4j)
    compileOnly(libs.spring.context)
    compileOnly(libs.spring.webmvc)
    compileOnly(libs.slf4j.api)
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "yuuka-bot-sdk"
            from(components["java"])
        }
    }
}
