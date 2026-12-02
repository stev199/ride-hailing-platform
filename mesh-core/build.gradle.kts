plugins {
    kotlin("jvm") version "1.9.24"
    // M-4b (D78): the Android build consumes mesh-core from mavenLocal (the
    // composite includeBuild route hits the AGP MissingValueException below);
    // ci.yml android-build runs publishToMavenLocal before the android build.
    `maven-publish`
}

group = "com.ridehailing"
version = "0.1.0"

repositories {
    // Round-36: Google's central mirror first - repo.maven.apache.org 429s runner
    // IPs under load (mesh-core-sim CI 46114791648); Maven Central stays as the
    // last-resort fallback (backend round-36 parity).
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    mavenCentral()
}

kotlin {
    jvmToolchain(17)
}

// M-4b (D78): explicit publication - Gradle 6+ no longer auto-populates the
// maven publication, and the Android build resolves com.ridehailing:mesh-core
// from mavenLocal (see android/settings.gradle.kts).
publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true // scenario diagnostics surface in CI logs
    }
}

/**
 * GATE 3 evidence + regression gate (Part C Stage 3): runs the 15-scenario suite,
 * writes /docs/evidence/mesh-sim (metrics table + charts) and enforces baseline.json
 * (>10% metric regression fails the build). First run initializes baseline.json.
 * Update an intentionally improved baseline with: gradle simReport -PupdateBaseline
 */
tasks.register<JavaExec>("simReport") {
    group = "verification"
    description = "GATE 3 mesh simulation suite: evidence + baseline regression gate"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.ridehailing.mesh.sim.ScenarioRunnerKt")
    workingDir = projectDir
    args = buildList {
        add("--evidence"); add("../docs/evidence/mesh-sim")
        add("--baseline"); add("baseline.json")
        if (project.hasProperty("updateBaseline")) add("--update-baseline")
    }
}

/**
 * GATE 5 emulator cell (S5-C) host runner: the sim bridge + relay hop + gateway
 * node as ONE JVM process (BridgeMain). CI: ./gradlew :mesh-core:bridgeNode
 * -PbridgeArgs="--port 7300 --gateway-url http://localhost:8080 ..." &
 */
tasks.register<JavaExec>("bridgeNode") {
    group = "verification"
    description = "GATE 5 host bridge + relay + gateway node (the emulator rider connects via adb reverse)"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("com.ridehailing.mesh.bridge.BridgeMainKt")
    if (project.hasProperty("bridgeArgs")) {
        args = (project.property("bridgeArgs") as String).trim().split(Regex("\\s+"))
    }
}

dependencies {
    testImplementation(kotlin("test"))
    // r89 (the run-46780479195 lesson): the API-34 emulator's default providers
    // expose NO Ed25519/X25519 - MeshCrypto.ensurePlatformProviders registers BC
    // lazily ONLY when the platform probes fail (JVM hosts never load it). api
    // because MeshCrypto references BC types and mesh-android/backend compile
    // against it via the mavenLocal publication.
    api("org.bouncycastle:bcprov-jdk18on:1.78.1")
}
