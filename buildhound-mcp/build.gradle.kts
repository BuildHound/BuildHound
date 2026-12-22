plugins {
    id("buildhound.kotlin-jvm")
    alias(libs.plugins.kotlin.serialization)
    application
}

description = "Opt-in read-only MCP server: a stdio query surface over the BuildHound /v1 API (plan 042)"

application {
    mainClass = "dev.buildhound.mcp.MainKt"
}

dependencies {
    // Deliberately dependency-light: only kotlinx-serialization for JSON-RPC framing + the JDK
    // HttpClient for the outbound read GET. No MCP SDK (0.x, API-churning) is pulled in — the
    // read-only surface is small enough to speak JSON-RPC-over-stdio directly (see README).
    implementation(libs.kotlinx.serialization.json)
}
