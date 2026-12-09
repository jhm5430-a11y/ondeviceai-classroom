# 온디바이스 AI 협력학습 지원 앱

학생용 앱은 모둠의 대화를 기록하고 토론 참여를 안내합니다. 교수자용 앱에서는 여러 모둠의 활동을 한눈에 보고, 수업 후 과정평가 보고서를 만들 수 있습니다.

## 태블릿에 바로 설치

1. **앱을 사용할 태블릿**에서 아래 링크를 눌러 설치 파일(APK)을 받으세요.
   - 모둠에서 사용하는 태블릿 → [학생용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0/classroom-student.apk)
   - 선생님이 사용하는 태블릿 → [교수자용 APK 다운로드](https://github.com/jhm5430-a11y/ondeviceai-classroom/releases/download/v1.0.0/classroom-teacher.apk)
2. 다운로드가 끝나면 알림을 누르세요. **내 파일 → 다운로드**에서도 받은 APK를 열 수 있습니다.
3. 설치 권한을 요청하면 **설정 → 이 출처 허용**을 켜고 뒤로 돌아오세요. 바로 설치 화면이 뜨면 다음 단계로 가세요.
4. **설치 → 열기**를 누르세요. 학생용 앱에서 마이크 사용 권한을 요청하면 **앱 사용 중에만 허용**을 선택해 주세요.

기본 음성 인식과 화자 구분 기능은 APK에 포함되어 있습니다. **대화 요약, 주제 판단, 수업 연관어 또는 과정평가 보고서**를 사용하시려면 아래 [모델 파일 직접 다운로드](#모델-파일-직접-다운로드)에서 해당 기능의 파일을 받아 주세요.

## 모델 파일 직접 다운로드

아래에서 사용할 기능을 골라 파일을 받아 주세요. 파일을 넣을 때 `slm` 폴더가 없으면 해당 앱의 `files` 폴더 안에 만들어 주세요.

### 교수자 태블릿

- **과정평가 보고서** — [E4B 모델 받기](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm?download=true)를 누르세요. 받은 파일은 **다운로드** 폴더에 그대로 두세요. 교수자 앱에서 **수업 보고서 → 설정 → E4B 모델 가져오기**를 누르고 파일을 선택하세요. **E4B 준비됨**이 뜨면 완료입니다.
- **수업 연관어** — [1B 모델 받기](https://huggingface.co/litert-community/Gemma3-1B-IT/resolve/main/gemma3-1b-it-int4.litertlm?download=true)를 누르세요. 받은 파일을 이름 그대로 아래 폴더에 복사한 뒤 교수자 앱을 다시 열어 주세요.

**수업 연관어 파일을 넣는 곳** · 내장 저장공간의 `Android/data/com.example.ondeviceai_teacher_v2/files/slm/`

### 학생 태블릿

- **대화 요약·주제 재판정** — [E2B 모델 받기](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true)를 누르세요. 받은 파일을 이름 그대로 아래 학생용 폴더에 복사해 주세요.
- **대화와 토론 주제의 유사도 표시** — [주제 비교 모델](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/embeddinggemma-300M_seq256_mixed-precision.tflite?download=true)과 [어휘 원본 파일](https://huggingface.co/litert-community/embeddinggemma-300m/resolve/main/sentencepiece.model?download=true)을 받으세요. 모델 파일의 이름을 `embedder_gemma.tflite`로 바꾸고, 어휘 원본은 [변환 도구](tools/export_embedding_vocab.py)로 `gemma_spm.vocab`을 만들어 주세요. 준비된 두 파일을 같은 학생용 폴더에 넣어 주세요.

**학생용 파일을 넣는 곳** · 내장 저장공간의 `Android/data/com.example.ondeviceai_v5cam/files/slm/`

파일을 복사한 뒤 학생용 앱을 다시 열어 주세요.

다운로드할 때 사용 승인을 요청받으면 해당 모델 페이지에서 로그인하고 사용 조건에 동의한 뒤 다운로드 링크를 다시 눌러 주세요. [E4B](https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm) · [1B](https://huggingface.co/litert-community/Gemma3-1B-IT) · [E2B](https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm) · [주제 비교 모델](https://huggingface.co/litert-community/embeddinggemma-300m)

<details>
<summary>개발 참고 자료</summary>

앱 소스는 [학생용](student/)과 [교수자용](teacher/)으로 나누어져 있습니다.

- **학생 개입 조건과 문구**는 [RuleEngine.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngine.kt), [기본 임계값](student/app/src/main/assets/thresholds_full.json), [RuleEngineHolder.kt](student/app/src/main/java/com/example/ondeviceai_v5/RuleEngineHolder.kt)에서 확인할 수 있습니다.
- **요약과 주제 재판정**은 [TopicSlm.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicSlm.kt), **토론 키워드와의 의미 유사도**는 [TopicEmbedder.kt](student/app/src/main/java/com/example/ondeviceai_v5/TopicEmbedder.kt)에 구현되어 있습니다.
- **교수자용 전체화면과 모둠 상세화면**은 [MainActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/MainActivity.kt)와 [GroupDetailActivity.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/GroupDetailActivity.kt), **보고서 분석**은 [ReportAnalysis.kt](teacher/app/src/main/java/com/example/ondeviceai_teacher_v2/ReportAnalysis.kt)에서 수정할 수 있습니다.

</details>

## 외부 구성요소

음성 처리에는 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), [Silero VAD](https://github.com/snakers4/silero-vad), [CAM++](https://github.com/modelscope/3D-Speaker), [Moonshine 한국어 모델](https://k2-fsa.github.io/sherpa/onnx/moonshine/models-v2.html), [pyannote segmentation](https://huggingface.co/pyannote/segmentation-3.0)을 사용합니다. 한국어 Moonshine 가중치에는 비상업용 Moonshine Community License가 적용됩니다. Kotlin API와 모델 출처의 고지는 [third_party](third_party/)에, 보고서용 나눔명조 글꼴 고지는 [OFL.txt](teacher/app/src/main/assets/report_fonts/OFL.txt)에 있습니다.
