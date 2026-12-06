plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "luna"
version = "2.1.0"

dependencies {
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    implementation(libs.sqlite.jdbc)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.luajava.lua54)
    runtimeOnly(variantOf(libs.luajava.lua54.platform) { classifier("natives-desktop") })

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
}

kotlin {
    jvmToolchain(17)
}

tasks.test {
    useJUnitPlatform {
        excludeTags("perf")
    }
}

tasks.processResources {
    from(rootProject.file("docs/factory-game/lua-basics.md")) {
        into("factory-game")
    }
    from(rootProject.file("docs/factory-game/packages")) {
        into("factory-game/packages")
    }
}
