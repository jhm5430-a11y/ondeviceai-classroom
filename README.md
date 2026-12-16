# 온디바이스 AI 협력학습 지원 앱 · 다기기 시험판

학생용 앱은 모둠의 발언을 기록하고 토론을 안내합니다. 교수자용 앱에서는 여러 모둠의 활동을 확인하고 수업 후 과정평가 보고서를 작성할 수 있습니다.

이 브랜치에는 **Galaxy Tab S9 FE+, S10 FE+, S11 FE+, 기타 Android 태블릿, Chromebook**을 고를 수 있는 기기 설정이 있습니다. 두 앱 모두 자동 감지를 기본으로 사용합니다. 기존 [태블릿용 1.0](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/tag/v1.0.0)과 함께 설치할 수 있으며 설정과 수업 자료는 앱별로 저장됩니다.

## 설치 파일

| 사용할 기기 | Android 설치 파일 |
|---|---|
| 모둠별 학생 기기 | [학생용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0-multi.1/classroom-student-multi.apk) |
| 교사용 기기 | [교수자용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0-multi.1/classroom-teacher-multi.apk) |

[시험판 배포 내역](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/tag/v1.0.0-multi.1) · [파일 무결성 확인용 SHA-256](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0-multi.1/SHA256SUMS.txt) · [기존 태블릿용 브랜치](https://github.com/jhm5430-a11y/ondeviceai-classroom/tree/main)

Android 8.0 이상에서 64비트 ARM 또는 x86 앱을 실행할 수 있어야 합니다. 두 설치 파일은 시험용 디버그 빌드입니다. 학교에서 관리하는 크롬북은 Android 앱 실행과 APK 설치가 모두 허용되어야 합니다.

## 기기 선택과 검증 범위

상단의 **기기 선택**에서 자동으로 감지한 결과를 확인하고 필요하면 기종을 직접 고르세요. 선택한 설정은 다음 실행에도 유지됩니다. Galaxy Tab S11 FE+의 기기 코드는 확인되지 않아 자동 감지가 되지 않을 때 수동으로 선택할 수 있습니다.

![학생용 앱에서 Chromebook을 선택한 예시](docs/device-selection.png)

Android 13 x86_64 에뮬레이터에서 두 앱 설치, 기기 선택 저장, 창 크기 변경, 주소를 통한 연결과 승인, 합성 음성으로 화자 등록과 한국어 전사를 확인했습니다. 기종별 실제 마이크와 성능, 학교 무선망에서 기기 간 연결, 선택형 대형 모델의 실행은 실기기 검증이 남아 있습니다.

[학생용 화면 예시](docs/student-dashboard.png) · [교수자용 화면 예시](docs/teacher-dashboard.png) · [좁은 창에서의 모둠 카드](docs/teacher-narrow.png)

## 수업 준비

1. 위 표에서 각 기기의 역할에 맞는 APK를 받아 설치하세요. 앱 이름 끝에 **멀티**가 붙습니다. 학생용은 마이크 권한이 필요합니다.
2. 두 앱 상단의 **기기 선택**을 누르세요. 기기 설정은 학생의 목소리를 등록하거나 수업을 시작하기 전에 마치세요.
3. 교수자용을 열고 같은 네트워크에서 학생용의 **교사 연결**을 누르세요. 학생용에서 이 버튼을 길게 누르면 모둠 번호를 바꿀 수 있습니다. 모둠별로 서로 다른 번호를 사용하세요.
4. 자동 검색이 어려우면 학생용에서 연결을 끊고 **주소로 연결**을 누르세요. 교수자 화면 왼쪽 위에 보이는 주소와 포트를 함께 입력하세요. 예시 형식은 `192.168.0.12:45000`입니다. 10.x, 172.16~31.x, 192.168.x 대역의 사설 IPv4만 받습니다. 교수자 앱을 다시 열면 포트가 바뀔 수 있습니다.
5. 교수자용 **연결 관리**에서 해당 기기를 체크하고 **적용**하세요. 학생용에 **연결됨**이 뜨면 모둠별로 화자를 등록하고 짧은 발화와 안내 음성을 확인하세요. 음성 안내를 쓰려면 기기에 한국어 음성 합성 서비스도 준비하세요.

## 기기를 선택하면 달라지는 점

| 선택 항목 | 학생용 음성 처리 | 대화 요약과 수업 보고서 |
|---|---|---|
| Galaxy Tab S9 FE+, S10 FE+, S11 FE+ | 부동소수점 입력을 먼저 시도합니다. Android 13 이상에서 기기 내 인식이 가능하면 해당 서비스를 먼저 사용합니다. | 저사양으로 분류되지 않은 ARM64 기기에서 GPU 초기화를 먼저 시도합니다. 실패하면 CPU를 사용합니다. |
| 기타 Android 태블릿 | 16비트 PCM과 내장 한국어 Moonshine을 우선 사용합니다. | CPU |
| Chromebook | 16비트 PCM과 내장 한국어 Moonshine을 우선 사용합니다. 시스템 표시줄과 창 조절 공간을 남깁니다. | CPU |

- 앱 설치 대상은 Android 8.0 이상, ARM64 또는 x86_64 앱을 실행할 수 있는 기기입니다. 음성 입력은 16kHz 모노를 사용합니다. 우선 형식으로 마이크를 열 수 없으면 다른 형식을 시도합니다. 기기의 인식 서비스가 실패하면 해당 발화와 그 뒤의 발화를 내장 모델로 처리합니다. 말소리 없음이나 인식 결과 없음으로 정상 응답한 경우에는 빈 결과를 유지합니다.
- 자동 감지는 S9 FE+의 SM-X610·X616 계열과 S10 FE+의 SM-X620·X626 계열, 모델명과 ChromeOS 기능 정보를 활용합니다. 실제 하드웨어와 서비스 지원 여부에 따라 사용 가능한 기능이 달라집니다.
- 크롬북은 [Android 앱 실행을 지원하는 환경](https://developer.android.com/develop/devices/chromeos/learn/device-support)에서 [학교·기관의 앱 설치 정책](https://support.google.com/chromebook/answer/7021273?hl=ko)도 확인하세요. 이 파일은 직접 설치하는 시험용 APK입니다. 학교 관리 기기에서 APK 설치가 제한될 수 있습니다. 교내 무선망의 기기 간 차단이나 ChromeOS의 네트워크 구성에 따라 주소 연결도 제한될 수 있습니다. 이 경우 교수자용은 Android 태블릿에서 먼저 시험하세요.
- 교수자 화면은 넓은 창에서 왼쪽에 제어 메뉴, 오른쪽에 모둠 카드를 둡니다. 좁은 창에서는 메뉴 아래에 카드를 둡니다. 카드 영역의 너비가 720dp 이상이면 한 줄에 두 모둠을 표시합니다. 나머지 모둠은 스크롤해서 볼 수 있습니다.

## 기본 기능과 선택 모델

기본 한국어 전사, 말소리 감지, 등록음 기반 CAM++ 화자 구분은 설치 파일에 들어 있습니다. 학생용에는 중첩 발화 감지 모델도 포함됩니다. 별도 모델 없이 실행할 수 있습니다. 주제 비교, 대화 요약, 주제 재판정, 연관어 생성, AI 보고서에는 아래의 선택 파일을 사용합니다. 기기에 따라 메모리가 부족하거나 처리 시간이 길어질 수 있습니다.

## 모델 파일 직접 다운로드

공식 모델 페이지에서 파일을 내려받은 뒤 **기기 선택 → 모델 파일 → 파일 선택**에서 한 파일씩 가져오세요. 수업 보고서용 E4B는 교수자용 보고서 설정에서 따로 불러옵니다. 기존에 저장한 파일은 자동으로 덮어쓰지 않습니다. PC를 이용해 직접 복사할 때는 아래 앱별 경로에 `slm` 폴더를 만드세요.

### 교수자용 기기

- **과정평가 보고서** — [E4B 모델 받기](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm?download=true)를 누르세요. 받은 파일은 **다운로드** 폴더에 그대로 두세요. 교수자 앱에서 **보고서로 내보내기 → 설정 → E4B 모델 가져오기**를 누르고 파일을 선택하세요. **E4B 준비됨**이 뜨면 완료입니다.
- **수업 연관어** — [1B 모델 받기](https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.litertlm?download=true)를 누르세요. 교수자 앱의 모델 파일 메뉴에서 원래 이름으로 가져오세요.

**수업 연관어 파일을 넣는 곳** · 내장 저장공간의 `Android/data/kr.ondevice.classroom.teacher/files/slm/`

### 학생용 기기

- **대화 요약·주제 재판정** — [E2B 모델 받기](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true)를 누르세요. 학생 앱의 모델 파일 메뉴에서 원래 이름으로 가져오세요.
- **대화와 토론 주제의 유사도 표시** — [주제 비교 모델](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/embeddinggemma-300M_seq256_mixed-precision.tflite?download=true)과 [어휘 원본 파일](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/sentencepiece.model?download=true)을 받으세요. 모델 파일의 이름을 `embedder_gemma.tflite`로 바꾸고, 어휘 원본은 [변환 도구](tools/export_embedding_vocab.py)로 `gemma_spm.vocab`을 만들어 주세요. PC에 Python과 `sentencepiece`를 설치하고 소스 폴더에서 `python tools/export_embedding_vocab.py sentencepiece.model gemma_spm.vocab`을 실행하면 됩니다. 준비한 두 파일을 학생 앱에서 하나씩 가져오세요.

**학생용 파일을 넣는 곳** · 내장 저장공간의 `Android/data/kr.ondevice.classroom.student/files/slm/`

파일을 복사한 뒤 학생용 앱을 다시 열어 주세요.

다운로드할 때 사용 승인을 요청받으면 해당 모델 페이지에서 로그인하고 사용 조건에 동의한 뒤 다운로드 링크를 다시 눌러 주세요. [E4B](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm) · [1B](https://huggingface.co/litert-community/Gemma3-1B-IT) · [E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) · [주제 비교 모델](https://huggingface.co/litert-community/embeddinggemma-300m)

## 소스에서 다시 빌드하기

압축을 풀고 최상위 폴더에서 실행하세요. Android Studio의 JDK와 Android SDK 37이 필요합니다. Gradle이 처음 실행될 때 종속성을 내려받을 수 있어야 합니다. 두 앱이 같은 `common`과 `third_party` 폴더를 참조하므로 압축을 푼 폴더 구조를 유지하세요.

GitHub에서 받은 소스에는 빌드 시 사용하는 대용량 모델과 네이티브 라이브러리가 빠져 있습니다. 최상위 폴더에서 `python tools/prepare_assets.py`를 먼저 실행하세요. 도구가 원본 파일과 압축 안의 라이브러리 해시를 확인합니다.

Windows PowerShell에서는 다음 두 명령을 실행하세요.

```powershell
.\student\gradlew.bat -p student assembleDebug testDebugUnitTest
.\teacher\gradlew.bat -p teacher assembleDebug
```

Android Studio에서 작업할 때는 `student` 또는 `teacher` 폴더를 각각 프로젝트로 여세요. 설치 파일은 두 프로젝트의 `app/build/outputs/apk/debug/app-debug.apk`에 생성됩니다. 기존 다기기용 앱을 업데이트하려면 처음 설치한 버전과 같은 서명 키가 필요합니다. 압축 파일에는 서명 키를 포함하지 않았습니다.

<details>
<summary>개발 참고 자료</summary>

앱 소스는 [학생용](student/)과 [교수자용](teacher/)으로 나누어져 있습니다.

- **학생 개입 조건과 문구**는 [RuleEngine.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngine.kt), [기본 임계값](student/app/src/main/assets/thresholds_full.json), [RuleEngineHolder.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngineHolder.kt)에서 확인할 수 있습니다.
- **요약과 주제 재판정**은 [TopicSlm.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicSlm.kt), **토론 키워드와의 의미 유사도**는 [TopicEmbedder.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicEmbedder.kt)에 구현되어 있습니다.
- **교수자용 전체화면과 모둠 상세화면**은 [MainActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/MainActivity.kt)와 [GroupDetailActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/GroupDetailActivity.kt), **보고서 분석**은 [ReportAnalysis.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/ReportAnalysis.kt)에서 수정할 수 있습니다.

</details>

## 외부 구성요소

음성 처리에는 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), [Silero VAD](https://github.com/snakers4/silero-vad), [CAM++](https://github.com/modelscope/3D-Speaker), [Moonshine 한국어 모델](https://k2-fsa.github.io/sherpa/onnx/moonshine/models-v2.html), [pyannote segmentation](https://huggingface.co/pyannote/segmentation-3.0)을 사용합니다. 한국어 Moonshine 가중치에는 비상업용 Moonshine Community License가 적용됩니다. Kotlin API와 모델 출처의 고지는 [third_party](third_party/)에, 보고서용 나눔명조 글꼴 고지는 [OFL.txt](teacher/app/src/main/assets/report_fonts/OFL.txt)에 있습니다.
