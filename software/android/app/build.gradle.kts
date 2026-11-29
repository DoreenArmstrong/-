plugins {
    id("com.android.application")
}

android {
    namespace = "com.team.carcontrol"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.team.carcontrol"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    // 这个工程零第三方依赖：不用 Kotlin、不用 Compose、不用 AndroidX，
    // 编译兼容性最高，不会因为版本冲突卡住。
}
