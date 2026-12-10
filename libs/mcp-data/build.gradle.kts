plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

group = "luna"
version = "2.1.0"

dependencies {
    api(project(":libs:sqlite"))

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.h2)
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform()
}
