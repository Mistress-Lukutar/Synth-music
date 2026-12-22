package com.synth.synthmusic.ui.nowplaying.components

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.synth.synthmusic.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Extracts a small color palette from the given artwork URI.
 *
 * The result is returned on a best-effort basis; if the image cannot be loaded
 * or no colors can be extracted an empty list is returned and the caller should
 * fall back to the theme accent colors.
 *
 * @param context Context used to load the image.
 * @param artworkUri URI of the artwork to extract colors from.
 * @return List of dominant colors extracted from the cover art.
 */
suspend fun extractCoverColors(context: Context, artworkUri: String?): List<Color> =
    withContext(Dispatchers.IO) {
        val request = ImageRequest.Builder(context)
            .data(artworkUri)
            .placeholder(R.drawable.ic_placeholder_artwork)
            .error(R.drawable.ic_placeholder_artwork)
            .allowHardware(false)
            .build()

        val drawable = try {
            when (val result = context.imageLoader.execute(request)) {
                is SuccessResult -> result.drawable
                is ErrorResult -> result.drawable
            }
        } catch (_: Exception) {
            null
        } ?: return@withContext emptyList()

        val bitmap = drawable.toBitmap()
        val palette = Palette.from(bitmap).generate()

        listOfNotNull(
            palette.vibrantSwatch,
            palette.lightVibrantSwatch,
            palette.darkVibrantSwatch,
            palette.mutedSwatch
        )
            .map { Color(it.rgb) }
            .ifEmpty { emptyList() }
    }

/**
 * White neon: the snap target for low-saturation (neutral) cover colors.
 * First entry of [NeonPalette].
 */
private val WhiteNeon = Color(0xFFFFFFFF)

/**
 * Fixed palette of bright neon colors inspired by real neon signage.
 *
 * The visualizer accent is the dominant cover color snapped to the nearest
 * entry by hue (circular distance), so every track renders in one of these
 * known-pleasant neon tones instead of an arbitrary remapped HSV value.
 * White is handled separately: any near-neutral source snaps to it.
 */
val NeonPalette: List<Color> = listOf(
    WhiteNeon,
    Color(0xFF39FF14), // Neon green
    Color(0xFF00FFF7), // Neon cyan
    Color(0xFF2979FF), // Neon blue
    Color(0xFFBC13FE), // Neon purple
    Color(0xFFFF6EC7), // Neon pink
    Color(0xFFFF073A), // Neon red
    Color(0xFFFF6B00), // Neon orange
    Color(0xFFFFDD00)  // Neon yellow, shifted toward orange
)

// Sources less saturated than this are treated as neutral and snap to white.
private const val NeonNeutralSaturation = 0.15f

/**
 * Snaps a source color to the nearest fixed neon color by hue.
 *
 * Cover colors are often dark or muddy; using them directly makes visualizer
 * bars and disc borders blend into the dark background. The accent is still
 * derived from the cover, but its hue selects the closest entry of
 * [NeonPalette] instead of being remapped directly, which keeps the result
 * within a curated set of bright neon tones.
 *
 * @param color Source color whose hue drives the palette selection.
 * @return The nearest neon color from the palette.
 */
fun neonTint(color: Color): Color {
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(color.toArgb(), hsv)
    if (hsv[1] < NeonNeutralSaturation) return WhiteNeon

    val sourceHue = hsv[0]
    var best = NeonPalette[1]
    var bestDistance = Float.MAX_VALUE
    for (candidate in NeonPalette.drop(1)) {
        val candidateHsv = FloatArray(3)
        android.graphics.Color.colorToHSV(candidate.toArgb(), candidateHsv)
        val diff = kotlin.math.abs(candidateHsv[0] - sourceHue)
        val distance = minOf(diff, 360f - diff)
        if (distance < bestDistance) {
            bestDistance = distance
            best = candidate
        }
    }
    return best
}

/**
 * Remembers the dominant colors of the current artwork as a Compose state.
 *
 * @param artworkUri URI of the artwork to extract colors from.
 * @return List of dominant colors; empty until the first extraction completes.
 */
@Composable
fun rememberCoverColors(artworkUri: String?): List<Color> {
    val context = androidx.compose.ui.platform.LocalContext.current
    var colors by remember(artworkUri) { mutableStateOf(emptyList<Color>()) }

    LaunchedEffect(artworkUri) {
        colors = extractCoverColors(context, artworkUri)
    }

    return colors
}
