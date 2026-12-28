import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.HexFormat
import java.util.Properties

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

// Only reviewed public release inputs. No IDF, key directory or signing credentials in Gradle.
val radio = rootProject.file("radio")
val image = radio.resolve("ll1.lunafactory")
val manifest = radio.resolve("release.properties")
val bundled = radio.exists()
val requireRadio = providers.gradleProperty("requireBundledFirmware").orNull?.toBooleanStrict() ?: false
check(bundled || !requireRadio) { "Missing signed Android radio bundle. See docs/bundled-firmware.md." }
val release = Properties().apply {
    if (bundled) {
        check(listOf(radio, manifest, image).none { Files.isSymbolicLink(it.toPath()) })
        check(manifest.isFile && manifest.length() in 1..512 && image.isFile) { "Incomplete radio bundle" }
        manifest.inputStream().use { load(it) }
        check(stringPropertyNames() == setOf("build", "factorySha256", "otaHeader"))
        check(getProperty("build").toInt() > 0)
        check(getProperty("factorySha256").matches(Regex("[0-9a-f]{64}")))
        check(getProperty("otaHeader").matches(Regex("[0-9a-f]{224}")))
    }
}
val radioAssets = layout.buildDirectory.dir("generated/radio-assets")
val bundleRadio = tasks.register("bundleRadio") {
    if (!bundled) return@register
    inputs.files(image, manifest)
    val output = radioAssets.get().file("radio/ll1.lunafactory").asFile
    outputs.file(output)
    doLast {
        check(image.length() in 1..(0x300000L + 0x8000 + 0xc00 + 0x2000 + 24))
        val bytes = image.readBytes()
        val hash = MessageDigest.getInstance("SHA-256")
        val hex = HexFormat.of()
        check(hex.formatHex(hash.digest(bytes)) == release.getProperty("factorySha256")) { "Invalid factory pin" }
        val build = release.getProperty("build").toInt()
        val factory = ByteBuffer.wrap(bytes)
        val header = hex.parseHex(release.getProperty("otaHeader"))
        val ota = ByteBuffer.wrap(header)
        val size = factory.getInt(16)
        val offset = factory.getInt(20)
        check(String(bytes, 0, 8, Charsets.US_ASCII) == "LUNAFAC1" && factory.getInt(8) == build)
        check(size in 288..0x300000 && offset in 288..size - 65 && factory.getInt(12) in 144..0x8000)
        val start = 24 + factory.getInt(12) + 0xc00 + 0x2000
        check(bytes.size == start + size && bytes[start + offset].toInt() == 4)
        check(String(header, 0, 8, Charsets.US_ASCII) == "LUNAOTA1" && ota.getInt(8) == build && ota.getInt(12) == size)
        hash.update(bytes, start, size)
        check(hash.digest().contentEquals(header.copyOfRange(16, 48))) { "Mismatched OTA payload" }
        // Consistency check, not a trust anchor: the release reviewer approves the entire factory pin.
        val curve = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }
        fun coordinate(i: Int) = BigInteger(1, bytes, start + offset + i, 32)
        val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
            ECPoint(coordinate(1), coordinate(33)), curve.getParameterSpec(ECParameterSpec::class.java)))
        val verifier = Signature.getInstance("SHA256withECDSAinP1363Format")
        verifier.initVerify(key)
        verifier.update(header, 0, 48)
        check(verifier.verify(header, 48, 64)) { "Invalid OTA signature for factory key" }
        output.parentFile.mkdirs()
        output.writeBytes(bytes)
    }
}

android {
    namespace = "pl.lunatracker.app"
    if (bundled) sourceSets.getByName("main").assets.srcDir(radioAssets)
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/region-assets"))
    androidResources.noCompress += "pmtiles"
    // Switching the app language must work offline, even in a bundle distribution.
    bundle { language { enableSplit = false } }
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "pl.lunatracker.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "0.6.0"
        buildConfigField("String", "FACTORY_SHA256", "\"${release.getProperty("factorySha256", "")}\"")
        buildConfigField("String", "OTA_HEADER", "\"${release.getProperty("otaHeader", "")}\"")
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

tasks.named("preBuild") { dependsOn(regionAssets, bundleRadio) }

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.activity)
    implementation(libs.material3)
    implementation(libs.lifecycle.compose)
    implementation(libs.maplibre)
    implementation(libs.gson)
    implementation(libs.lifecycle.viewmodel)
    testImplementation(libs.junit)
}
