plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.google.devtools.ksp)
}

android {
  namespace = "com.revbackup.core"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  defaultConfig {
    minSdk = 24
    consumerProguardFiles("consumer-rules.pro")
    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a")
    }
    externalNativeBuild {
      cmake {
        cppFlags("")
        arguments += listOf("-DANDROID_STL=none")
      }
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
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
      all {
        val envDir = System.getenv("ROBOLECTRIC_DEPENDENCY_DIR")?.let(::file)
        val m2Dir = file("/home/appuser/.m2/repository/org/robolectric/android-all-instrumented/16-robolectric-13921718-i7")
        val offlineDir = listOfNotNull(envDir, m2Dir).firstOrNull { dir ->
          dir.isDirectory && file("${dir.absolutePath}/android-all-instrumented-16-robolectric-13921718-i7.jar").isFile
        }
        if (offlineDir != null) {
          it.systemProperty("robolectric.offline", "true")
          it.systemProperty("robolectric.dependency.dir", offlineDir.absolutePath)
        } else {
          it.systemProperty(
            "robolectric.dependency.repo.url",
            "https://maven-central.storage-download.googleapis.com/maven2"
          )
        }
      }
    }
  }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.room.ktx)
  ksp(libs.androidx.room.compiler)
  implementation("com.github.luben:zstd-jni:1.5.6-8@aar")
  api(libs.libsu.core)
  api(libs.libsu.service)
  api(libs.shizuku.api)

  testImplementation(libs.junit)
  testImplementation("com.github.luben:zstd-jni:1.5.6-8")
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.robolectric)
}
