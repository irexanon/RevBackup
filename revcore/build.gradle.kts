plugins {
  alias(libs.plugins.android.library)
}

android {
  namespace = "com.revbackup.core"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 24
    consumerProguardFiles("consumer-rules.pro")
  }

  buildFeatures {
    aidl = true
    buildConfig = true
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }

  testOptions {
    unitTests {
      isIncludeAndroidResources = true
    }
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation("com.github.luben:zstd-jni:1.5.6-8@aar")
  api(libs.libsu.core)
  api(libs.libsu.service)
  api(libs.shizuku.api)
  testImplementation(libs.junit)
  testImplementation("com.github.luben:zstd-jni:1.5.6-8")
  testImplementation(libs.kotlinx.coroutines.test)
}
