plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.syna.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.syna.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "3.1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            // Signing credentials must be provided via local.properties or environment variables.
            // Required properties:
            //   storeFile=path/to/keystore.jks
            //   storePassword=your_store_password
            //   keyAlias=your_key_alias
            //   keyPassword=your_key_password
            //
            // Example local.properties entries:
            //   SYNA_RELEASE_STORE_FILE=/path/to/syna-release.jks
            //   SYNA_RELEASE_STORE_PASSWORD=...
            //   SYNA_RELEASE_KEY_ALIAS=syna-release
            //   SYNA_RELEASE_KEY_PASSWORD=...
            //
            // If these are not provided, the release build will fail (no silently generated key).
            val storeFileProp = project.findProperty("SYNA_RELEASE_STORE_FILE") as? String
            storeFile = if (storeFileProp != null) File(storeFileProp) else null
            storePassword = project.findProperty("SYNA_RELEASE_STORE_PASSWORD") as? String
            keyAlias = project.findProperty("SYNA_RELEASE_KEY_ALIAS") as? String
            keyPassword = project.findProperty("SYNA_RELEASE_KEY_PASSWORD") as? String
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = this@android.signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
