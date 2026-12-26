plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
}

kotlin {
    jvmToolchain(17)
    explicitApi()
}

java {
    withSourcesJar()
    withJavadocJar()
}

dependencies {
    api(project(":core"))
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
            artifactId = "verisync-agent-guard"
            pom {
                name.set("VeriSync Agent Guard")
                description.set(
                    "Deterministic on-device PII/PHI redaction vault and quote-fenced transactional AI action guard for Kotlin and Android",
                )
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
