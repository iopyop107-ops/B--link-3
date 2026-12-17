package org.blink.app.capture

/** Capture presets. The encoder selector may negotiate a lower supported mode. */
enum class VideoQualityProfile(
    val title: String,
    val maxLongEdge: Int,
    val preferredFps: Int,
    val bitrateCeiling: Int,
    val bitrateFloor: Int
) {
    ECONOMY("اقتصادي · حتى 720p / 30 FPS", 1280, 30, 4_000_000, 350_000),
    BALANCED("متوازن · حتى 1080p / 30 FPS", 1920, 30, 8_000_000, 500_000),
    SMOOTH("سلس · حتى 720p / 60 FPS", 1280, 60, 6_000_000, 450_000),
    HIGH("مرتفع · حتى 1440p / 60 FPS", 2560, 60, 16_000_000, 650_000),
    ULTRA("فائق · حتى 4K / 30 FPS", 3840, 30, 24_000_000, 900_000);

    data class Dimensions(val width: Int, val height: Int)

    fun dimensions(sourceWidth: Int, sourceHeight: Int): Dimensions {
        require(sourceWidth >= 2 && sourceHeight >= 2) { "Source dimensions must be positive" }
        val scale = minOf(1.0, maxLongEdge.toDouble() / maxOf(sourceWidth, sourceHeight))
        val width = ((sourceWidth * scale).toInt() and -2).coerceAtLeast(2)
        val height = ((sourceHeight * scale).toInt() and -2).coerceAtLeast(2)
        return Dimensions(width, height)
    }

    /** Common landscape/portrait tiers avoid odd, codec-unfriendly scale ratios. */
    fun resolutionCandidates(sourceWidth: Int, sourceHeight: Int): List<Dimensions> {
        val base = dimensions(sourceWidth, sourceHeight)
        val tiers = listOf(3840, 2560, 1920, 1600, 1440, 1280, 1080, 960, 854, 720, 640, 480)
        val longEdge = maxOf(base.width, base.height)
        val candidates = tiers.asSequence()
            .filter { it <= longEdge }
            .map { edge ->
                val scale = edge.toDouble() / longEdge.toDouble()
                Dimensions(
                    ((base.width * scale).toInt() and -2).coerceAtLeast(2),
                    ((base.height * scale).toInt() and -2).coerceAtLeast(2)
                )
            }
            .toList()
        return (listOf(base) + candidates)
            .distinctBy { it.width to it.height }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
    }

    /** Prefer the chosen frame rate, falling back to common hardware-safe values. */
    fun frameRateCandidates(): List<Int> = listOf(preferredFps, 30, 24, 15).distinct()

    fun supportedFrameRate(isSupported: (Int) -> Boolean): Int =
        frameRateCandidates().firstOrNull(isSupported) ?: 15

    fun initialBitrate(width: Int, height: Int, fps: Int): Int {
        val estimate = (width.toLong() * height.toLong() * fps.toLong() / 10L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return estimate.coerceIn(bitrateFloor, (bitrateCeiling * 0.75).toInt())
    }

    companion object {
        fun fromName(name: String?): VideoQualityProfile =
            values().firstOrNull { it.name == name } ?: BALANCED
    }
}
