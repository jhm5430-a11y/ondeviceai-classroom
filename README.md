# 온디바이스 AI 협력학습 지원 앱

학생 태블릿이 모둠의 대화를 처리하고 참여와 주제에 관한 안내를 제공한다. 교수자 태블릿은 같은 수업용 Wi-Fi에서 모둠 상태를 모아 보여 주고, 수업이 끝나면 과정평가 보조 보고서를 생성한다. 두 앱은 Android Studio에서 각각 열 수 있는 Kotlin 프로젝트다.

| 프로젝트 | 주요 기능 | Android 패키지 |
| --- | --- | --- |
| [학생용 앱](student/) | 화자 등록, 발화 감지·전사, 주제 판단, 학생용 대시보드와 음성 안내 | `com.example.ondeviceai_v5cam` |
| [교수자용 앱](teacher/) | 수업 설정, 모둠 연결 승인, 전체·상세 대시보드, 개입 이력, 수업 후 보고서 | `com.example.ondeviceai_teacher_v2` |

## 태블릿에 바로 설치

태블릿에서 역할에 맞는 APK를 내려받고 다운로드한 파일을 눌러 설치한다. Android 8.0 이상 ARM64 기기를 지원한다.

- [학생용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0/classroom-student.apk)
- [교수자용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0/classroom-teacher.apk)

설치 권한을 요청하면 파일을 연 브라우저나 파일 앱에 ‘이 출처 허용’을 켜고 설치한다. 기본 음성 모델은 APK에 들어 있다. 요약·주제 재판정·보고서 생성 등에 사용할 모델은 [모델 파일 직접 다운로드](#모델-파일-직접-다운로드)에서 필요한 것만 준비한다.

## 빌드와 설치

Android SDK 37, JDK 21, Python 3.8 이상이 필요하다. 앱의 최소 Android API는 26이며 네이티브 음성 라이브러리는 ARM64 기기용이다.

Android Studio의 SDK Manager에서 Android SDK Platform 37과 SDK Platform-Tools(ADB)를 설치한다. [Android Studio 다운로드](https://developer.android.com/studio) · [Python 다운로드](https://www.python.org/downloads/) · [JDK 21 다운로드](https://adoptium.net/temurin/releases/?version=21)

1. 이 저장소를 내려받은 뒤 루트에서 다음 명령을 실행한다. 앱에 들어가는 음성 모델과 sherpa-onnx 1.13.2 라이브러리를 내려받아 SHA-256을 확인한다. 기존 배치 파일과 일치하면 해당 파일을 다시 받지 않는다.

   ```shell
   python tools/prepare_assets.py
   ```

2. Android Studio에서 `student` 또는 `teacher` 디렉터리를 열고 해당 태블릿에 실행한다. 명령줄에서 두 APK를 만들 때는 저장소 루트에서 다음을 실행한다.

   ```shell
   ./student/gradlew -p student :app:assembleDebug
   ./teacher/gradlew -p teacher :app:assembleDebug
   ```

   Windows PowerShell에서는 각각 `.\student\gradlew.bat -p student :app:assembleDebug`와 `.\teacher\gradlew.bat -p teacher :app:assembleDebug`를 사용한다. APK는 각 프로젝트의 `app/build/outputs/apk/debug/`에 생성된다.

3. 두 태블릿을 같은 수업용 Wi-Fi에 연결한다. 교수자 앱에서 수업을 준비하고, 학생 앱의 교사 연결을 누른 뒤 교수자 화면에서 모둠 연결을 승인한다. 학생 앱에서 마이크 권한을 허용하고 모둠원의 음성을 차례로 등록한다. 모둠 간에 서로 접근할 수 있는 로컬 네트워크가 필요하다.

## 언어 모델과 수업 후 보고서

기본 음성인식·화자 식별 모델은 APK에 들어 있다. 아래에서 사용하려는 기능에 해당하는 모델을 준비한다.

### 모델 파일 직접 다운로드

태블릿이나 PC에서 필요한 파일을 내려받는다. Hugging Face가 접근 승인을 요청하면 모델 페이지에서 로그인해 사용 조건에 동의한 뒤 다운로드 링크를 다시 연다.

| 기능 · 모델 페이지 | 다운로드 | 받은 뒤 할 일 |
| --- | --- | --- |
| 교수자용 과정평가 보고서 · [Gemma 4 E4B](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm) | [E4B 모델 파일](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm?download=true) | **앱에서 선택.** 교수자 태블릿의 **다운로드** 폴더에 그대로 두고, 교수자 앱의 **수업 보고서 → 설정 → E4B 모델 가져오기**에서 파일을 선택한다. **E4B 준비됨**이 뜨면 완료다. |
| 학생용 요약·주제 재판정 · [Gemma 4 E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) | [E2B 모델 파일](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true) | **그대로 복사.** `gemma-4-E2B-it.litertlm`을 아래의 학생용 폴더에 넣는다. |
| 교수자용 수업 연관어 · [Gemma 3 1B](https://huggingface.co/litert-community/Gemma3-1B-IT) | [1B 모델 파일](https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.litertlm?download=true) | **그대로 복사.** `gemma3-1b-it-int4.litertlm`을 아래의 교수자용 폴더에 넣는다. |
| 학생용 주제 임베딩 · [EmbeddingGemma](https://huggingface.co/litert-community/embeddinggemma-300m) | [TFLite 모델](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/embeddinggemma-300M_seq256_mixed-precision.tflite?download=true) · [sentencepiece.model](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/sentencepiece.model?download=true) | **두 파일을 준비해 복사.** TFLite 파일은 이름을 `embedder_gemma.tflite`로 바꾼다. `sentencepiece.model`은 아래 Python 명령으로 `gemma_spm.vocab`으로 변환한다. 완성된 두 파일을 학생용 폴더에 넣는다. |

**복사할 폴더**는 각 태블릿의 **내장 저장공간**을 기준으로 한다. APK를 설치하고 앱을 한 번 연 다음, 해당 경로에 `slm` 폴더가 없으면 만든다.

- **학생 태블릿** — `Android/data/com.example.ondeviceai_v5cam/files/slm/`
- **교수자 태블릿의 수업 연관어 모델** — `Android/data/com.example.ondeviceai_teacher_v2/files/slm/`

보고서용 E4B는 앱의 가져오기 메뉴가 내부 저장공간(`files/report_models/gemma-4-e4b.litertlm`)에 보관한다. 다른 모델을 폴더에 직접 복사했다면 해당 앱을 다시 연다.

#### 태블릿에서 폴더가 열리지 않을 때

태블릿의 ‘내 파일’에서 `Android/data`에 복사할 수 없으면 PC에서 USB로 복사한다. PC에 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)를 준비하고, 태블릿의 USB 디버깅을 켠 뒤 대상 태블릿 한 대를 연결한다. 태블릿에 USB 디버깅 허용 창이 뜨면 승인한다. 아래 명령은 PC에서 `adb`를 실행할 수 있는 터미널에 입력한다.

**학생용 E2B**를 설치할 때는 PC에서 받은 모델 파일이 있는 폴더를 열고 실행한다.

```shell
adb shell mkdir -p /sdcard/Android/data/com.example.ondeviceai_v5cam/files/slm
adb push gemma-4-E2B-it.litertlm /sdcard/Android/data/com.example.ondeviceai_v5cam/files/slm/
```

**학생용 주제 임베딩**을 설치할 때는 PC에 저장소 ZIP을 풀고 `README.md`가 있는 폴더에 받은 두 파일을 둔다. 그 폴더에서 아래 명령을 실행하면 토큰 표를 생성하고, 두 파일을 태블릿에 필요한 이름으로 복사한다.

```shell
python -m pip install sentencepiece protobuf
python tools/export_embedding_vocab.py sentencepiece.model gemma_spm.vocab
adb shell mkdir -p /sdcard/Android/data/com.example.ondeviceai_v5cam/files/slm
adb push embeddinggemma-300M_seq256_mixed-precision.tflite /sdcard/Android/data/com.example.ondeviceai_v5cam/files/slm/embedder_gemma.tflite
adb push gemma_spm.vocab /sdcard/Android/data/com.example.ondeviceai_v5cam/files/slm/
```

**교수자용 수업 연관어**를 설치할 때는 교수자 태블릿을 연결하고, PC에서 받은 모델 파일이 있는 폴더에서 실행한다.

```shell
adb shell mkdir -p /sdcard/Android/data/com.example.ondeviceai_teacher_v2/files/slm
adb push gemma3-1b-it-int4.litertlm /sdcard/Android/data/com.example.ondeviceai_teacher_v2/files/slm/
```

USB로 복사를 마치면 태블릿에서 해당 앱을 다시 연다.

기본 모둠 모니터링과 개입 이력은 교수자용 대시보드에서 확인할 수 있다. 수업 후 원음을 이용해 전사를 다시 검토하는 기능에는 녹음에 동의해 저장한 수업 자료와 별도 음성 모델·설정이 필요하다. 입력 파일과 적용 조건은 [DeviceRevisionInputs.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/DeviceRevisionInputs.kt)에 정의되어 있다.

## 기능을 수정할 때

- **학생 개입 조건과 문구**는 [RuleEngine.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngine.kt), [기본 임계값](student/app/src/main/assets/thresholds_full.json), [RuleEngineHolder.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngineHolder.kt)에서 확인할 수 있다.
- **요약과 주제 재판정**은 [TopicSlm.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicSlm.kt), **토론 키워드와의 의미 유사도**는 [TopicEmbedder.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicEmbedder.kt)에 구현되어 있다.
- **교수자용 전체화면과 모둠 상세화면**은 [MainActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/MainActivity.kt)와 [GroupDetailActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/GroupDetailActivity.kt), **보고서 분석**은 [ReportAnalysis.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/ReportAnalysis.kt)에서 수정할 수 있다.

## 외부 구성요소

음성 처리에는 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), [Silero VAD](https://github.com/snakers4/silero-vad), [CAM++](https://github.com/modelscope/3D-Speaker), [Moonshine 한국어 모델](https://k2-fsa.github.io/sherpa/onnx/moonshine/models-v2.html), [pyannote segmentation](https://huggingface.co/pyannote/segmentation-3.0)을 사용한다. 한국어 Moonshine 가중치에는 비상업용 Moonshine Community License가 적용된다. Kotlin API와 모델 출처의 고지는 [third_party](third_party/)에, 보고서용 나눔명조 글꼴 고지는 [OFL.txt](teacher/app/src/main/assets/report_fonts/OFL.txt)에 있다.
