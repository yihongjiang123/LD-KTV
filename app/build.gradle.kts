plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ld.ktv"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ld.ktv"
        minSdk = 24
        targetSdk = 34
        testInstrumentationRunner = "com.ld.ktv.EmulatorVisualRunner"
        versionCode = 93
        versionName = "2.2.30"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("ldktv-debug.jks")
            storePassword = "android"
            keyAlias = "ldktv"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        viewBinding = false
        buildConfig = true
    }
    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
    lint { abortOnError = false }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
    tasks.withType<Test>().configureEach {
        maxHeapSize = System.getProperty("ldktv.testHeap", "1536m")
        if (project.findProperty("includeOnlineTests")?.toString() != "true") {
            filter { excludeTestsMatching("com.ld.ktv.LowMemOnlineTest") }
        }
        systemProperty("robolectric.logging.enabled", "false")
        systemProperty("robolectric.graphicsMode", "NATIVE")
    }
}

dependencies {
    implementation(files("libs/jlayer-1.0.1.jar"))
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.media3:media3-exoplayer:1.2.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.2.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.2.1")
    implementation("androidx.media3:media3-ui:1.2.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.11.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.26.0")
    testImplementation("androidx.test:core:1.5.0")
}
