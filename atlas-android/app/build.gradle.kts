import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

// Read the default server URL from local.properties so it can be changed
// without editing source code. Example:
//   atlas.serverUrl=https://your-tunnel.ngrok-free.dev
val localProperties = Properties().apply {
  val contents = providers
    .fileContents(rootProject.layout.projectDirectory.file("local.properties"))
    .asText
    .getOrElse("")
  if (contents.isNotEmpty()) {
    contents.reader().use { load(it) }
  }
}
val defaultServerUrl = localProperties
  .getProperty("atlas.serverUrl", "")
  .trim()
  .replace("\\", "\\\\")
  .replace("\"", "\\\"")
  .replace("\n", "\\n")
  .replace("\r", "\\r")

android {
  namespace = "com.atlas.app"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.atlas.app"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0.0"
    buildConfigField("String", "DEFAULT_SERVER_URL", "\"$defaultServerUrl\"")
  }

  buildTypes {
    release {
      isMinifyEnabled = false
      isShrinkResources = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
    debug {
      isMinifyEnabled = false
      isShrinkResources = false
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  buildFeatures {
    compose = true
    buildConfig = true
  }

  testOptions {
    unitTests.isReturnDefaultValues = true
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
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.fragment.ktx)
  implementation(libs.androidx.biometric)

  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.core)

  implementation(libs.com.squareup.okhttp)
  implementation(libs.google.gson)
  implementation(libs.bouncycastle.prov)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.ui)

  testImplementation(libs.junit)
  debugImplementation(libs.androidx.compose.ui.tooling)
}
