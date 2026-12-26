plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.library) apply false
}

allprojects {
    group = "io.github.vamsikrishna.verisync"
    version = "0.3.0"

    repositories {
        google()
        mavenCentral()
    }
}
