import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinCommonCompilerOptions
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

internal val Project.catalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

/**
 * JDK 26 compiles the code while bytecode and API stay on Java 21 (plan 011), or 25 for the server
 * (plan 111). `buildhound.toolchain`
 * overrides the compiler JDK. The vendor is only pinned on the default path, so any locally
 * installed JDK can serve an override. It must match the `distribution` CI installs, or Gradle
 * ignores that JDK and downloads another (plan 117).
 */
internal fun Project.buildhoundToolchain(kotlin: KotlinProjectExtension) {
    val version = providers.gradleProperty("buildhound.toolchain").orNull?.toIntOrNull() ?: 26
    kotlin.jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(version))
        if (version == 26) vendor.set(JvmVendorSpec.AZUL)
    }
}

/** Pins bytecode, API and the published variant attribute to one Java [release]. */
internal fun Project.buildhoundJvmRelease(release: Int) {
    configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.toVersion(release)
        targetCompatibility = JavaVersion.toVersion(release)
    }
    configure<KotlinJvmProjectExtension> {
        compilerOptions {
            jvmTarget.set(JvmTarget.fromTarget(release.toString()))
            freeCompilerArgs.add("-Xjdk-release=$release")
        }
    }
    // javac's equivalent of -Xjdk-release, so a .java file can't silently link against newer APIs.
    tasks.withType<JavaCompile>().configureEach { options.release.set(release) }
}

/**
 * For code that rides the Gradle settings classpath: it runs on Gradle's *embedded* Kotlin stdlib
 * (2.0 on Gradle 8.14, the support floor), where newer stdlib APIs throw NoSuchMethodError
 * (architecture §2 rule 10). Main code therefore compiles against that stdlib, so a newer API does
 * not resolve. `apiVersion` cannot express 2.0 any more; 2.2 is the lowest Kotlin 2.5 accepts, and
 * its deprecation advisory is silenced because the pin is deliberate.
 */
internal fun Project.embeddedInGradle(options: KotlinCommonCompilerOptions, compileClasspath: String) {
    options.apiVersion.set(KotlinVersion.KOTLIN_2_2)
    options.freeCompilerArgs.add("-Xsuppress-version-warnings")
    val stdlib = catalog.findVersion("kotlin-embedded-stdlib").get().requiredVersion
    configurations.named { it == compileClasspath }.configureEach {
        resolutionStrategy.force("org.jetbrains.kotlin:kotlin-stdlib:$stdlib")
    }
}

/**
 * `gradleApi()` is a file dependency that adds the running Gradle's own, newer Kotlin jars, which a
 * forced version does not reach. Drops them, so the floor's stdlib is the only one main code sees.
 */
internal fun Project.dropGradleKotlinJars(kotlin: KotlinJvmProjectExtension) {
    val floorStdlib = "kotlin-stdlib-${catalog.findVersion("kotlin-embedded-stdlib").get().requiredVersion}.jar"
    kotlin.target.compilations.named("main") {
        compileDependencyFiles = compileDependencyFiles.filter { jar ->
            jar.name == floorStdlib || !jar.name.matches(Regex("kotlin-(stdlib|reflect)-.*\\.jar"))
        }
    }
}

internal fun Project.buildhoundDetekt() {
    configure<DetektExtension> {
        toolVersion.set(catalog.findVersion("detekt").get().requiredVersion)
        config.setFrom(rootProject.layout.projectDirectory.file("gradle/detekt/detekt.yml"))
    }
}
