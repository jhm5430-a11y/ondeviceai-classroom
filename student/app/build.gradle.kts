plugins {
    alias(libs.plugins.android.application)
}

android {
    sourceSets.getByName("main").assets.srcDir(rootProject.file("../third_party"))

    namespace = "com.example.ondeviceai_v5"
    compileSdk = 37

    defaultConfig {
        // ★CAM++ 실험판 — applicationId만 분리해 기존 v5와 나란히 설치(코드 namespace는 동일 유지).
        //  기존 v5(안전판)는 그대로 두고 이 앱으로 화자분리만 독립 테스트. (2026-10-06)
        applicationId = "com.example.ondeviceai_v5cam"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // sherpa-onnx 수동 통합 .so는 arm64-v8a만 포함 (Z Flip5 / Tab S10 FE+ 모두 arm64)
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // 모델(assets) 무압축 — asset 직접 로딩·첫 실행 filesDir 복사 속도 확보
    androidResources {
        noCompress.addAll(listOf("onnx", "ort"))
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
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    // 온디바이스 sLM (Gemma 4 E2B .litertlm) — 주제흐름 판정 실험 전용 (MediaPipe LLM Inference)
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    // LiteRT-LM — Qwen(HF 토크나이저) 로드용, 리플레이 실험 전용 (MediaPipe는 SentencePiece만 지원)
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.16.1")
    // LiteRT 1.4.2 인터프리터 — 의미 기반 주제관리 EmbeddingGemma tflite 구동 (2026-09-04).
    // ⚠ 클래식 tensorflow-lite 2.16.1은 EMBEDDING_LOOKUP v4 미지원(실측 실패) → LiteRT 신 런타임 필요.
    //   2.2.0은 litert/litert-api 네임스페이스 충돌 버그 → 1.4.2 사용(namespace org.tensorflow.lite, 충돌 없음).
    //   onnxruntime(sherpa)·litertlm 과 별개 네이티브라 §5-1 ABI 충돌 무관. 토크나이저는 순수 Kotlin(SpTokenizer)
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    // Shizuku — AiAi force-stop 스모크 검증용 (adb 권한 위임, 선제 리셋 관문)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}