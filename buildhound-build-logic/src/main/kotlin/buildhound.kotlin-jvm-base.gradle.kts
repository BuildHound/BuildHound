// Shared by every Kotlin/JVM module. Apply buildhound.kotlin-jvm or buildhound.kotlin-jvm-server,
// which add the Java release the module targets.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("dev.detekt")
}

buildhoundToolchain(kotlin)
buildhoundDetekt()

dependencies {
    testImplementation(kotlin("test"))
    testRuntimeOnly(catalog.findLibrary("junit-platform-launcher").get())
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
