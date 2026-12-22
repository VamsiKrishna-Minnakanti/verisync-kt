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
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqlite.jdbc)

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
                description.set(
                    "Multi-axis epistemic provenance, SHA-256 causal audit lineage, and revision-fenced SQLite WAL offline sync engine for Kotlin/Android",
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
                scm {
                    url.set("https://github.com/VamsiKrishna-Minnakanti/verisync-kt")
                    connection.set("scm:git:git://github.com/VamsiKrishna-Minnakanti/verisync-kt.git")
                    developerConnection.set("scm:git:ssh://github.com:VamsiKrishna-Minnakanti/verisync-kt.git")
                }
            }
        }
    }
}
