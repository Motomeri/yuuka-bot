plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(libs.jackson.databind)

    testImplementation(libs.kotlin.test.junit5)
    testRuntimeOnly(libs.junit.platform.launcher)
}
