plugins {
    id("buildhound.kotlin-jvm-base")
}

// Consumers on a 21 daemon must resolve and run us.
buildhoundJvmRelease(21)
