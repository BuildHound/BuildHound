plugins {
    id("buildhound.kotlin-jvm-server")
    alias(libs.plugins.kotlin.serialization)
    application
}

description = "Multi-tenant ingestion service and dashboard backend (Ktor)"

application {
    mainClass = "dev.buildhound.server.ApplicationKt"
}

dependencies {
    implementation(projects.buildhoundCommons)
    // Shared payload-rendering channel (plan 017): the dashboard serves the same timeline
    // renderer the HTML artifact inlines. buildhound-report is dependency-free by rule
    // (architecture §1), so nothing transitive arrives — resources plus one object.
    implementation(projects.buildhoundReport)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.rate.limit)
    implementation(libs.ktor.server.auto.head.response)
    implementation(libs.ktor.serialization.kotlinx.json)
    // Outbound HTTP for CI connectors (plan 028): the CIO engine is pure-JVM (no native deps).
    // Timeline JSON is parsed defensively via JsonElement (schema-drift tolerant), so no client
    // content-negotiation is needed.
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.logback.classic)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)
    implementation(libs.hikaricp)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit)
}

// The OpenAPI spec (plan 042) has a single source of truth in docs/api/openapi.yaml; copy it onto the
// classpath at build time (served at GET /openapi.yaml) so a committed resource twin can never drift.
tasks.named<Copy>("processResources") {
    from(rootProject.file("docs/api/openapi.yaml")) { into("api") }
}
