package kr.ondevice.classroom

/** Presets are display and inference preferences, never claims about the installed hardware. */
enum class DeviceChoice(val title: String, val panelDp: Int) {
    AUTO("자동 감지", 0),
    TAB_S9("Galaxy Tab S9 FE+", 330),
    TAB_S10("Galaxy Tab S10 FE+", 352),
    TAB_S11("Galaxy Tab S11 FE+", 330),
    TABLET("기타 Android 태블릿", 310),
    CHROMEBOOK("Chromebook", 292);

    companion object {
        fun detect(model: String, chromeOs: Boolean): DeviceChoice {
            if (chromeOs) return CHROMEBOOK
            val name = model.uppercase().replace(" ", "")
            return when {
                name.startsWith("SM-X610") || name.startsWith("SM-X616") || "TABS9FE+" in name -> TAB_S9
                name.startsWith("SM-X620") || name.startsWith("SM-X626") || "TABS10FE+" in name -> TAB_S10
                "TABS11FE+" in name -> TAB_S11
                else -> TABLET
            }
        }
    }
}

data class DevicePolicy(
    val choice: DeviceChoice,
    val detected: DeviceChoice,
    val arm64: Boolean,
    val lowRam: Boolean,
    val systemSpeechAvailable: Boolean
) {
    val profile = if (choice == DeviceChoice.AUTO) detected else choice
    val desktop = detected == DeviceChoice.CHROMEBOOK || profile == DeviceChoice.CHROMEBOOK
    private val galaxy = !desktop && profile != DeviceChoice.TABLET
    val useSystemSpeech = galaxy && systemSpeechAvailable
    val tryGpu = galaxy && arm64 && !lowRam
    val preferPcm16 = desktop || profile == DeviceChoice.TABLET

    // Preserve the original 2 × 3 grid at tablet width. Smaller windows scroll tall cards.
    fun groupColumns(widthDp: Int): Int = if (widthDp >= 720) 2 else 1
}
