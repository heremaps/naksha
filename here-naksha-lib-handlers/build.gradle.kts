plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

description = gatherDescription()

kotlin {
    jvm { }
    sourceSets {
        jvmMain {
            dependencies {
                api(project(":here-naksha-lib-core"))
                api(project(":here-naksha-lib-base"))
                api(project(":here-naksha-lib-view"))
                api(project(":here-naksha-storage-http"))
                implementation(project(":here-naksha-lib-auth"))
                implementation(project(":here-naksha-lib-circuit-breaker"))

                implementation(libs.commons.lang3)
                implementation(libs.commons.dbutils)
                implementation(libs.bundles.jackson)
            }
        }
        jvmTest {
            dependencies {
                implementation(kotlin("test-junit5"))
                implementation(libs.bundles.testing)
                // https://github.com/gradle/gradle/issues/34512
                runtimeOnly(libs.junit.platform.launcher)
            }
        }
    }
}

tasks {
    getByName<Jar>("jvmJar") { dependsOn("jvmProcessResources") }
    getByName<ProcessResources>("jvmTestProcessResources") { dependsOn("jvmProcessResources") }
    getByName<Test>("jvmTest") {
        useJUnitPlatform()
        maxHeapSize = "6g"
    }
}
setOverallCoverage(0.0) // only increasing allowed!
