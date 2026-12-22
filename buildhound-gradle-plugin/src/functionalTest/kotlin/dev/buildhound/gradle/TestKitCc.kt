package dev.buildhound.gradle

import org.junit.jupiter.api.Tag

/** Marks the classes that call [testkitCcFlag]; the only ones the CC-off run repeats (plan 112). */
internal const val TESTKIT_CC_TAG = "testkit-cc"

/**
 * Inner-build configuration-cache mode for the TestKit suite (plan 021), chosen by the
 * `buildhound.testkit.cc` system property (`on` default / `off`) that the `functionalTest`
 * Gradle task forwards from the `-Pbuildhound.testkit.cc` property. CI adds one blocking
 * `-Pbuildhound.testkit.cc=off` job, which runs only the classes tagged [TESTKIT_CC_TAG].
 *
 * The caller must carry that tag: without it the class would silently be missing from that job.
 *
 * Tests that pin configuration-cache semantics themselves (store/hit/disabled, CC-reuse
 * survival, isolated projects) do NOT use this — they pass explicit flags via the
 * `runnerExplicit` variant so they stay meaningful regardless of the harness mode.
 */
internal fun testkitCcFlag(): String {
    val callerIsTagged =
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { frames ->
            frames.anyMatch { frame ->
                frame.declaringClass.getAnnotationsByType(Tag::class.java).any { it.value == TESTKIT_CC_TAG }
            }
        }
    check(callerIsTagged) { "Tag this test class with TESTKIT_CC_TAG, or the CC-off job will skip it" }
    return if (System.getProperty("buildhound.testkit.cc", "on").equals("off", ignoreCase = true)) {
        "--no-configuration-cache"
    } else {
        "--configuration-cache"
    }
}
