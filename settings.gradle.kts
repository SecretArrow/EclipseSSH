pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Mirror first: Maven Central has been answering 429 to this sandbox's IP, and the
        // mirror serves the identical artifact bytes. Central stays second for anything the
        // mirror lacks. (Robolectric's runtime resolver has its own mirror wiring - see below.)
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        mavenCentral()
        // JitPack serves vernacular-vnc (com.github.maragung:vernacular-vnc), which has no
        // Maven Central release. It is a build-time artifact host, not a plugin source, so
        // it belongs here rather than in pluginManagement.
        maven { url = uri("https://jitpack.io") }
        // Robolectric's android-all-instrumented jars are not Gradle dependencies - they
        // are fetched at test runtime by Robolectric's own MavenDependencyResolver straight
        // from repo1.maven.org, ignoring the repositories above. That resolver honors the
        // robolectric.dependency.repo.* system properties, so a fallback mirror is wired
        // through the test task's systemProperties in app/build.gradle.kts (see the
        // robolectric.properties comment there). This mirror exists because repo1 has been
        // returning HTTP 429 to runner IPs for the ~100MB jar while answering the .pom
        // with 200, which fails the unit job with 84 classMethod errors that look like a
        // code regression but are not. The mirror is a read-through cache of Central and
        // serves the identical artifact bytes.
    }
}

rootProject.name = "EclipseSSH"
include(":app")

// The RDP engine's native half: the JNI wrapper over a pinned, Gradle-fetched
// FreeRDP tarball (see freerdp/build.gradle.kts). Not yet on :app's classpath -
// it is wired in when the RdpTunnel engine lands, so for now CI builds and
// verifies the module standalone.
include(":freerdp")

// The Ubuntu Linux userspace's native half: the PTY bridge JNI wrapper plus a
// pinned, Gradle-fetched proot/talloc cross-build (see linux/build.gradle.kts
// for why this proot fork and how it survives the targetSdk 29+ W^X rules).
// Wired into :app, unlike :freerdp - the userspace feature ships with it.
include(":linux")
