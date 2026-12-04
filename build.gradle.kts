import com.android.build.api.variant.HasUnitTestBuilder
import org.gradle.api.tasks.testing.Test
import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application") version "9.0.1"
}

val appVersionName = "4.9.22"

val mapkitApiKey = "74d6077f-f6ce-4e0e-9fca-a2550f5e4036"

// Existing installations (including 4.9.20) only accept updates signed by this key.
val releaseCertificateSha256 = "0af2bc120f54d6041708212dff9fc23775aef7e95212068a7014a135d5f7aab2"
val verifyReleaseSigningKey = tasks.register("verifyReleaseSigningKey") {
    doLast {
        val keyFile = rootProject.file("work/gps-antiradar-debug.keystore")
        check(keyFile.isFile) {
            "Restore the original work/gps-antiradar-debug.keystore before building a release. Do not generate a replacement key."
        }
        val keyStore = KeyStore.getInstance(keyFile, "android".toCharArray())
        val certificate = checkNotNull(keyStore.getCertificate("gpsantiradar")) {
            "The signing key must contain the gpsantiradar certificate."
        }
        val actualSha256 = MessageDigest.getInstance("SHA-256")
            .digest(certificate.encoded).joinToString("") { "%02x".format(it) }
        check(actualSha256 == releaseCertificateSha256) {
            "Wrong release signing certificate: $actualSha256. Restore the original key to preserve update compatibility."
        }
    }
}

tasks.matching { it.name == "validateSigningRelease" }.configureEach {
    dependsOn(verifyReleaseSigningKey)
}

android {
    namespace = "ru.gpsantiradar.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "ru.gpsantiradar.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 59
        versionName = appVersionName
        buildConfigField("String", "MAPKIT_API_KEY", "\"$mapkitApiKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("projectDebug") {
            storeFile = rootProject.file("work/gps-antiradar-debug.keystore")
            storePassword = "android"
            keyAlias = "gpsantiradar"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("projectDebug")
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("projectDebug")
            isMinifyEnabled = false
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = false
        }
    }

    sourceSets {
        getByName("main") {
            manifest.srcFile("AndroidManifest.xml")
            res.directories.add("res")
            assets.directories.add("assets")
        }
        getByName("test") {
            kotlin.directories.add("src/test/kotlin")
            kotlin.directories.add("tests")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variantBuilder ->
        (variantBuilder as HasUnitTestBuilder).enableUnitTest = true
    }
}

base {
    archivesName = "GPS-AntiRadar-$appVersionName"
}

dependencies {
    implementation("com.yandex.android:maps.mobile:4.42.0-full")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
    testImplementation("androidx.car.app:app-testing:1.7.0")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}

tasks.withType<Test>().configureEach {
    if (project.hasProperty("radarBaseFile")) {
        systemProperty("radarBaseFile", project.property("radarBaseFile"))
    }
}
