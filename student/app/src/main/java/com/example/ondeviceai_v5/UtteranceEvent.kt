package com.example.ondeviceai_v5

/**
 * 하류 데이터 계약 (CLAUDE.md §4)
 * 입력단이 뱉는 발화 이벤트 — 다음 스프린트의 rule engine이 그대로 받아먹는 구조.
 * "화자ID·시간·텍스트·신뢰도" 4축은 유지. 중첩 관련 필드는 확장(§4 조정 허용 범위).
 */
data class UtteranceEvent(
    val sessionId: String,           // 세션 식별
    val groupId: String,             // 모둠 식별 (Gini 분석 단위)
    val speakerId: String,           // enrolled 이름 또는 "unknown" (중첩 시 우세 화자)
    val startMs: Long,               // 세션 시작 기준 발화 시작 (ms)
    val endMs: Long,                 // 발화 종료 (ms)
    val text: String,                // Moonshine 전사 (중첩 구간은 신뢰 낮음 → 비울 수 있음)
    val confidence: Float,           // STT 신뢰도 (현재는 RTF — 품질 지표)
    val wavPath: String? = null,     // 발화 세그먼트 WAV (검증/후처리용, 선택)
    // ── 중첩발화(overlap) 감지 결과 — 임베딩 동시상승 기반 (구 F0 방식 대체) ──
    val overlap: Boolean = false,    // 동시발화 구간 포함 여부 (텍스트 신뢰 낮음)
    val secondSpeakerId: String? = null, // 중첩 시 상대 화자 (없으면 null)
    val secondScore: Float = 0f,     // (구 필드 — CSV 호환용, 현재 0)
    val f0Primary: Float = 0f,       // (구 F0 필드 — CSV 호환용, 현재 0)
    val f0Secondary: Float = 0f,
    val overlapMs: Long = 0L,        // 이 발화 안의 중첩 지속시간 (판단단 중첩 규칙 입력)
)
