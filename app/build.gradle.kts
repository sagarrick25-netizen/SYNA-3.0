import org.gradle.api.tasks.PathSensitivity

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---------------------------------------------------------------------------
// Root configuration packaging
// ---------------------------------------------------------------------------
// Copies only the non-secret provider/model catalog into APK assets.
// Provider credentials are imported at runtime into Android Keystore-backed storage.
// ---------------------------------------------------------------------------
val synaRootDir: File = rootProject.projectDir
val synaGeneratedAssets = layout.buildDirectory.dir("generated/synaConfig/assets")

val generateSynaConfig = tasks.register("generateSynaConfig") {
    group = "syna"
    description = "Packages only root models.json into generated APK assets."
    val modelsFile = synaRootDir.resolve("models.json")
    inputs.file(modelsFile).optional().withPathSensitivity(PathSensitivity.NONE)
    outputs.dir(synaGeneratedAssets)
    doLast {
        val outDir = synaGeneratedAssets.get().asFile
        outDir.mkdirs()
        // Remove only the obsolete generated credential asset left by older builds.
        outDir.resolve("syna.env").takeIf { it.isFile }?.delete()
        if (modelsFile.isFile) {
            modelsFile.copyTo(outDir.resolve("models.json"), overwrite = true)
        } else {
            outDir.resolve("models.json").writeText("{}")
            logger.lifecycle("generateSynaConfig: no root models.json found - packaging an empty catalog")
        }
    }
}

tasks.named("preBuild") {
    dependsOn(generateSynaConfig)
}

android {
    namespace = "com.syna.assistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.syna.assistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "3.2.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            // Signing credentials must be provided via local.properties, environment variables,
            // or Gradle project properties (-P flags).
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
            val storeFileProp = (project.findProperty("SYNA_RELEASE_STORE_FILE") as? String)
                ?: System.getenv("SYNA_RELEASE_STORE_FILE")
            val storeFileValue = if (storeFileProp != null && storeFileProp.isNotBlank()) File(storeFileProp) else null
            val storePasswordProp = (project.findProperty("SYNA_RELEASE_STORE_PASSWORD") as? String)
                ?: System.getenv("SYNA_RELEASE_STORE_PASSWORD")
            val storePasswordValue = if (storePasswordProp != null && storePasswordProp.isNotBlank()) storePasswordProp else null
            val keyAliasProp = (project.findProperty("SYNA_RELEASE_KEY_ALIAS") as? String)
                ?: System.getenv("SYNA_RELEASE_KEY_ALIAS")
            val keyAliasValue = if (keyAliasProp != null && keyAliasProp.isNotBlank()) keyAliasProp else null
            val keyPasswordProp = (project.findProperty("SYNA_RELEASE_KEY_PASSWORD") as? String)
                ?: System.getenv("SYNA_RELEASE_KEY_PASSWORD")
            val keyPasswordValue = if (keyPasswordProp != null && keyPasswordProp.isNotBlank()) keyPasswordProp else null

            // Assign values
            storeFile = storeFileValue
            storePassword = storePasswordValue
            keyAlias = keyAliasValue
            keyPassword = keyPasswordValue

            // Validate required signing configuration at execution time (not configuration time)
            tasks.matching { it.name.startsWith("packageRelease") }.configureEach {
                doFirst {
                    val resolvedStoreFile = storeFile
                    if (resolvedStoreFile == null || !resolvedStoreFile.exists()) {
                        throw GradleException("Release signing configuration missing: storeFile not found or does not exist. Set SYNA_RELEASE_STORE_FILE to a valid keystore path.")
                    }
                    if (storePassword == null || keyAlias == null || keyPassword == null) {
                        throw GradleException("Release signing configuration incomplete: missing storePassword, keyAlias, or keyPassword.")
                    }
                }
            }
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

    // Release packaging hygiene: license/notice metadata is not needed at
    // runtime. Keep .kotlin_module and all functional resources intact.
    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST"
            )
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(synaGeneratedAssets)
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
