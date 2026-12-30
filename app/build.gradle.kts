plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.floatingk"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.floatingk"
        minSdk = 26
        targetSdk = 34
        versionCode = 15
        versionName = "3.5"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // نفك مكتبات native على القرص عشان نقدر نشغّل مساعد C++ (libfkd.so) بصلاحية root/shell
    packaging { jniLibs { useLegacyPackaging = true } }

    // مساعد C++ للتكرار التلقائي. لو البناء بـ -PnoNative=true نتخطاه والتطبيق يرجع للطريقة العادية.
    if (!project.hasProperty("noNative")) {
        ndkVersion = "26.1.10909125"
        defaultConfig { ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } }
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
