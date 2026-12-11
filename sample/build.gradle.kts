import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The sample reads its settings from local.properties, which is not committed to git:
//
//     verifykit.apiKey=your-key
//     verifykit.deviceKeys=true
//
// The key is compiled into the APK, so do not share a build made with a real key.
//
// With verifykit.deviceKeys=true the sample identifies itself with a key held in the
// phone's secure hardware, and uses the API key (if one is set) only to enrol itself
// and on phones that cannot do that. Leave it out to use the API key alone.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use(::load)
}
val sampleApiKey: String = localProperties.getProperty("verifykit.apiKey", "").trim()
val sampleUsesDeviceKeys: Boolean = localProperties.getProperty("verifykit.deviceKeys", "false").trim().toBoolean()

android {
    namespace = "com.sproxil.verifykit.sample"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.sproxil.verifykit.sample"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        buildConfigField("String", "API_KEY", "\"$sampleApiKey\"")
        buildConfigField("boolean", "DEVICE_KEYS", "$sampleUsesDeviceKeys")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
    }
}

dependencies {
    implementation(project(":verifykit"))
    implementation(project(":verifykit-scanner"))

    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
}
