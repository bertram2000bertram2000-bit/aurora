import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

/** API keys baked in from CI secrets, so they never live in the repository. Empty when unset. */
fun seedKey(env: String): String = "\"" + (System.getenv(env) ?: "").filter { it.isLetterOrDigit() || it == '-' || it == '_' } + "\""

android {
    namespace = "com.aurora.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aurora.agent"
        minSdk = 33
        targetSdk = 36
        versionCode = 42
        versionName = "1.19.1"

        buildConfigField("String", "SEED_OPENROUTER", seedKey("AURORA_SEED_OPENROUTER"))
        buildConfigField("String", "SEED_OPENCODE", seedKey("AURORA_SEED_OPENCODE"))
        buildConfigField("String", "SEED_CLINE", seedKey("AURORA_SEED_CLINE"))
    }

    // Personal-sideload signing. CI can override with real secrets (see README).
    // The committed dev keystore keeps the signature stable across builds so
    // updates install over the previous version.
    signingConfigs {
        create("aurora") {
            val envFile = System.getenv("AURORA_KEYSTORE_FILE")
            storeFile = if (envFile != null) file(envFile) else file("aurora-dev.jks")
            storePassword = System.getenv("AURORA_KEYSTORE_PASSWORD") ?: "aurora-dev"
            keyAlias = System.getenv("AURORA_KEY_ALIAS") ?: "aurora"
            keyPassword = System.getenv("AURORA_KEY_PASSWORD") ?: "aurora-dev"
        }
    }

    buildTypes {
        release {
            // R8 optimizes the release build: Compose relies on it (inlining, removing debug-only code paths) and is
            // noticeably smoother and faster to start with it, which matters most on older phones. Names are kept
            // (proguard-rules.pro: -dontobfuscate) so crash traces stay readable.
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("aurora")
        }
        debug {
            signingConfig = signingConfigs.getByName("aurora")
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons.core)
    implementation(libs.androidx.documentfile)
    implementation(libs.kotlinx.coroutines.android)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
