plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.nada.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.nada.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 86
        versionName = "1.86"
        multiDexEnabled = true

        // The key that signs the media URLs the app hands out. It used to be a literal in
        // InstagramClient.kt, in a public repository. It arrives from the environment
        // (NADA_IG_SECRET in CI, from the repository secret of the same name); a local build
        // can pass -Pnada.igSecret=... instead.
        val igSecret = System.getenv("NADA_IG_SECRET")
            ?: (project.findProperty("nada.igSecret") as String?)
            ?: ""
        if (igSecret.isBlank()) {
            logger.warn("NADA_IG_SECRET is not set: the media tokens will be signed with an empty key.")
        }
        val escaped = igSecret.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "IG_SECRET", "\"$escaped\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        getByName("debug") {
            // Signing credentials come from the environment (GitHub Actions secrets).
            // No keystore or password is stored in the repository.
            val envKeystore = System.getenv("NADA_KEYSTORE_PATH")
            val envStorePassword = System.getenv("NADA_KEYSTORE_PASSWORD")
            val envKeyAlias = System.getenv("NADA_KEY_ALIAS")
            val envKeyPassword = System.getenv("NADA_KEY_PASSWORD")
            val releaseKeystore = if (!envKeystore.isNullOrBlank()) {
                rootProject.file(envKeystore)
            } else {
                rootProject.file("signing/nada.jks")
            }
            val debugFallback = rootProject.file("debug.keystore")
            when {
                releaseKeystore.exists() && !envStorePassword.isNullOrBlank() && !envKeyAlias.isNullOrBlank() -> {
                    storeFile = releaseKeystore
                    storePassword = envStorePassword
                    keyAlias = envKeyAlias
                    keyPassword = envKeyPassword?.takeIf { it.isNotBlank() } ?: envStorePassword
                }
                debugFallback.exists() -> {
                    storeFile = debugFallback
                    storePassword = "android"
                    keyAlias = "androiddebugkey"
                    keyPassword = "android"
                }
                else -> {
                    logger.warn("No signing keystore configured; debug builds need NADA_KEYSTORE_PATH and NADA_KEYSTORE_PASSWORD.")
                }
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.okhttp)
    implementation(libs.nanohttpd)
    implementation(libs.play.services.ads)
}
