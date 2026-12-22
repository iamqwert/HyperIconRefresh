plugins {
    id("com.android.application")
}

android {
    namespace = "dev.refresh.hypericon"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.refresh.hypericon"
        minSdk = 36
        targetSdk = 37
        versionCode = 10
        versionName = "4.0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
}
