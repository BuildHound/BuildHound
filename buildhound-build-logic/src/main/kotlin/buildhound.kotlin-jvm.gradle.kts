import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("dev.detekt")
}

buildhoundToolchain(kotlin)
buildhoundDetekt()

java {
    // Keeps the variant attribute at JVM 21: consumers on a 21 daemon must resolve us.
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.add("-Xjdk-release=21")
    }
}

tasks.withType<JavaCompile>().configureEach {
    // javac's equivalent of -Xjdk-release, so a .java file can't silently link against >21 APIs.
    options.release.set(21)
}

dependencies {
    testImplementation(kotlin("test"))
    testRuntimeOnly(catalog.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
