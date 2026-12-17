package org.blink.app.capture

/** AAC-LC stereo presets. 48 kHz remains the shared capture clock. */
enum class AudioStreamProfile(val title: String, val bitrate: Int) {
    ECONOMY("اقتصادي · 48 kbps", 48_000),
    LOW("خفيف · 64 kbps", 64_000),
    BALANCED("متوازن · 128 kbps", 128_000),
    HIGH("مرتفع · 192 kbps", 192_000),
    STUDIO("أعلى جودة · 256 kbps", 256_000);

    companion object {
        fun fromName(value: String?): AudioStreamProfile =
            values().firstOrNull { it.name == value } ?: BALANCED
    }
}
