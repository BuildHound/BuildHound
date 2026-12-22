import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinCommonCompilerOptions
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

internal val Project.catalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

/**
 * JDK 26 compiles the code while bytecode and API stay on Java 21 (plan 011). `buildhound.toolchain`
 * overrides the compiler JDK. The vendor is only pinned on the default path, so any locally
 * installed JDK can serve an override.
 */
internal fun Project.buildhoundToolchain(kotlin: KotlinProjectExtension) {
    val version = providers.gradleProperty("buildhound.toolchain").orNull?.toIntOrNull() ?: 26
    kotlin.jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(version))
        if (version == 26) vendor.set(JvmVendorSpec.ADOPTIUM)
    }
}

/**
 * For code that rides the Gradle settings classpath: it runs on Gradle's *embedded* Kotlin stdlib
 * (2.0 on Gradle 8.14, the support floor), where newer stdlib APIs throw NoSuchMethodError
 * (architecture §2 rule 10). The pin is deliberate, so the compiler's "2.0 is deprecated" advisory
 * is silenced rather than the version bumped.
 */
internal fun KotlinCommonCompilerOptions.embeddedInGradle() {
    apiVersion.set(KotlinVersion.KOTLIN_2_0)
    freeCompilerArgs.add("-Xsuppress-version-warnings")
}

internal fun Project.buildhoundDetekt() {
    configure<DetektExtension> {
        toolVersion.set(catalog.findVersion("detekt").get().requiredVersion)
        config.setFrom(rootProject.layout.projectDirectory.file("gradle/detekt/detekt.yml"))
    }
}
