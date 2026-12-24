import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("dev.detekt")
}

buildhoundToolchain(kotlin)
buildhoundDetekt()
embeddedInGradle(kotlin.compilerOptions, "jvmCompileClasspath")

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
            freeCompilerArgs.add("-Xjdk-release=21")
        }
        // Keeps the variant attribute at JVM 21: consumers on a 21 daemon must resolve us.
        attributes {
            attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21)
        }
    }

    sourceSets {
        commonTest.dependencies { implementation(kotlin("test")) }
        jvmTest.dependencies { runtimeOnly(catalog.findLibrary("junit-platform-launcher").get()) }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
