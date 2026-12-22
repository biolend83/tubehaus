import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.compose")
}

val appVersion = providers.gradleProperty("app.version").get()
val okHttpVersion = providers.gradleProperty("okhttp.version").get()

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
        optIn.addAll("androidx.compose.material3.ExperimentalMaterial3Api", "androidx.compose.foundation.layout.ExperimentalLayoutApi")
    }
    // the shared code (engine, library, screens) is compiled into this module as plain sources
    sourceSets["main"].kotlin.srcDirs("src/main/kotlin", "../common/src", "../common/jvm")
    sourceSets["test"].kotlin.srcDirs("src/test/kotlin", "../common/test")
}

// Pretendard, the type face of the web app 1.0 (one copy for every platform: common/fonts)
sourceSets["main"].resources.srcDir("../common/fonts")
// SABR (JsSabr, BrowserSabr): the page scripts and yt-dlp's solver they run; not lite/, the sources sabr-lite.js is built from
sourceSets["main"].resources.srcDir("../common/sabr")
sourceSets["main"].resources.exclude("lite/**")
sourceSets["main"].resources.srcDir("../common/ejs")

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:$okHttpVersion")
    // QuickJS, the JavaScript engine SABR runs in (JsSabr)
    implementation("io.github.dokar3:quickjs-kt:1.0.5")
    implementation("io.coil-kt.coil3:coil-compose:3.2.0")
    implementation("com.squareup.okio:okio:3.10.2")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.2.0")
    implementation("net.java.dev.jna:jna:5.17.0")
    testImplementation("junit:junit:4.13.2")
}

// QuickJsRuntimeTest reads how much native memory the JVM holds (#651)
tasks.test { jvmArgs("-XX:NativeMemoryTracking=summary") }

// Linux: the window's class is set inside Java's X11 toolkit (LinuxIcon)
val x11Opens = if (System.getProperty("os.name").startsWith("Linux")) listOf("--add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED") else emptyList()
tasks.test { jvmArgs(x11Opens) }

compose.desktop {
    application {
        mainClass = "app.tubehaus.desktop.MainKt"
        // -Dsun.awt.noerasebackground: Windows doesn't paint a growing window white before the app draws it
        // memory: the heap starts small and, when the app idles, G1 gives back what it doesn't use (a light
        // concurrent check every two minutes). Tighter settings (a capped JIT code cache, a heap kept small with
        // MaxHeapFreeRatio, string deduplication) made playback stutter, so they are left at the JVM's defaults
        // 1 GB at most (it only grows as needed): 512 MB ran out on long scrolls on Linux and the window froze (Discord)
        jvmArgs += listOf("-Xmx1024m", "-Xms64m", "-XX:G1PeriodicGCInterval=120000", "-Dsun.awt.noerasebackground=true") + x11Opens
        nativeDistributions {
            // only the formats of the system it is built on (Compose refuses e.g. AppImage on macOS)
            val os = System.getProperty("os.name")
            when {
                os.startsWith("Windows") -> targetFormats(TargetFormat.Msi, TargetFormat.Exe)
                os.startsWith("Mac") -> targetFormats(TargetFormat.Dmg)
                else -> targetFormats(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.AppImage)
            }
            packageName = "TubeHaus"
            packageVersion = appVersion
            description = "YouTube on your own terms"
            vendor = "TubeHaus"
            copyright = "GPL-3.0"
            // libmpv-2.dll goes in resources/windows (not in git: see README)
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            modules("java.net.http", "jdk.unsupported", "jdk.httpserver")
            windows {
                menuGroup = "TubeHaus"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "6f1d1c8e-3c43-4a8e-9a55-1b6a8f2a7c11"
                iconFile.set(project.layout.projectDirectory.file("icon.ico"))
            }
            // macOS: libmpv comes inside the app (resources/macos, filled by CI from Homebrew), else Homebrew's or
            // MacPorts' mpv; the app isn't signed or notarized (right-click → Open the first time)
            macOS {
                bundleID = "io.github.biolend83.tubehaus"
                appCategory = "public.app-category.video"
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleURLName</key>
                                <string>io.github.biolend83.tubehaus</string>
                                <key>CFBundleURLSchemes</key>
                                <array>
                                    <string>tubehaus</string>
                                </array>
                            </dict>
                        </array>
                    """.trimIndent()
                }
                // macOS wants the first number above 0: 0.3.3 becomes 1.3.3 inside the bundle only (files keep 0.3.3)
                packageVersion = "1." + appVersion.substringAfter('.')
                project.layout.projectDirectory.file("icon.icns").asFile.takeIf { it.exists() }?.let { iconFile.set(it) }
            }
            // Linux uses the system's libmpv, else the app downloads it once from the release (MpvDownload.kt)
            linux {
                packageName = "tubehaus"
                debMaintainer = "biolend83 <258010694+biolend83@users.noreply.github.com>"
                menuGroup = "AudioVideo"
                appCategory = "Video"
                rpmLicenseType = "GPL-3.0-only"
                shortcut = true
                iconFile.set(project.layout.projectDirectory.file("src/main/resources/icon.png"))
            }
        }
        buildTypes.release.proguard { isEnabled.set(false) }
    }
}

// macOS: Control Center and the media keys (nowplaying/NowPlaying.swift, Apple's MediaPlayer) as a small
// library loaded into the app's process, in the jar as /nowplaying/libnowplaying.dylib; elsewhere none
val nowPlayingLib = tasks.register<Exec>("nowPlayingLib") {
    val src = layout.projectDirectory.file("nowplaying/NowPlaying.swift")
    val out = layout.buildDirectory.dir("generated/nowplaying")
    val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x86_64"
    inputs.file(src)
    outputs.dir(out)
    onlyIf { System.getProperty("os.name").startsWith("Mac") && File("/usr/bin/swiftc").exists() }
    doFirst { out.get().dir("nowplaying").asFile.mkdirs() }
    commandLine("/usr/bin/swiftc", "-O", "-emit-library", "-target", "$arch-apple-macos12", src.asFile.path,
        "-o", out.get().file("nowplaying/libnowplaying.dylib").asFile.path)
}
sourceSets["main"].resources.srcDir(nowPlayingLib)

// macOS: the comment translator (translate/Translate.swift, Apple's own translation, macOS 26+)
// goes into the jar as /translate/translate-mac; elsewhere, or without swiftc, there is none
// and the app hides the "Translate" links
val translateHelper = tasks.register<Exec>("translateHelper") {
    val src = layout.projectDirectory.file("translate/Translate.swift")
    val out = layout.buildDirectory.dir("generated/translate")
    val arch = if (System.getProperty("os.arch") == "aarch64") "arm64" else "x86_64"
    inputs.file(src)
    outputs.dir(out)
    onlyIf { System.getProperty("os.name").startsWith("Mac") && File("/usr/bin/xcrun").exists() }
    // the macOS 26 SDK is needed; on a build machine whose default Xcode is older, a newer
    // Xcode 26 next to it is used for this one step (the rest of the build keeps the default)
    File("/Applications").listFiles { f -> f.name.matches(Regex("Xcode_2[6-9][0-9.]*\\.app")) }
        ?.maxByOrNull { it.name }?.let { environment("DEVELOPER_DIR", "${it.path}/Contents/Developer") }
    doFirst { out.get().dir("translate").asFile.mkdirs() }
    commandLine("/usr/bin/xcrun", "swiftc", "-O", "-target", "$arch-apple-macos26", src.asFile.path, "-o", out.get().file("translate/translate-mac").asFile.path)
    // no macOS 26 SDK at all: the app is built without the helper and hides the "Translate" links
    isIgnoreExitValue = true
    doLast {
        if (executionResult.get().exitValue != 0) {
            out.get().file("translate/translate-mac").asFile.delete()
            logger.warn("translateHelper: no macOS 26 SDK here, the Mac app is built without comment translation")
        }
    }
}
sourceSets["main"].resources.srcDir(translateHelper)

// runs every engine call against YouTube: ./gradlew :desktop:engineCheck
tasks.register<JavaExec>("engineCheck") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.tubehaus.desktop.EngineCheckKt")
}

// when YouTube stops answering the player clients in clients.json: finds the ones that still work and rewrites the list
// ./gradlew :desktop:engineRepair
tasks.register<JavaExec>("engineRepair") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("app.tubehaus.desktop.EngineRepairKt")
}
// Windows installers use desktop/wix/main.wxs: jpackage's own, plus a step so that no uninstall or update ever
// deletes the install folder itself (see the file). Compose empties its jpackage resource folder (empty on Windows)
// when the task starts and passes it last, so while the task runs the file is kept in that folder.
tasks.withType<org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask>().configureEach {
    if (name.contains("Msi") || name.contains("Exe")) {
        val wxs = file("wix/main.wxs")
        val into = layout.buildDirectory.file("compose/tmp/resources/main.wxs")
        var keeper: Thread? = null
        doFirst {
            val to = into.get().asFile
            val until = System.currentTimeMillis() + 30 * 60_000
            keeper = Thread {
                try {
                    while (System.currentTimeMillis() < until) {
                        if (!to.isFile) runCatching { to.parentFile.mkdirs(); wxs.copyTo(to, overwrite = true) }
                        Thread.sleep(20)
                    }
                } catch (_: InterruptedException) {}
            }.apply { isDaemon = true; start() }
        }
        doLast { keeper?.interrupt() }
    }
}
