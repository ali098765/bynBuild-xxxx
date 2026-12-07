plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "com.motarjem.app"
    compileSdk = 35
    defaultConfig { applicationId = "com.motarjem.app"; minSdk = 29; targetSdk = 34; versionCode = 3; versionName = "1.2" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("com.google.mlkit:translate:17.0.3")
}
