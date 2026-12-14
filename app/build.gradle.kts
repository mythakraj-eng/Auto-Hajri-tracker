plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.autohajri.tracker"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.autohajri.tracker"
        minSdk = 24
        targetSdk = 34
        versionCode = 57
        versionName = "11.16.1"
        manifestPlaceholders["appLabel"] = "Auto Hajri"
    }

    signingConfigs {
        create("permanentKey") {
            storeFile = file("autohajri-permanent.keystore")
            storePassword = System.getenv("AUTOHAJRI_KEYSTORE_PASS") ?: "autohajri2020"
            keyAlias = "autohajri_key"
            keyPassword = System.getenv("AUTOHAJRI_KEY_PASS") ?: "autohajri2020"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    flavorDimensions += "role"
    productFlavors {
        create("worker") {
            dimension = "role"
            buildConfigField("boolean", "IS_MASTER_APP", "false")
            manifestPlaceholders["appLabel"] = "Auto Hajri"
        }
        create("master") {
            dimension = "role"
            applicationIdSuffix = ".master"
            buildConfigField("boolean", "IS_MASTER_APP", "true")
            manifestPlaceholders["appLabel"] = "Auto Hajri Master"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("permanentKey")
        }
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("permanentKey")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")

    testImplementation("junit:junit:4.13.2")
}
