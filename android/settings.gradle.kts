// Android project root (P2-1a). Standalone gradle root - same pattern as backend/ and mesh-core/
// (repo root has no settings.gradle; CI android-build job runs `cd android && gradle ...`).
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // PREFER_PROJECT (default): session-local sandbox mirror init scripts may add repos
    // (D43 pattern); CI has no init script and resolves against google/mavenCentral only.
    repositories {
        mavenLocal() // M-4b (D78): com.ridehailing:mesh-core lands here via publishToMavenLocal
        google()
        mavenCentral()
    }
}

rootProject.name = "ride-hailing-android"

// M-4b (Stage 4 transport): mesh-android consumes the REAL mesh-core stack
// (MeshTransport interface, Codec, Fragmenter/Reassembler) from mavenLocal -
// mesh-core publishes `com.ridehailing:mesh-core` via `publishToMavenLocal`
// (D78). A composite includeBuild("../mesh-core") was tried first and hit the
// AGP "MissingValueException on compileDebugJavaWithJavac" incompatibility
// (task graph cannot wire the substituted JVM project's artifact provider);
// the mavenLocal route is deterministic and identical on CI (ci.yml android-build
// publishes mesh-core before the android build).
include(":core-ui")
include(":core-data")
include(":core-map")
include(":core-screens")
include(":storyboard")
include(":mesh-android")
include(":app-rider")
include(":app-driver")
// Unified phone deliverable: ONE APK with rider + driver modes (ModeGate in-app).
include(":app-mobile")
