plugins {
    id("buildhound.kotlin-jvm-base")
}

// The server ships on a JRE we control, so it targets Java 25 LTS (plan 111). This gives
// `buildhound.toolchain` a floor of 25 for the server: an older JDK cannot compile it.
buildhoundJvmRelease(25)
