plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android {
  namespace = "br.geracaoai.baixarvideo"
  compileSdk = 35
  defaultConfig { applicationId = "br.geracaoai.baixarvideo"; minSdk = 29; targetSdk = 35; versionCode = 1 + (project.findProperty("vcRun")?.toString()?.toIntOrNull() ?: 0); versionName = "1.2.0"; ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } }
  signingConfigs { create("ci") { storeFile = rootProject.file("ci-debug.keystore"); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" } }
  buildTypes { getByName("debug") { signingConfig = signingConfigs.getByName("ci") } }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
  buildFeatures { compose = true }
  lint { checkReleaseBuilds = false; abortOnError = false }
}
dependencies {
  val bom = platform("androidx.compose:compose-bom:2024.09.00")
  implementation(bom)
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.material:material-icons-extended")
  implementation("androidx.compose.ui:ui")
  implementation("androidx.activity:activity-compose:1.9.2")
  implementation("androidx.core:core-ktx:1.13.1")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  // torrent (magnet)
  implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
  implementation("org.libtorrent4j:libtorrent4j-android-arm:2.1.0-39")
}
