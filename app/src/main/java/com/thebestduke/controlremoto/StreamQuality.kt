package com.thebestduke.controlremoto

/**
 * Niveles de calidad que el controlador puede elegir.
 *  - maxDimension / bitrate / fps: transmisión en video H.264 (modo principal).
 *  - jpegMaxDimension / jpegQuality / jpegFps: modo de respaldo con imágenes JPEG.
 */
enum class StreamQuality(
    val id: String,
    val maxDimension: Int,
    val bitrate: Int,
    val fps: Int,
    val jpegMaxDimension: Int,
    val jpegQuality: Int,
    val jpegFps: Int,
) {
    FLUIDA("fluida", 1280, 4_000_000, 60, 720, 50, 20),
    EQUILIBRADA("equilibrada", 1920, 8_000_000, 60, 1080, 65, 15),
    MAXIMA("maxima", 2560, 16_000_000, 60, 1440, 80, 12);

    companion object {
        val DEFAULT = EQUILIBRADA

        fun fromId(id: String?): StreamQuality = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
