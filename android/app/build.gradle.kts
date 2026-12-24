plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}

// Only the approved public archive can enter an APK, never arbitrary local imports.
val regionAssets = tasks.register<Sync>("regionAssets") {
    from(rootProject.file("build/bundled")) { include("maps/pomorskie.pmtiles") }
    into(layout.buildDirectory.dir("generated/region-assets"))
}

android {
    namespace = "pl.lunatracker.app"
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/region-assets"))
    androidResources.noCompress += "pmtiles"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "pl.lunatracker.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "0.4.0"
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild") { dependsOn(regionAssets) }

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.activity)
    implementation(libs.material3)
    implementation(libs.lifecycle.compose)
    implementation(libs.maplibre)
    implementation(libs.gson)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.protobuf.lite)
    testImplementation(libs.junit)
}
