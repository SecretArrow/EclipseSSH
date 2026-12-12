import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    // No org.jetbrains.kotlin.android here: since AGP 9.0 Kotlin support is built
    // into the Android plugins, and applying the KGP android plugin on top of it
    // fails the build at configuration time. Compiler options live in the
    // android.kotlin block below (the built-in Kotlin DSL).
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "dev.eclipse.ssh"
    compileSdk = 37

    // Same NDK the workflows install and :freerdp / :linux pin. Left unset, the
    // module resolves its stripper from AGP's default NDK, and when the runner
    // has no such NDK AGP only warns and packages the libraries with their debug
    // symbols - the v1.21.0 draft shipped that way.
    ndkVersion = "29.0.13113456"

    defaultConfig {
        applicationId = "dev.eclipse.ssh"
        minSdk = 28
        targetSdk = 35
        versionCode = 73
        versionName = "1.23.15"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Release signing comes from keystore.properties (git-ignored) so the repo
        // never carries a keystore. When the file is absent the release build falls
        // back to the debug key, which keeps `assembleRelease` installable locally.
        create("release") {
            val keystoreFile = rootProject.file("keystore.properties")
            if (keystoreFile.exists()) {
                val props = Properties().apply { keystoreFile.inputStream().use(::load) }
                storeFile = rootProject.file(props.getProperty("storeFile") ?: "")
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
            // Stated rather than left to the default, which produced a v2-only APK. v3 is what
            // Android 9 and later verify with, and it is the scheme that carries a rotation proof, so
            // without it this key can never be rotated for already-installed copies. v1 stays off:
            // minSdk is 28, no installer here reads a JAR signature, and it is the scheme the
            // Janus-class attacks target. v4 needs an accompanying .idsig file that only `adb install
            // --incremental` consumes, so it would be a file nobody in this pipeline uses.
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
            enableV4Signing = false
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
                // The exact per-class keeps the androidTest pair needs (see
                // the file header for the derivation and regen procedure).
                "proguard-instrumentation.pro",
            )
            // ProGuard rule files included only in the test APK: its R8 pass
            // (minifyReleaseAndroidTestWithR8, live once testBuildType is
            // "release") does not read the proguardFiles above, and dies on
            // Truth's compile-time-only javax.lang.model references without
            // the dontwarn this file carries.
            testProguardFiles("test-proguard-rules.pro")
            val releaseSigning = signingConfigs.getByName("release")
            signingConfig =
                if (releaseSigning.storeFile != null) {
                    releaseSigning
                } else {
                    // The fallback itself is intended (see signingConfigs), but it must not be silent:
                    // a debug-signed artifact called "release" cannot be updated over a Play-signed
                    // install and carries the debug key's identity, and nothing else in the build output
                    // says so. Warn loudly rather than change the behaviour.
                    logger.warn(
                        "WARNING: keystore.properties is missing, so the release APK will be signed " +
                            "with the DEBUG key. It is not publishable and cannot upgrade an existing " +
                            "install. Provide keystore.properties to sign it for real.",
                    )
                    signingConfigs.getByName("debug")
                }
        }
    }

    buildFeatures {
        compose = true
    }

    // Cases that must hold on the host and on a device, kept in one directory and compiled into both
    // source sets rather than written twice. What earns a place here is a case whose answer depends on
    // the platform: the width table exists so that a device whose Unicode is years older than the
    // server's answers the same as one whose Unicode is current, and until this directory existed that
    // claim was only ever checked against the JVM's Unicode. A case with the same answer everywhere -
    // a mouse report's bytes, a UTF-8 decoder's - belongs in `test` alone, where it is cheaper.
    //
    // Both `java` and `kotlin` take the directory, because AGP keeps two lists and they are not the
    // same list: `java` carries the source set's Java directories and `kotlin` the Kotlin ones, and a
    // directory added to one does not appear in the other. This directory holds Kotlin, so it has to be
    // in the Kotlin list; it is in the Java list too because that is the list the variant's own source
    // model reports, and a directory present in both is one directory, not two.
    //
    // Nothing here may import a test framework the instrumentation classpath lacks: JUnit and Truth are
    // the whole list, on both sides.
    sourceSets {
        getByName("test").apply {
            java.srcDir("src/sharedTest/java")
            kotlin.srcDir("src/sharedTest/java")
        }
        getByName("androidTest").apply {
            java.srcDir("src/sharedTest/java")
            kotlin.srcDir("src/sharedTest/java")
        }
    }

    androidResources {
        // Drops every locale except English and Indonesian from the AndroidX libraries, which
        // otherwise carry ~80 translations each. The app's own strings are English only (there
        // is no values-in), so "in" here only keeps the framework/AndroidX Indonesian strings
        // for a future translation. Replaces defaultConfig.resourceConfigurations, which AGP
        // deprecated for locale filtering.
        localeFilters += listOf("en", "in")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Apache MINA SSHD touches java.nio.file / java.time APIs that need desugaring
        // to stay safe on API 28 devices.
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.addAll(
                "-opt-in=kotlin.ExperimentalUnsignedTypes",
                "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
                "-opt-in=kotlinx.coroutines.FlowPreview",
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
                "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            )
        }
    }

    packaging {
        // The Linux userspace execs proot and its loader directly out of
        // nativeLibraryDir, the one directory the system labels executable
        // (apk_data_file) for a targetSdk 29+ app. Without legacy packaging
        // the .so files stay inside the APK zip and are only mmap-able - there
        // would be no on-disk file to execve, and every userspace start would
        // die with EACCES. The cost is disk: the libs are extracted at install
        // instead of loaded from the APK.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes +=
                setOf(
                    "/META-INF/{AL2.0,LGPL2.1}",
                    "META-INF/DEPENDENCIES",
                    "META-INF/LICENSE*",
                    "META-INF/NOTICE*",
                    "META-INF/INDEX.LIST",
                    "META-INF/*.kotlin_module",
                    // bcprov-jdk18on (pulled in by vernacular-vnc) and jspecify both ship an OSGi
                    // container manifest at this multi-release-jar path. Android is not an OSGi
                    // runtime, so both copies are dead weight - but only this resource is dropped,
                    // not the whole `META-INF/versions/9` tree, whose classes D8 does consume.
                    "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                )
            // MINA SSHD resolves its security providers / factories through
            // META-INF/services, so those entries must survive packaging.
            pickFirsts += setOf("META-INF/services/**")
        }
    }

    splits {
        // Per-ABI release APKs for the GitHub-release path, where the user picks
        // the file and the smaller per-ABI APK (a fifth of the universal one's
        // native payload on a 64-bit phone) is the better download. They cannot
        // simply be on, though: AGP - still, as of 9.4.0 - refuses to build a
        // bundle while splits are enabled, because PerModuleBundleTask reads the
        // shared shrunk-resources directory expecting exactly one file and finds
        // five (issuetracker.google.com/402800800). So splits engage only for an
        // invocation that explicitly assembles release APKs and names no bundle
        // task; anything else - a combined `assembleRelease bundleRelease`, a
        // lint, a test, a debug assemble for instrumentation - gets the
        // universal behavior instead of a crashed bundle. The release workflows
        // run the bundle first and the APKs second, in that order, because the
        // leftover per-ABI files would crash a *later* bundle task just the
        // same. `isUniversalApk` keeps one fat APK for anyone who cannot tell
        // their ABI or is on an emulator image that lies about it.
        abi {
            val tasksLower = gradle.startParameter.taskNames.map { it.lowercase() }
            val bundleInInvocation = tasksLower.any { it.contains("bundle") }
            val assemblingReleaseApks = tasksLower.any { it.contains("assemblerelease") }
            isEnable = assemblingReleaseApks && !bundleInInvocation
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    // Android App Bundle (AAB) configuration. The AAB is the format the
    // Google Play Store requires for new app submissions. Play generates
    // per-ABI / per-density / per-language APK splits from the AAB at
    // install time, so the build does not need to do that work.
    bundle {
        language {
            enableSplit = true
        }
        density {
            enableSplit = true
        }
        abi {
            enableSplit = true
        }
    }

    // Deliberately no per-ABI versionCode offset. The usual scheme - adding 1, 2, 3, 4 to the base -
    // exists because Play needs to order the variants it serves for one device, and distribution here
    // is a GitHub release and a plain HTTP server, where the user picks the file. Distinct codes would
    // instead mean that switching from the universal APK to a per-ABI one can read as a downgrade and
    // be refused by the installer, and that "1.1.0" would name five different version codes.

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all { test ->
                // Robolectric pulls in Conscrypt, which extracts its native library into
                // java.io.tmpdir on first use. Where /tmp is a small tmpfs that write fails,
                // and Conscrypt rethrows it as UnsatisfiedLinkError, which fails every
                // Robolectric test for a reason that looks nothing like disk pressure.
                // Keeping the temp directory under build/ makes it independent of the host's
                // /tmp and lets `clean` reclaim it.
                val jvmTmpDir =
                    layout.buildDirectory
                        .dir("tmp/unit-test-jvm")
                        .get()
                        .asFile
                test.doFirst { jvmTmpDir.mkdirs() }
                test.systemProperty("java.io.tmpdir", jvmTmpDir.absolutePath)
                // Robolectric's own MavenDependencyResolver downloads android-all-instrumented
                // at test runtime, straight from repo1.maven.org, bypassing Gradle's repositories
                // (the settings.gradle.kts mirror does not cover it). It honors these system
                // properties instead. The mirror below is a read-through cache of Central serving
                // the identical bytes; it exists because repo1 has been answering runner IPs
                // with HTTP 429 on the ~100MB jar while returning 200 for the .pom, which fails
                // the unit job with 84 classMethod errors that look like a code regression but
                // are pure infra.
                test.systemProperty("robolectric.dependency.repo.id", "aliyun")
                test.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/public")
                // Gradle gives test JVMs 512m. That is enough for plain JVM tests but not for
                // Compose under Robolectric at sdk 35: the android-all jar, a full semantics tree
                // and Robolectric's ShadowTrace section deque together exhaust it mid-test, and it
                // surfaces as an OutOfMemoryError inside text measurement rather than anything that
                // points at the heap size.
                test.maxHeapSize = "1536m"
                // The same provider scoping EclipseApp installs at startup — see
                // EclipseApp.scopeSshdSecurityProviders. The unit-test JVM needs it set from the
                // outside because sshd reads it in a static initializer, and here there is no
                // Application to get in first: Robolectric tests touch sshd inside a sandbox
                // classloader, and a provider registered by name from *there* lands in the
                // process-wide java.security.Security while carrying sandbox-loaded classes.
                // Plain JVM tests running later then resolve "EdDSA" to that provider and every
                // Ed25519 key fails to parse against classes from the other loader — a real
                // failure with a cause nothing in the failing test points at, and one that
                // depended on which tests happened to run first.
                //
                // Spelled out here because a Gradle script cannot read the app's own constants.
                // EclipseAppTest asserts that the running test JVM really has every property
                // EclipseApp.SSHD_PROVIDER_SCOPING names, so these two drifting apart fails the
                // build rather than silently reinstating the shared registration.
                listOf("BC", "EdDSA").forEach { provider ->
                    test.systemProperty("org.apache.sshd.security.provider.$provider.useNamed", "false")
                }
                // Robolectric runs the app as debuggable, so EclipseApp's own logging rule leaves
                // sshd's slf4j-simple output at DEBUG: a packet-level commentary of every embedded
                // server and client the suite starts. Gradle turns each line into a test-output
                // event — worker-to-build-process IPC plus an entry in the binary results — and a
                // full suite produces megabytes of it, thousands of events a minute, all of it
                // routine. The cost is not the disk: a run that wedges with this firehose on stops
                // mid-write in both report files and reports nothing at all, where the same run at
                // WARN leaves readable results up to the wedge. Every sshd failure path logs at
                // WARN or ERROR, so a failing suite stays diagnosable — the DEBUG detail belongs
                // to a local run, where `-Dorg.slf4j.simpleLogger.defaultLogLevel=debug` puts it
                // back. Set here rather than by EclipseApp because the property has to exist
                // before the first logger is created, and EclipseApp yields to a property the
                // host already set.
                test.systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
                // ConnectBot termlib's TerminalEmulator loads libjni_cb_term.so via System.loadLibrary
                // in a static initializer, and the unit-test JVM (Robolectric) has no Android
                // classloader to find it through. The Android .so from the AAR links against bionic
                // libc (with version symbols like `LIBC`) that glibc does not provide, so it cannot
                // load on the host. The fix is to build a host .so from the termlib C++/C source —
                // the same path termlib's own build takes (cmakeBuildHost) — which links against
                // glibc directly and has no Android dependency.
                //
                // The termlib source tree is a sibling repo at ../termlib (cloned alongside EclipseSSH
                // for the migration). The .so is one C++ translation unit (Terminal.cpp) plus the
                // libvterm C sources compiled as a static archive; g++/gcc are on the CI runner.
                val termlibSrcDir = rootProject.projectDir.resolveSibling("termlib")
                val nativeHostDir =
                    layout.buildDirectory
                        .dir("native-test-lib")
                        .get()
                        .asFile
                // jniInclude/objDir are resolved here, at configuration time, and NOT inside the
                // doFirst below: a task action reaching for project-scoped objects (providers,
                // layout, the script's logger) makes the configuration-cache store fail the whole
                // build — a failure that only surfaced once the suite first ran green, because the
                // store phase is reached only after the tasks it serializes have succeeded. The
                // doFirst body closes over plain values (Files, Strings) and the task's own logger.
                val jniInclude = (providers.systemProperty("java.home").get() + "/include")
                val jniIncludeLinux = "$jniInclude/linux"
                val objDir =
                    layout.buildDirectory
                        .dir("native-test-obj")
                        .get()
                        .asFile
                test.doFirst {
                    nativeHostDir.mkdirs()
                    objDir.mkdirs()
                    if (!termlibSrcDir.isDirectory) {
                        test.logger.warn("termlib source not found at ${termlibSrcDir.absolutePath}; native tests will fail")
                        return@doFirst
                    }
                    val cppDir = termlibSrcDir.resolve("lib/src/main/cpp")
                    val vtermSrc = cppDir.resolve("libvterm/src")
                    // Compile libvterm C sources to .o (gcc, because libvterm is C).
                    val vtermFiles =
                        listOf("encoding", "keyboard", "mouse", "parser", "pen", "screen", "state", "unicode", "vterm")
                    for (name in vtermFiles) {
                        val proc =
                            ProcessBuilder(
                                "gcc",
                                "-c",
                                "-fPIC",
                                "-I$cppDir/libvterm/include",
                                "-DVTERM_STATIC",
                                vtermSrc.resolve("$name.c").absolutePath,
                                "-o",
                                objDir.resolve("$name.o").absolutePath,
                            ).redirectErrorStream(true).start()
                        val out = proc.inputStream.bufferedReader().readText()
                        if (proc.waitFor() != 0) {
                            test.logger.warn("libvterm $name.c compile failed: $out")
                        }
                    }
                    // Archive libvterm objects into a static lib.
                    val arProc =
                        ProcessBuilder(
                            "ar",
                            "rcs",
                            objDir.resolve("libvterm.a").absolutePath,
                        ).redirectErrorStream(true).start()
                    arProc.inputStream.bufferedReader().readText()
                    arProc.waitFor()
                    for (name in vtermFiles) {
                        val addProc =
                            ProcessBuilder(
                                "ar",
                                "rs",
                                objDir.resolve("libvterm.a").absolutePath,
                                objDir.resolve("$name.o").absolutePath,
                            ).redirectErrorStream(true).start()
                        addProc.inputStream.bufferedReader().readText()
                        addProc.waitFor()
                    }
                    // Compile + link Terminal.cpp against libvterm.a → libjni_cb_term.so (g++).
                    val linkProc =
                        ProcessBuilder(
                            "g++",
                            "-std=c++17",
                            "-shared",
                            "-fPIC",
                            "-I$jniInclude",
                            "-I$jniIncludeLinux",
                            "-I$cppDir/libvterm/include",
                            "-DVTERM_STATIC",
                            cppDir.resolve("Terminal.cpp").absolutePath,
                            objDir.resolve("libvterm.a").absolutePath,
                            "-o",
                            File(nativeHostDir, "libjni_cb_term.so").absolutePath,
                        ).redirectErrorStream(true).start()
                    val linkOut = linkProc.inputStream.bufferedReader().readText()
                    if (linkProc.waitFor() != 0) {
                        test.logger.warn("libjni_cb_term.so link failed: $linkOut")
                    }
                }
                test.systemProperty("java.library.path", nativeHostDir.absolutePath)
                test.jvmArgs("-Djava.library.path=${nativeHostDir.absolutePath}")
                // The default condensed format prints only the exception class and one frame —
                // `IllegalStateException at SomeTest.kt:289` — which names the wait that timed out
                // but not what it was waiting *for*: the describe() strings and assertion diffs
                // that say what actually happened live in the message body. CI diagnoses from the
                // job log alone (the reports artifact uploads are the first casualty of the
                // account's artifact-storage quota), so a failing Robolectric suite has to be
                // readable straight from the log.
                test.testLogging {
                    events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    showCauses = true
                    showStackTraces = true
                }
            }
        }
    }

    lint {
        warningsAsErrors = false
        abortOnError = false
        // NullSafeMutableLiveData ships in lifecycle's bundled lint checks and throws
        // NoClassDefFoundError while loading its own UAST handler, which aborts
        // lintAnalyze/lintVitalAnalyze with an exception rather than a finding — so
        // abortOnError above cannot absorb it, and because lintVitalRelease is a
        // dependency of assembleRelease it blocks the release build outright.
        // The check only inspects LiveData fields and this app has none (Compose +
        // StateFlow throughout), so it can never report anything here.
        disable += "NullSafeMutableLiveData"
    }
}

// Both sshd-common and sshd-sftp ship META-INF/services/java.nio.file.spi.FileSystemProvider.
// On the host JVM (unit tests) the JDK's ServiceLoader then instantiates
// SftpFileSystemProvider, which fails under Robolectric's sandbox classloaders and
// breaks every java.nio.file call. Android is unaffected (the platform hardcodes
// its providers), so tests use copies of both jars without that registration.
// Gradle 9.6 deprecates the `by configurations.creating` / `by tasks.registering`
// property delegates; create()/register() with the same name keeps the val's
// type (Configuration / TaskProvider) and the config-cache discipline below.
val strippedSshd =
    configurations.create("strippedSshd") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
dependencies {
    strippedSshd(libs.sshd.common)
    strippedSshd(libs.sshd.sftp)
}

val stripSshdServices =
    tasks.register("stripSshdServices") {
        val outCommon = layout.buildDirectory.file("sshd-nosvc/sshd-common-nosvc.jar")
        val outSftp = layout.buildDirectory.file("sshd-nosvc/sshd-sftp-nosvc.jar")
        inputs.files(strippedSshd.incoming.artifacts.artifactFiles)
        outputs.file(outCommon)
        outputs.file(outSftp)
        doLast {
            // Local function: keeps the closure free of script-object references so
            // the task stays configuration-cache compatible.
            fun stripProviderRegistrations(
                src: File,
                dest: File,
            ) {
                dest.parentFile.mkdirs()
                ZipFile(src).use { zip ->
                    ZipOutputStream(dest.outputStream().buffered()).use { zos ->
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (e.name == "META-INF/services/java.nio.file.spi.FileSystemProvider") continue
                            zos.putNextEntry(ZipEntry(e.name))
                            zip.getInputStream(e).use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
                }
            }
            val sshdJars = inputs.files.filter { it.name.startsWith("sshd-") && it.name.endsWith(".jar") }
            stripProviderRegistrations(sshdJars.first { it.name.startsWith("sshd-common") }, outCommon.get().asFile)
            stripProviderRegistrations(sshdJars.first { it.name.startsWith("sshd-sftp") }, outSftp.get().asFile)
        }
    }

configurations.configureEach {
    // Keep the full jars for the app; tests use the stripped copies above.
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        exclude(group = "org.apache.sshd", module = "sshd-sftp")
        exclude(group = "org.apache.sshd", module = "sshd-common")
    }
}

/**
 * Writes the Room schema to `app/schemas` on every compilation.
 *
 * The database is at version 11 with hand-written migrations for 2 through 11, but `exportSchema` was
 * off, so none of those migrations could be verified and no future one could be written against a
 * known starting point: Room's own `MigrationTestHelper` and its "did the migration produce the schema
 * the entities describe" check both read these JSON files. Turning it on now records the shape that
 * shipped, which is the last moment it can be recorded for free - see the destructive-fallback note in
 * AppModule.
 */
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// Dependency locking. Pinned resolution is what makes the build
// reproducible: the version catalog is the *requested* version, and the
// lockfile is the *resolved* version, including every transitive
// coordinate. Without the lockfile, a future run can resolve
// `androidx.compose.ui` to a different patch release and produce a
// different APK without the build noticing.
//
// Run `./gradlew --write-locks` once to populate `app/gradle.lockfile`,
// commit the file, and the CI check refuses to merge a lockfile that is out
// of date: ci.yml's assemble job asks `:app:dependencies` for the same
// configuration with no `--write-locks` and fails on the report when a
// coordinate comes back FAILED, which is what a catalog bump with no matching
// lockfile looks like. A dependency bot can edit the catalog and nothing else,
// so its bumps arrive red until the lockfile is regenerated on a runner and
// committed with them - see #130 and PR #132.
dependencyLocking {
    lockAllConfigurations()
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.splashscreen)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.biometric)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    // Debug-only, and deliberately kept with no @Preview in the tree: this is what makes the
    // Compose hierarchy visible to Android Studio's Layout Inspector. Its ui-tooling-preview
    // sibling used to be declared as `implementation`, which shipped the preview annotations in
    // the release APK for nothing; it arrives here transitively when a preview is added back.
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    // Nothing here imports androidx.navigation - there is no NavHost in the app, the single
    // Activity switches screens on its own state. It is in the graph regardless, because
    // hilt-navigation-compose (which is where `hiltViewModel` comes from) depends on it, and the
    // version *it* asks for is 2.5.1. Stated as a constraint rather than as an `implementation`:
    // the version needs pinning forward, but declaring a dependency this module never imports
    // would tell the next reader that some screen navigates through it.
    constraints {
        implementation(libs.androidx.navigation.compose)
    }
    implementation(libs.hilt.work)
    ksp(libs.hilt.compiler)
    ksp(libs.hilt.ext.compiler)

    implementation(libs.sshd.core)
    implementation(libs.sshd.common)
    implementation(libs.sshd.sftp)
    implementation(libs.eddsa)
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.simple)

    // Archive codecs for View Archive: ZIP central-directory reads and TAR streaming from
    // commons-compress, XZ from tukaani. Runtime scope is enough - nothing these libraries
    // expose leaks into the app's API surface, they are wrapped behind the archive engine.
    // The dependency-lockfile check in ci.yml pins the transitive closure; the three commons
    // children (io, lang3, codec) arrive from commons-compress's own POM.
    implementation(libs.commons.compress)
    implementation(libs.xz)

    // The RFB (VNC) half of the remote-desktop viewer, spoken over a plain Socket that the
    // VNC engine runs through an ad-hoc SSH local forward. Pinned to a JitPack commit SHA -
    // see the version catalog note.
    implementation(libs.vernacular.vnc)

    // The full Bouncy Castle provider, which vernacular-vnc also pulls in transitively for
    // its auth path. Declared here as well because EclipseApp.replacePlatformBouncyCastle
    // installs it at startup so MINA sshd's curve resolution survives the platform's
    // stripped same-name provider — see that function for the crash this prevents. An
    // explicit edge fails the build if the VNC library ever drops its dependency, instead
    // of quietly removing the provider the whole SSH stack initialises against.
    implementation(libs.bouncycastle.prov)

    // === Terminal engine (ConnectBot termlib, Apache-2.0; bundled libvterm is MIT) ===
    // The official ConnectBot terminal library: a libvterm-backed TerminalEmulator
    // (JNI `jni_cb_term` for all four ABIs, packaged in the AAR) plus the Compose
    // Terminal() renderer (keyboard/IME, selection, scrollback, pinch-to-zoom).
    // The app owns the transport and feeds it through TerminalChannel's byte
    // stream — see TerminalSessionController for the pump, and NOTICE for the
    // upstream licenses. 0.3.15 is pinned from Maven Central, the same release
    // the ConnectBot app itself ships.
    implementation(libs.termlib)

    // The RDP engine's JNI wrapper and native libraries.
    implementation(project(":freerdp"))

    // The Ubuntu Linux userspace: the PTY bridge JNI wrapper plus the
    // proot/loader artifacts the runtime execs out of nativeLibraryDir
    // (see linux/build.gradle.kts).
    implementation(project(":linux"))

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.work.testing)
    // Compose UI testing on the JVM. Robolectric can drive the real MainActivity and assert against
    // the semantics tree, so the navigation flows in NavigationRobolectricTest run in an ordinary
    // `testDebugUnitTest` — no emulator, and at sdk 35 rather than whatever image is installed. The
    // instrumentation copy in androidTest stays as the real-device signal.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.junit)
    // Stripped copies of sshd-common + sshd-sftp for unit tests (see above).
    testImplementation(files(tasks.named("stripSshdServices")))

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    // Room migrations are also exercised against the device's real SQLite, not just Robolectric's.
    androidTestImplementation(libs.androidx.room.testing)
    // Releases the test activity when a Compose UI test finishes.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
