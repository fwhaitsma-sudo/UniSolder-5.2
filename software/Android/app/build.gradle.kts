plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.unisolder.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.unisolder.android.dashboardpilot"
        minSdk = 26
        targetSdk = 34
        // the CI passes its run number so every build can be installed over the previous one
        versionCode = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
        versionName = "1.11"
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/**/OSGI-INF/MANIFEST.MF", "META-INF/OSGI-INF/MANIFEST.MF")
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
    implementation("org.bouncycastle:bctls-jdk18on:1.83")
}
