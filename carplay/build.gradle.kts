plugins {
    alias(libs.plugins.android.library)
}

layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("carplay"))
android {
    namespace = "app.gearslip.carplay"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    // Lightweight primitives only; no Security.addProvider or global provider changes.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}
