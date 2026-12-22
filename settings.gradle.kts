pluginManagement {
    // Convention plugins shared by the modules below.
    includeBuild("buildhound-build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google\\.testing\\.platform.*")
                includeGroupByRegex("androidx\\..*")
            }
        }
        mavenCentral()
    }
}

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

rootProject.name = "buildhound"

// The server and what it is built from.
include(":buildhound-commons")
include(":buildhound-report")
include(":buildhound-server")

// Included only when present: the server image builds from a context holding just the modules above
// (buildhound-server/Dockerfile), and Gradle 9 rejects an included project without a directory. A
// full checkout has all of them.
listOf(
    "buildhound-gradle-plugin",
    // Bundled with the core plugin (plan 074), but a separate module: all internal-Gradle-API code is
    // quarantined here and dormant until a `buildhound { internalAdapters { } }` toggle is set.
    "buildhound-internal-adapters",
    // Test-sharding addon (plan 040): an opt-in settings plugin, shipped separately.
    "buildhound-addon-test-sharding",
    // MCP server (plan 042): a stdio read-only query surface over /v1. Never in the ingest image.
    "buildhound-mcp",
).forEach { module -> if (rootDir.resolve(module).isDirectory) include(":$module") }

// buildhound-ci-assets is intentionally not a Gradle module: it holds CI templates and
// shell assets that must be consumable without a JVM (see docs/architecture.md).
