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
            artifactId = "verisync-health-adapter"
            pom {
                name.set("VeriSync Health Adapter")
                description.set(
                    "4-macro epistemic provenance, SHA-256 lineage, and Android Health Connect NutritionRecord adapter for VeriSync",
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
