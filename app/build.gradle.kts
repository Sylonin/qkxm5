import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

android {
  // Populated by CI (see .gitlab-ci.yml) from the GitLab-managed release keystore. Absent
  // locally, so `gradle assembleRelease` on a dev machine still falls back to debug signing
  // below -- only CI ever produces a release-signed, distributable APK.
  val releaseKeystoreFile = System.getenv("ANDROID_KEYSTORE_FILE")
  val releaseKeystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
  val releaseKeystoreAlias = System.getenv("ANDROID_KEYSTORE_ALIAS")
  namespace = "red.piper.wfanc"
  compileSdk = 37
  buildToolsVersion = "37.0.0"

  defaultConfig {
    applicationId = "red.piper.wfanc"
    minSdk = 31
    targetSdk = 37
    versionCode = 2
    versionName = "1.1"
  }

  signingConfigs {
    if (
        releaseKeystoreFile != null &&
            releaseKeystorePassword != null &&
            releaseKeystoreAlias != null
    ) {
      create("release") {
        storeFile = file(releaseKeystoreFile)
        storePassword = releaseKeystorePassword
        keyAlias = releaseKeystoreAlias
        // PKCS12 keystores (the JDK 21 keytool default used to generate this key) don't
        // support a distinct key password -- it's always equal to the store password.
        keyPassword = releaseKeystorePassword
      }
    }
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
  }
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.ui)
  implementation(libs.androidx.ui.graphics)
  implementation(libs.androidx.material3)
  implementation(libs.androidx.ui.tooling.preview)
  implementation(libs.kotlinx.coroutines.android)

  debugImplementation(libs.androidx.ui.tooling)

  testImplementation(libs.junit)
}
