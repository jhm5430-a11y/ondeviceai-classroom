plugins {
    alias(libs.plugins.android.application)
}

android {
    sourceSets.getByName("main").apply {
        assets.srcDir(rootProject.file("../third_party"))
        kotlin.srcDir(rootProject.file("../common/src/main/kotlin"))
    }

    namespace = "com.example.ondeviceai_teacher_v2"
    compileSdk = 37

    defaultConfig {
        applicationId = "kr.ondevice.classroom.teacher"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0-multi"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.16.1")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    // 온디바이스 sLM (Gemma3-1B .litertlm) — v5와 동일 버전, onnxruntime 미번들이라 ABI 안전
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
}
