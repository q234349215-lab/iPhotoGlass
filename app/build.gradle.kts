plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
val stableSigningPassword = System.getenv("IPHOTO_SIGNING_PASSWORD")

android {
    namespace = "com.iphoto.glass"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.iphoto.glass"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }
    signingConfigs {
        if (!stableSigningPassword.isNullOrBlank()) {
            create("stable") {
                storeFile = rootProject.file("signing/iphoto-signing.p12")
                storeType = "pkcs12"
                storePassword = stableSigningPassword
                keyAlias = "iphoto"
                keyPassword = stableSigningPassword
            }
        }
    }
    buildTypes {
        getByName("debug") {
            if (!stableSigningPassword.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("stable")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    testImplementation("junit:junit:4.13.2")
}
