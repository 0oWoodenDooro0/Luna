plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
rootProject.name = "Luna"

include(":libs:socialpeek")
project(":libs:socialpeek").projectDir = file("libs/socialpeek")
include(":libs:gemini")
project(":libs:gemini").projectDir = file("libs/gemini")
include(":libs:config")
project(":libs:config").projectDir = file("libs/config")
include(":libs:sqlite")
project(":libs:sqlite").projectDir = file("libs/sqlite")
include(":libs:mcp-data")
project(":libs:mcp-data").projectDir = file("libs/mcp-data")
include(":libs:ledger")
project(":libs:ledger").projectDir = file("libs/ledger")
include(":libs:portfolio")
project(":libs:portfolio").projectDir = file("libs/portfolio")
include(":libs:gmail")
project(":libs:gmail").projectDir = file("libs/gmail")
include("mcp-server")
include("assistant")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        maven { url = uri("https://snapshots.kord.dev") }
    }
}
