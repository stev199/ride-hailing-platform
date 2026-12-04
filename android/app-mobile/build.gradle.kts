plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
}

android {
    namespace = "com.ridehailing.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ridehailing.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        listOf("numShards", "shardIndex", "runId", "viewerUrl").forEach { key ->
            (project.findProperty("android.testInstrumentationRunnerArguments.$key") as? String)
                ?.let { testInstrumentationRunnerArguments[key] = it }
        }
        // Same build-time URL contract as app-rider/app-driver: self-hosted compose stack
        // defaults (emulator host loopback), CI/phone builds override with -Papi.baseUrl /
        // -Pmap.styleUrl. The DISPLAY style falls back to the public OpenFreeMap endpoints
        // at runtime when this origin is unreachable (MapScreen probe) - the map works on
        // phones even when the baked tunnel has expired.
        buildConfigField(
            "String",
            "API_BASE_URL",
            "\"${project.findProperty("api.baseUrl") as? String ?: "http://10.0.2.2:8080"}\"",
        )
        buildConfigField(
            "String",
            // Durable-URL bootstrap: the STABLE raw.githubusercontent file that always
            // carries the CURRENT backend tunnel URL. Empty for dev/CI (10.0.2.2 path).
            "BACKEND_URL_BOOTSTRAP",
            "\"${project.findProperty("backend.bootstrap") as? String ?: ""}\"",
        )
        buildConfigField(
            "String",
            "MAP_STYLE_URL",
            "\"${project.findProperty("map.styleUrl") as? String ?: "http://10.0.2.2:8081/styles/basic-preview/style.json"}\"",
        )
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Same -Prelease.keystore.* opt-in contract as the other app modules.
            val ksFile = project.findProperty("release.keystore.file") as? String
            if (ksFile != null) {
                signingConfigs {
                    create("release") {
                        storeFile = file(ksFile)
                        storePassword = project.findProperty("release.store.password") as? String
                        keyAlias = project.findProperty("release.keystore.alias") as? String
                        keyPassword = project.findProperty("release.key.password") as? String
                    }
                }
                signingConfig = signingConfigs.getByName("release")
            }
        }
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
    implementation(project(":core-map"))
    implementation(project(":mesh-android"))
    implementation(project(":core-screens"))

    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.dagger:hilt-android:2.52")
    ksp("com.google.dagger:hilt-compiler:2.52")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation(project(":storyboard"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
