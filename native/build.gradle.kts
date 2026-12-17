// The engine and data for the Rust desktop app: the shared Kotlin code built by Kotlin/Native into a C library
// (libtubehaus), with no JVM. A build of its own, on a newer Kotlin than the app's (the QuickJS library needs it):
// ./gradlew -p native linkReleaseSharedMingwX64
plugins {
    kotlin("multiplatform") version "2.3.20"
    kotlin("plugin.serialization") version "2.3.20"
}

// single files from folders that also hold code for the JVM or the screens, copied together to build/shared
val c = "../common/src/app/tubehaus"
val j = "../common/jvm/app/tubehaus/engine"
val shared by tasks.registering(Sync::class) {
    from("$c/ui") { include("Strings.kt") }
    from(j) { include("YouTube.kt", "JsRuntime.kt", "RssState.kt") }
    // plain @Synchronized means the JVM's; spelled out it is the common one (a no-op on Native: only a count of failures)
    filesMatching("RssState.kt") { filter { it.replace("@Synchronized ", "@kotlin.jvm.Synchronized ") } }
    into(layout.buildDirectory.dir("shared"))
}

kotlin {
    listOf(mingwX64(), linuxX64(), linuxArm64(), macosArm64(), macosX64()).forEach {
        it.binaries.sharedLib { baseName = "tubehaus" }
    }
    compilerOptions {
        optIn.addAll("kotlinx.cinterop.ExperimentalForeignApi", "kotlin.experimental.ExperimentalNativeApi", "kotlin.io.encoding.ExperimentalEncodingApi")
    }
    sourceSets {
        nativeMain {
            // the shared engine and data, the interface text, and the JVM engine files that need nothing of Java
            kotlin.srcDirs("$c/engine", "$c/data", "$c/rec", "$c/patch", shared, "src")
            // Lengths keeps Compose state for the cards: src/LengthsNative.kt stands in for it
            kotlin.exclude("**/Lengths.kt")
            dependencies {
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.2")
                implementation("org.jetbrains.kotlinx:atomicfu:0.27.0")
                implementation("com.squareup.okio:okio:3.10.2")
                implementation("io.github.dokar3:quickjs-kt:1.0.5")
            }
        }

    }
}
