pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "verisync-kt"

include(":core")
include(":health-adapter")
include(":agent-guard")
include(":benchmarks")

val hasAndroidSdk = file("local.properties").exists() ||
    !System.getenv("ANDROID_HOME").isNullOrBlank() ||
    !System.getenv("ANDROID_SDK_ROOT").isNullOrBlank()

if (hasAndroidSdk) {
    include(":android-sqlite")
}
