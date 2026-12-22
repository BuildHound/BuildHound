plugins {
    id("buildhound.gradle-embedded")
    alias(libs.plugins.kotlin.serialization)
    `java-gradle-plugin`
}

description = "Opt-in test-sharding addon: server-balanced LPT shard plans over Test tasks (plan 040)"

dependencies {
    implementation(projects.buildhoundCommons)
}

// TestKit functional tests, kept apart so a Gradle-version matrix can run them (plan 021).
val functionalTest: SourceSet = sourceSets.create("functionalTest")

dependencies {
    "functionalTestImplementation"(projects.buildhoundCommons)
    "functionalTestImplementation"(libs.kotlinx.serialization.json)
    "functionalTestImplementation"(libs.kotlin.test.junit5)
    "functionalTestImplementation"(libs.junit.jupiter)
    "functionalTestImplementation"(gradleTestKit())
    "functionalTestRuntimeOnly"(libs.junit.platform.launcher)
}

gradlePlugin {
    testSourceSets(functionalTest)
    plugins {
        create("buildhoundTestSharding") {
            id = "dev.buildhound.test-sharding"
            implementationClass = "dev.buildhound.sharding.TestShardingSettingsPlugin"
            displayName = "BuildHound test sharding"
            description = "Opt-in: fetch a server-balanced shard plan and split Test tasks across CI shards"
            tags = listOf("telemetry", "test-distribution", "build-performance")
        }
    }
}

val functionalTestTask = tasks.register<Test>("functionalTest") {
    description = "Runs TestKit functional tests for the test-sharding module"
    group = "verification"
    testClassesDirs = functionalTest.output.classesDirs
    classpath = functionalTest.runtimeClasspath
    useJUnitPlatform()
}

tasks.check {
    dependsOn(functionalTestTask)
}
