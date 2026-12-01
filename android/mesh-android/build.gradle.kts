plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.ridehailing.mesh.android"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // M-4b: the real mesh-core stack from mavenLocal (mesh-core publishes
    // com.ridehailing:mesh-core:0.1.0 via publishToMavenLocal, D78; ci.yml
    // android-build publishes current sources before every android build, so
    // the pinned version always resolves to the FRESH jar).
    // api(): the mesh-core TYPES leak through mesh-android's public API
    // (MeshRideSource.onBeaconHeard(BeaconPayload)) - GATE 4/5 cells import the
    // codec directly, so the dependency must be exported.
    api("com.ridehailing:mesh-core:0.1.0")
    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")
    // Consent + persistence (P2-1c pattern): DataStore Preferences; the store takes
    // an INJECTED DataStore<Preferences> so it stays plain-JVM unit-testable.
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
