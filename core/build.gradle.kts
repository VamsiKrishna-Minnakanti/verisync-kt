plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "verisync-core"
            pom {
                name.set("VeriSync Core")
                description.set("Multi-axis epistemic provenance and revision-fenced offline sync engine for Kotlin/Android")
                url.set("https://github.com/VamsiKrishna-Minnakanti/verisync-kt")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        id.set("VamsiKrishna-Minnakanti")
                        name.set("Vamsi Krishna Minnakanti")
                    }
                }
            }
        }
    }
}
