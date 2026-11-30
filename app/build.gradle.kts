plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.moti.waclaude"
    compileSdk = 34
    defaultConfig { applicationId = "com.moti.waclaude"; minSdk = 26; targetSdk = 34; versionCode = 2; versionName = "1.1" }
    // מפתח חתימה קבוע: מאפשר להתקין גרסאות חדשות מעל הישנה בלי להסיר
    signingConfigs {
        getByName("debug") {
            storeFile = file("bridge.keystore")
            storePassword = "bridge123"
            keyAlias = "bridge"
            keyPassword = "bridge123"
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
