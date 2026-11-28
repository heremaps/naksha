import java.time.Instant

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    // we use this, ones we're back to java, currently it breaks the multi-platform build!
    // alias(libs.plugins.jmh)
}

description = gatherDescription()

kotlin {
    jvm { }
    js { }
    sourceSets {
        commonMain {
            dependencies {
                api(kotlin("reflect"))
                api(libs.kotlinx.datetime.get().toString()) {
                    exclude(group = "org.jetbrains.annotations")
                }
            }
        }
        jvmMain {
            dependencies {
                api(libs.jetbrains.annotations)
                api(libs.lz4.java)
                api(libs.slf4j.api) // https://mvnrepository.com/artifact/org.slf4j

                implementation(libs.fastdouble)
                implementation(libs.jackson.kotlin)
                implementation(libs.gson)
                implementation(libs.jsonio)
                implementation(libs.fastjson)
                implementation(libs.slf4j.console)
                implementation(libs.jts.core)
                implementation(libs.jts.io.common)
                // implementation(libs.simdjson) // Ones we have Java 25 !
            }
            resources.setSrcDirs(resources.srcDirs + "${layout.buildDirectory}/dist/js/productionExecutable/")
        }
        jsMain {
            dependencies {
            }
        }
        commonTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }
        jvmTest {
            dependencies {
                implementation(kotlin("test-junit5"))
                implementation(libs.bundles.testing)
                runtimeOnly(libs.junit.platform.launcher) // https://github.com/gradle/gradle/issues/34512
            }
        }
    }
}

val versionJsonFile = layout.buildDirectory.file("generated/naksha/version.json")
val nakshaVersionFile = file("src/commonMain/kotlin/naksha/model/NakshaVersion.kt")
val generateVersionFile by tasks.registering {
    doLast {
        versionJsonFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("""{
  "version": "${project.version}",
  "buildTime": "${Instant.now()}"
}""")
        }
        val source = nakshaVersionFile.readText()
        val pattern = Regex("""const val CURRENT = "([^"]+)"""")
        val current = pattern.find(source)?.groupValues?.get(1) ?: error("NakshaVersion.CURRENT not found")
        if (current != project.version.toString()) {
            nakshaVersionFile.writeText(pattern.replace(source, "const val CURRENT = \"${project.version}\""))
        }
    }
}

tasks.named<ProcessResources>("jvmProcessResources") {
    dependsOn(generateVersionFile)
    from(versionJsonFile)
}

setOverallCoverage(0.0) // only increasing allowed!
