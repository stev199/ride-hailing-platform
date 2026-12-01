plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.ridehailing.core.map"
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
    implementation(project(":core-ui"))
    implementation(project(":core-data"))
    // M-4c slice 2: the consent/diagnostics cards drive mesh-android stores
    // (ConsentStore, MeshDiagnosticsSource) - one edge, slice 3's beacon
    // markers ride the same dependency.
    implementation(project(":mesh-android"))

    // P2-2: MapLibre Native (self-hosted tiles; no Google Maps / paid Mapbox anywhere).
    implementation("org.maplibre.gl:android-sdk:11.13.5")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // P8-7: SupportViewModelTest drives a real SupportRepository over MockEngine
    // (the SupportRepositoryTest harness pattern - concrete repo, no interface).
    testImplementation("io.ktor:ktor-client-mock:2.3.12")
    // S5-C2: the OfflineRideRequestFlowTest exercises the REAL serialization path
    // (ContentNegotiation + kotlinx json) so the MockEngine sees TextContent bodies.
    testImplementation("io.ktor:ktor-client-content-negotiation:2.3.12")
    testImplementation("io.ktor:ktor-serialization-kotlinx-json:2.3.12")
}
