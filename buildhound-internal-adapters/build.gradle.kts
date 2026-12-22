plugins {
    id("buildhound.gradle-embedded")
    alias(libs.plugins.kotlin.serialization)
}

description = "Internal-adapters capture bundled with the core plugin: cache origin/keys, critical path, " +
    "deprecation + WARN-log warnings (plan 038/044). Uses internal Gradle APIs; dormant until a " +
    "buildhound { internalAdapters { } } toggle is set (plan 074)."

dependencies {
    // This module no longer declares a Gradle plugin (plan 074). Keep Gradle's public + internal
    // types compile-only so its runtime variant can be bundled without exporting the host Gradle,
    // Groovy, and Kotlin distribution into the Plugin Portal artifact (plan 092).
    compileOnly(gradleApi())
    implementation(projects.buildhoundCommons)

    testImplementation(gradleApi())
}
