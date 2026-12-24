// Modules that ship inside a Gradle plugin and therefore run in the consumer's Gradle.
plugins {
    id("buildhound.kotlin-jvm")
}

embeddedInGradle(kotlin.compilerOptions, "compileClasspath")
dropGradleKotlinJars(kotlin)

tasks.withType<Test>().configureEach {
    // Tests run on the consumer floor. TestKit also spawns the fixture Gradle on this JVM, and
    // Gradle 8.14 cannot run on JDK 26. Compilation stays on the 26 toolchain (plan 011).
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
