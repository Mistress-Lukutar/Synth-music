package com.synth.synthmusic.ui.nowplaying.components

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.audiofx.Visualizer
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synth.synthmusic.ui.theme.SynthMusicTheme
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withRotation

internal const val DefaultBarCount = 80

// Natural logarithm of 2, used for time-based exponential decays.
private const val LN2 = 0.6931472f

internal const val DefaultSegmentsPerBar = 10
// Fixed bar thickness, density-independent.
private val BarWidth = 2.dp
private const val FirstSegmentBrightness = 1.0f
private const val OuterSegmentMaxAlpha = 0.75f
// Glow constants.
private const val GlowSizeMultiplier = 5f
private const val GlowAlpha = 0.3f
private const val GlowAlphaThreshold = 0.05f
private const val GlowBitmapScale = 0.5f
private const val GlowBlurRadiusPx = 4.5f

// Motion analysis constants. All frame-based factors are tuned for the
// Visualizer's maximum capture rate (~20 Hz). Retention per frame is the
// complement of the factor (e.g. attack 0.92 keeps 8% of the previous height).
// Each tuning step stretched the smoothing time constants by 25%
// (retention^1.25) for a calmer reaction.
private const val AttackFactor = 0.92f
private const val ReleaseFactor = 0.75f
private const val MinBarHeight = 0.0f
private const val MaxBarHeight = 2.0f

// FFT byte pairs are signed values in [-128, 127]; the largest possible bin
// magnitude is 128 * sqrt(2). Dividing by it maps magnitudes into [0, 1].
private const val FftMagnitudeScale = 181.02f

// Global automatic gain control: the whole spectrum is divided by a single
// recent peak so the spectral shape (and thus contrast) is preserved.
private const val PeakDecayHalfLifeSec = 2.5f
private const val MinPeak = 0.02f
// Below this frame maximum the music counts as silent and the ring falls
// back to a slow idle breathing animation.
private const val IdleThreshold = 0.01f
// Exponent applied after normalisation; > 1 pushes mid-level bands down and
// makes loud hits punchier.
private const val SpectrumGamma = 1.2f
// High-frequency bands carry far less energy than bass. Applied AFTER the AGC
// normalisation so the tilt lifts the top end for display without inflating
// the AGC peak reference (a pre-normalisation tilt would crush the bass).
// Strength is the extra gain at the very top of the band grid; lossy sources
// low-pass hard, so the treble needs several times more sensitivity than the
// bass to keep the last bars moving on every track.
private const val HighTiltStrength = 3.0f
// Shape of the treble tilt, applied as t^exponent over the normalized band
// position t in [0, 1]. A value below 1 makes sensitivity climb earlier (from
// ~mid-treble, a few kHz up) instead of only within the top fraction of the
// grid, where the previously linear tilt left bars nearly static.
private const val HighTiltExponent = 0.6f

// The Visualizer FFT extends to Nyquist (typically 24 kHz), but lossy sources
// low-pass well below that and musical energy above ~15 kHz is negligible;
// bands mapped there never move. The band grid is capped at this frequency.
private const val MaxVisualFreqHz = 10000f

// Beat detection on the smoothed bass envelope versus its slow average.
private const val BassAttackFactor = 0.5f
private const val BassReleaseFactor = 0.15f
private const val BassAverageRatePerSec = 2.5f
private const val BeatRatio = 1.35f
private const val BeatMinEnvelope = 0.05f
private const val BeatRefractorySec = 0.15f
private const val BeatPulseHalfLifeSec = 0.12f
// A beat boosts the bass bars (a fraction of the spectrum) plus a tiny
// global nudge, instead of lighting a rotating sector.
private const val BeatBandFraction = 0.15f
private const val BeatBoost = 0.4f
private const val BeatGlobalBoost = 0.08f

// Ring layout ratios, measured from the canvas center to its edge. The ring
// starts just outside the vinyl disc (207dp diameter on NowPlayingScreen,
// roughly half the canvas width) and extends to the canvas edge, so shrinking
// the disc requires retuning these.
private const val RingStartRatio = 0.59f
private const val Part1EndRatio = 0.66f
private const val Part2EndRatio = 0.68f
private const val Part3EndRatio = 0.95f

// How much of the accent color is mixed into the bright Part 2 tint.
private const val BrightTintMix = 0.5f

// How much of the accent color is mixed into the inner and outer ring tints.
private const val RingTintMix = 0.8f

// How far the bright Part 2 bars can extend beyond their ring bounds.
// 1.0f fills the ring exactly; values > 1.0f let the bars overlap neighbors.
private const val Part2OverlapFactor = 5f

private val SegmentHeight = 2.dp
private val SegmentGap = 1.dp

// Reusable offscreen bitmap for glow, keyed by scaled dimensions.
private val glowBitmapCache = mutableMapOf<Pair<Int, Int>, Bitmap>()

/**
 * Returns a reusable Bitmap for the glow layer at the requested full-size
 * dimensions. The bitmap is created at [GlowBitmapScale] resolution and cached
 * by its scaled size to avoid allocations on every frame. Only the most
 * recently requested size is kept: stale entries (e.g. after a resize or
 * configuration change) are recycled instead of leaking.
 */
private fun obtainGlowBitmap(fullWidth: Int, fullHeight: Int): Bitmap {
    val scaledWidth = (fullWidth * GlowBitmapScale).toInt().coerceAtLeast(1)
    val scaledHeight = (fullHeight * GlowBitmapScale).toInt().coerceAtLeast(1)
    val key = scaledWidth to scaledHeight

    val staleIterator = glowBitmapCache.entries.iterator()
    while (staleIterator.hasNext()) {
        val entry = staleIterator.next()
        if (entry.key != key) {
            staleIterator.remove()
            if (!entry.value.isRecycled) {
                entry.value.recycle()
            }
        }
    }

    return glowBitmapCache.getOrPut(key) {
        createBitmap(scaledWidth, scaledHeight)
    }
}

/**
 * A circular stacked-bar audio visualizer that wraps around the vinyl disc.
 *
 * The renderer is split into three concentric rings:
 * 1. An inner static ring with a radial transparency gradient.
 * 2. A middle bright ring whose bars pulse with the per-bar energy.
 * 3. An outer animated ring using the original stacked-segment logic.
 *
 * All rings are tinted by mixing white with the accent color. The inner and
 * outer rings use a heavier accent mix, while the middle bright ring uses a
 * lighter mix so it pops more.
 *
 * Only the first color from [barColors] is used as the accent color (with an
 * artificial brightness lift); when the list is empty the theme primary color
 * is used.
 *
 * @param modifier Modifier for layout.
 * @param audioSessionId Audio session to capture from.
 * @param isPlaying Whether audio is currently playing.
 * @param hasRecordAudioPermission Whether the RECORD_AUDIO permission is granted.
 * @param barColors Optional palette used to tint the bars. Only the first color
 *        is used; falls back to the theme primary color when empty.
 * @param barCount Number of radial columns.
 * @param segmentsPerBar Number of stacked segments in each column.
 */
@Composable
fun RadialBarVisualizer(
    modifier: Modifier = Modifier,
    audioSessionId: Int,
    isPlaying: Boolean,
    hasRecordAudioPermission: Boolean,
    barColors: List<Color> = emptyList(),
    barCount: Int = DefaultBarCount,
    segmentsPerBar: Int = DefaultSegmentsPerBar
) {
    if (!hasRecordAudioPermission) {
        return
    }

    val barHeights = remember {
        mutableStateListOf<Float>().apply { repeat(barCount) { add(MinBarHeight) } }
    }
    val analyzer = remember { AudioMotionAnalyzer(barCount) }
    val coroutineScope = rememberCoroutineScope()

    DisposableEffect(audioSessionId, isPlaying, barCount, hasRecordAudioPermission) {
        if (!isPlaying || !hasRecordAudioPermission) {
            for (i in barHeights.indices) {
                barHeights[i] = MinBarHeight
            }
            return@DisposableEffect onDispose { }
        }

        val effectiveSessionId = audioSessionId.takeIf { it != 0 } ?: 0
        Log.d("RadialBarVisualizer", "Creating Visualizer for session=$audioSessionId, effective=$effectiveSessionId")
        val visualizer = try {
            Visualizer(effectiveSessionId).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
                val maxRate = Visualizer.getMaxCaptureRate()
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            vis: Visualizer?,
                            waveform: ByteArray?,
                            samplingRate: Int
                        ) {
                        }

                        override fun onFftDataCapture(
                            vis: Visualizer?,
                            fft: ByteArray?,
                            samplingRate: Int
                        ) {
                            fft ?: return
                            analyzer.process(fft, samplingRate)
                        }
                    },
                    maxRate,
                    false,
                    true
                )
                enabled = true
                Log.d("RadialBarVisualizer", "Visualizer enabled successfully")
            }
        } catch (e: Exception) {
            Log.e("RadialBarVisualizer", "Failed to create Visualizer", e)
            null
        }

        // Pull analyzed heights onto the main thread synchronized with frame rate.
        val renderJob = coroutineScope.launch {
            while (isActive) {
                withFrameNanos { _ ->
                    analyzer.copyTo(barHeights)
                }
            }
        }

        onDispose {
            Log.d("RadialBarVisualizer", "Releasing Visualizer")
            renderJob.cancel()
            visualizer?.release()
        }
    }

    RadialBarVisualizerCanvas(
        barHeights = barHeights,
        barColors = barColors,
        segmentsPerBar = segmentsPerBar,
        modifier = modifier
    )
}

/**
 * Converts raw FFT data into music-reactive bar heights.
 *
 * The algorithm is driven by the actual spectrum:
 * - Frequency bins are mapped to bands on a logarithmic scale and averaged,
 *   then laid around the ring with 180-degree rotational symmetry: every bar
 *   repeats only at its diametrically opposite position.
 * - A single global AGC peak keeps the spectral shape intact (per-bar
 *   normalization would flatten it), with a gentle tilt boosting the
 *   energy-starved high end.
 * - Beat detection compares a smoothed bass envelope against its slow
 *   average; a beat boosts the bass bars instead of a rotating sector.
 * - During silence the ring falls back to a slow idle breathing animation.
 */
private class AudioMotionAnalyzer(private val barCount: Int) {
    private val lock = Any()

    private val heights = FloatArray(barCount)
    private val targets = FloatArray(barCount)
    // Distinct band values: half the ring. Bars are mapped with 180-degree
    // rotational symmetry, so each bar repeats only on its diametrically
    // opposite position and nowhere else.
    private val bandValues = FloatArray((barCount + 1) / 2)

    // Scratch buffer for the circular smoothing pass (same size as bandValues).
    private val bandScratch = FloatArray((barCount + 1) / 2)

    // Global AGC peak, the smoothed bass envelope and its slow average.
    // A single global peak preserves the spectral shape; per-band averages
    // flatten it and make every bar settle at the same level.
    private var recentPeak = MinPeak
    private var bassEnvelope = 0f
    private var bassAverage = 0f
    private var beatPulse = 0f
    private var lastBeatTimeNs = 0L
    private var lastFrameTimeNs = 0L
    private val startTimeNs = System.nanoTime()

    fun process(fft: ByteArray, samplingRateMilliHz: Int) {
        val binCount = fft.size / 2
        if (binCount <= 1) return

        // Cap the logarithmic band grid at MaxVisualFreqHz instead of Nyquist:
        // the top of the spectrum carries no usable musical energy and bands
        // mapped there would never move. The capture rate arrives in mHz.
        val nyquistHz = (samplingRateMilliHz / 2000f).takeIf { it > 0f } ?: 24000f
        val maxBin = (MaxVisualFreqHz * binCount / nyquistHz).toInt()
            .coerceIn(16, binCount)

        val nowNs = System.nanoTime()
        val dt = if (lastFrameTimeNs == 0L) {
            0.05f
        } else {
            ((nowNs - lastFrameTimeNs) / 1_000_000_000f).coerceIn(0.005f, 0.25f)
        }
        lastFrameTimeNs = nowNs

        // Normalized magnitudes in [0, 1]; the DC bin is skipped because it
        // only carries an offset, not musical energy.
        val magnitudes = FloatArray(binCount)
        for (i in 1 until binCount) {
            val real = fft[i * 2].toFloat()
            val imag = fft[i * 2 + 1].toFloat()
            magnitudes[i] = hypot(real, imag) / FftMagnitudeScale
        }

        val bass = averageMagnitude(magnitudes, 1, (binCount / 32).coerceAtLeast(2))

        synchronized(lock) {
            // Pass 1: raw per-band energies for half the ring; every bar
            // repeats only at its diametrically opposite position. The AGC
            // peak is taken from these UNTILTED values.
            val bandCount = bandValues.size
            var frameMax = 0f
            for (s in 0 until bandCount) {
                val startBin = logBin(s, bandCount, maxBin)
                var endBin = logBin(s + 1, bandCount, maxBin)
                // Crowded low-frequency bands can map to the same bin; give
                // every band at least one bin so none of them reads zero.
                if (endBin <= startBin) endBin = (startBin + 1).coerceAtMost(maxBin)
                val value = averageMagnitude(magnitudes, startBin, endBin)
                bandValues[s] = value
                if (value > frameMax) frameMax = value
            }

            // Pass 2: global AGC (instant attack, slow exponential release),
            // then tilt the top of the spectrum for display.
            val peakDecay = exp(-dt * LN2 / PeakDecayHalfLifeSec)
            recentPeak = max(recentPeak * peakDecay, frameMax).coerceAtLeast(MinPeak)
            for (s in 0 until bandCount) {
                val normalized = (bandValues[s] / recentPeak).coerceIn(0f, 1f)
                // Frequency-adaptive sensitivity: gain grows along the log band
                // axis as t^HighTiltExponent, so high bands get progressively
                // more amplification than low ones.
                val t = s.toFloat() / (bandCount - 1).coerceAtLeast(1)
                val tilted = normalized * (1f + HighTiltStrength * t.pow(HighTiltExponent))
                bandValues[s] = tilted.coerceAtMost(1f)
            }

            // Pass 3: circular Gaussian smoothing along the band axis
            // (kernel [1 2 6 2 1] / 12, indices wrap around). On the ring the
            // highest band sits next to the lowest one at both seams; blending
            // circular neighbours turns that hard bass-to-treble cut into a
            // gradual ramp where the seam bars share each other's motion. In
            // smooth spectral regions neighbours are already similar, so the
            // spectrum shape is preserved.
            for (s in 0 until bandCount) {
                val m2 = bandValues[(s + bandCount - 2) % bandCount]
                val m1 = bandValues[(s + bandCount - 1) % bandCount]
                val p1 = bandValues[(s + 1) % bandCount]
                val p2 = bandValues[(s + 2) % bandCount]
                bandScratch[s] =
                    (m2 + 2f * m1 + 6f * bandValues[s] + 2f * p1 + p2) / 12f
            }
            System.arraycopy(bandScratch, 0, bandValues, 0, bandCount)

            // Beat detection: fast bass envelope vs. its slow average, with a
            // refractory period so sustained bass does not machine-gun beats.
            bassEnvelope += (bass - bassEnvelope) *
                if (bass > bassEnvelope) BassAttackFactor else BassReleaseFactor
            bassAverage += (bass - bassAverage) *
                (BassAverageRatePerSec * dt).coerceAtMost(0.5f)
            val isBeat = bassEnvelope > bassAverage * BeatRatio + BeatMinEnvelope &&
                nowNs - lastBeatTimeNs > (BeatRefractorySec * 1_000_000_000f).toLong()
            if (isBeat) {
                beatPulse = 1f
                lastBeatTimeNs = nowNs
            }
            beatPulse *= exp(-dt * LN2 / BeatPulseHalfLifeSec)

            // Silence detection: when the bass envelope is near zero the track is
            // quiet and the ring falls back to a slow breathing animation.
            val idle = bassEnvelope < IdleThreshold
            val elapsedSec = (nowNs - startTimeNs) / 1_000_000_000f
            val beatBandCount = max(1, (bandCount * BeatBandFraction).toInt())

            // 180-degree rotational mapping: bar i and bar i + barCount/2
            // share band (i mod half) and are each other's only repeat, so
            // the spectrum ascends continuously clockwise around the ring.
            val half = max(1, barCount / 2)
            for (i in 0 until barCount) {
                val spectrumIndex = i % half

                val target = if (idle) {
                    // Slow breathing so the ring never looks dead.
                    0.06f + 0.05f * sin(elapsedSec * 1.2f + spectrumIndex * 0.35f)
                } else {
                    // bandValues is already AGC-normalised and tilted; gamma
                    // adds punch without crushing quiet bands.
                    val normalized = bandValues[spectrumIndex].pow(SpectrumGamma)
                    val beatBoost = if (spectrumIndex < beatBandCount) {
                        BeatBoost * (1f - spectrumIndex.toFloat() / beatBandCount)
                    } else {
                        0f
                    }
                    normalized + beatBoost * beatPulse + BeatGlobalBoost * beatPulse
                }
                targets[i] = target.coerceIn(MinBarHeight, MaxBarHeight)
            }

            // Smooth each bar toward its target with asymmetric factors.
            for (i in 0 until barCount) {
                val diff = targets[i] - heights[i]
                val factor = if (diff > 0) AttackFactor else ReleaseFactor
                heights[i] = (heights[i] + diff * factor).coerceIn(MinBarHeight, MaxBarHeight)
            }
        }
    }

    fun copyTo(destination: MutableList<Float>) {
        synchronized(lock) {
            for (i in heights.indices) {
                if (i < destination.size) {
                    destination[i] = heights[i]
                }
            }
        }
    }

    private fun averageMagnitude(magnitudes: FloatArray, start: Int, end: Int): Float {
        val from = start.coerceIn(0, magnitudes.size)
        val to = end.coerceIn(from, magnitudes.size)
        if (to <= from) return 0f
        var sum = 0f
        for (i in from until to) {
            sum += magnitudes[i]
        }
        return sum / (to - from)
    }

    /**
     * Maps a band index to an FFT bin on a logarithmic frequency scale: bands
     * are evenly spaced in log-frequency, so every band covers a constant
     * octave interval. Starting from bin 2 keeps DC leakage out of the mapping
     * and stops the lowest band from swallowing the whole low-mid range (the
     * previous curve mapped band 0 to roughly 0–1 kHz, which pinned the first
     * bars of the ring at maximum almost permanently). The grid ends at
     * [maxBin], which is capped below Nyquist — see [MaxVisualFreqHz].
     */
    private fun logBin(band: Int, totalBands: Int, maxBin: Int): Int {
        if (band <= 0) return 0
        if (band >= totalBands) return maxBin
        val minBin = 2f
        val t = band.toFloat() / totalBands
        val bin = minBin * (maxBin / minBin).pow(t)
        return bin.toInt().coerceIn(0, maxBin)
    }
}

/**
 * Stateless renderer for the radial stacked-bar visualizer.
 *
 * Draws three concentric rings around the center:
 * 1. Static ring with a transparency gradient.
 * 2. Bright energy ring whose bars scale with per-bar magnitude.
 * 3. Animated stacked-segment ring.
 *
 * All rings are tinted by mixing white with the neon accent color derived from
 * the cover. The inner and outer rings use a heavier accent mix
 * ([RingTintMix]), while the middle bright ring uses a lighter accent mix
 * ([BrightTintMix]).
 *
 * @param barHeights Per-bar magnitude values in the range [0, 1].
 * @param barColors Optional palette used to tint the bars. Only the first color
 *        is used; falls back to the theme primary color when empty.
 * @param segmentsPerBar Number of stacked segments in each column.
 * @param modifier Modifier for layout.
 */
@Composable
internal fun RadialBarVisualizerCanvas(
    barHeights: List<Float>,
    barColors: List<Color>,
    segmentsPerBar: Int,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val segmentHeightPx = with(density) { SegmentHeight.toPx() }
    val segmentGapPx = with(density) { SegmentGap.toPx() }
    val themePrimary = MaterialTheme.colorScheme.primary
    val barCount = barHeights.size

    val accentColor = neonTint(barColors.firstOrNull() ?: themePrimary)
    val brightTint = lerpColor(Color.White, accentColor, BrightTintMix)
    val ringTint = lerpColor(Color.White, accentColor, RingTintMix)

    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val halfMin = min(size.width, size.height) / 2f

        val part1Inner = halfMin * RingStartRatio
        val part1Outer = halfMin * Part1EndRatio
        val part2Outer = halfMin * Part2EndRatio
        val part3Outer = halfMin * Part3EndRatio

        // Draw all glow halos into a single lower-resolution offscreen bitmap,
        // then blur that bitmap once and draw it scaled back to the main canvas.
        val glowBitmap = obtainGlowBitmap(size.width.toInt(), size.height.toInt())
        val glowCanvas = Canvas(glowBitmap)
        glowBitmap.eraseColor(android.graphics.Color.TRANSPARENT)
        val glowScale = GlowBitmapScale

        drawStaticRing(
            targetCanvas = glowCanvas,
            scale = glowScale,
            center = center,
            innerRadius = part1Inner,
            outerRadius = part1Outer,
            barCount = barCount,
            segmentsPerBar = segmentsPerBar,
            segmentHeightPx = segmentHeightPx,
            segmentGapPx = segmentGapPx,
            color = ringTint
        )

        drawAnimatedRing(
            barHeights = barHeights,
            targetCanvas = glowCanvas,
            scale = glowScale,
            center = center,
            innerRadius = part2Outer,
            outerRadius = part3Outer,
            segmentsPerBar = segmentsPerBar,
            segmentHeightPx = segmentHeightPx,
            segmentGapPx = segmentGapPx,
            color = ringTint
        )

        drawIntoCanvas { mainCanvas ->
            mainCanvas.nativeCanvas.drawBitmap(
                glowBitmap,
                null,
                RectF(0f, 0f, size.width, size.height),
                null
            )
        }

        // Order matters: Part 2 is drawn last so it can visually overlap
        // Part 1 and Part 3 when its bars grow symmetrically.
        drawStaticRing(
            center = center,
            innerRadius = part1Inner,
            outerRadius = part1Outer,
            barCount = barCount,
            segmentsPerBar = segmentsPerBar,
            segmentHeightPx = segmentHeightPx,
            segmentGapPx = segmentGapPx,
            color = ringTint
        )

        drawAnimatedRing(
            barHeights = barHeights,
            center = center,
            innerRadius = part2Outer,
            outerRadius = part3Outer,
            segmentsPerBar = segmentsPerBar,
            segmentHeightPx = segmentHeightPx,
            segmentGapPx = segmentGapPx,
            color = ringTint
        )

        drawBrightEnergyRing(
            barHeights = barHeights,
            center = center,
            innerRadius = part1Outer,
            outerRadius = part2Outer,
            color = brightTint
        )
    }
}

/**
 * Draws the inner static ring.
 *
 * Each radial column has a fixed number of segments whose alpha increases from
 * transparent near the center to fully opaque at the outer edge of the ring.
 * Segments are distributed evenly so the ring fully spans from [innerRadius]
 * to [outerRadius].
 */
private fun DrawScope.drawStaticRing(
    targetCanvas: Canvas? = null,
    scale: Float = 1f,
    center: Offset,
    innerRadius: Float,
    outerRadius: Float,
    barCount: Int,
    segmentsPerBar: Int,
    segmentHeightPx: Float,
    segmentGapPx: Float,
    color: Color
) {
    val ringThickness = outerRadius - innerRadius
    val segmentDepth = segmentHeightPx + segmentGapPx
    val effectiveSegments = min(
        segmentsPerBar,
        (ringThickness / segmentDepth).toInt().coerceAtLeast(1)
    )
    val barWidth = BarWidth.toPx()
    val cornerRadius = (barWidth / 2f).coerceAtLeast(1f)
    val availableLength = (ringThickness - segmentHeightPx).coerceAtLeast(0f)
    val spacing = if (effectiveSegments > 1) availableLength / (effectiveSegments - 1) else 0f

    for (i in 0 until barCount) {
        val angle = (i.toFloat() / barCount) * 2f * PI.toFloat() - (PI / 2f).toFloat()
        val angleDeg = Math.toDegrees(angle.toDouble()).toFloat()

        for (segment in 0 until effectiveSegments) {
            val radius = innerRadius + segmentHeightPx / 2f + segment * spacing
            val alpha = (segment + 1).toFloat() / effectiveSegments
            drawRadialSegment(
                targetCanvas = targetCanvas,
                scale = scale,
                center = center,
                radius = radius,
                angleDeg = angleDeg,
                width = barWidth,
                height = segmentHeightPx,
                cornerRadius = cornerRadius,
                color = color,
                alpha = alpha
            )
        }
    }
}

/**
 * Draws the middle bright ring.
 *
 * Each bar consists of a single segment centered on the ring's middle radius.
 * At zero energy the bar already spans the full Part 2 ring, so there is no
 * gap between Part 1 and Part 2. As energy increases the bar grows symmetrically
 * both inward and outward from the ring center and may overlap neighboring rings.
 */
private fun DrawScope.drawBrightEnergyRing(
    barHeights: List<Float>,
    center: Offset,
    innerRadius: Float,
    outerRadius: Float,
    color: Color
) {
    val barCount = barHeights.size
    val ringThickness = outerRadius - innerRadius
    val centerRadius = (innerRadius + outerRadius) / 2f
    val barWidth = BarWidth.toPx()
    val cornerRadius = (barWidth / 2f).coerceAtLeast(1f)
    val minHalfHeight = ringThickness / 2f
    val maxHalfHeight = (ringThickness / 2f) * Part2OverlapFactor

    for (i in 0 until barCount) {
        val magnitude = barHeights.getOrElse(i) { MinBarHeight }
        val angle = (i.toFloat() / barCount) * 2f * PI.toFloat() - (PI / 2f).toFloat()
        val angleDeg = Math.toDegrees(angle.toDouble()).toFloat()

        val halfHeight = minHalfHeight + magnitude * (maxHalfHeight - minHalfHeight)
        val height = halfHeight * 2f
        drawRadialSegment(
            center = center,
            radius = centerRadius,
            angleDeg = angleDeg,
            width = barWidth,
            height = height,
            cornerRadius = cornerRadius,
            color = color,
            alpha = 1f
        )
    }
}

/**
 * Draws the outer animated ring.
 *
 * The inner segment of every column is always bright. Additional segments light
 * up outward when the corresponding frequency magnitude crosses their threshold.
 * Segments are distributed evenly so the ring fully spans from [innerRadius]
 * to [outerRadius].
 */
private fun DrawScope.drawAnimatedRing(
    barHeights: List<Float>,
    targetCanvas: Canvas? = null,
    scale: Float = 1f,
    center: Offset,
    innerRadius: Float,
    outerRadius: Float,
    segmentsPerBar: Int,
    segmentHeightPx: Float,
    segmentGapPx: Float,
    color: Color
) {
    val barCount = barHeights.size
    val ringThickness = outerRadius - innerRadius
    val segmentDepth = segmentHeightPx + segmentGapPx
    val effectiveSegments = min(
        segmentsPerBar,
        (ringThickness / segmentDepth).toInt().coerceAtLeast(1)
    )
    val barWidth = BarWidth.toPx()
    val cornerRadius = (barWidth / 2f).coerceAtLeast(1f)
    val availableLength = (ringThickness - segmentHeightPx).coerceAtLeast(0f)
    val spacing = if (effectiveSegments > 1) availableLength / (effectiveSegments - 1) else 0f

    for (i in 0 until barCount) {
        val magnitude = barHeights.getOrElse(i) { MinBarHeight }
        val angle = (i.toFloat() / barCount) * 2f * PI.toFloat() - (PI / 2f).toFloat()
        val angleDeg = Math.toDegrees(angle.toDouble()).toFloat()

        for (segment in 0 until effectiveSegments) {
            val alpha = when (segment) {
                0 -> (FirstSegmentBrightness + magnitude * 0.05f).coerceIn(0f, 1f)
                else -> {
                    val threshold = segment.toFloat() / effectiveSegments
                    if (magnitude <= threshold) continue
                    OuterSegmentMaxAlpha
                }
            }

            val radius = innerRadius + segmentHeightPx / 2f + segment * spacing
            drawRadialSegment(
                targetCanvas = targetCanvas,
                scale = scale,
                center = center,
                radius = radius,
                angleDeg = angleDeg,
                width = barWidth,
                height = segmentHeightPx,
                cornerRadius = cornerRadius,
                color = color,
                alpha = alpha
            )
        }
    }
}

/**
 * Draws a single rounded radial segment. When [targetCanvas] is provided,
 * the segment is drawn on that canvas using the given [scale] instead of
 * the current [DrawScope]. This is used to render the glow layer at a lower
 * resolution before applying a single blur pass.
 */
private fun DrawScope.drawRadialSegment(
    targetCanvas: Canvas? = null,
    scale: Float = 1f,
    center: Offset,
    radius: Float,
    angleDeg: Float,
    width: Float,
    height: Float,
    cornerRadius: Float,
    color: Color,
    alpha: Float
) {
    if (alpha <= 0.01f || width <= 0f || height <= 0f) return

    val scaledCenter = center * scale
    val scaledRadius = radius * scale
    val scaledWidth = width * scale
    val scaledHeight = height * scale
    val scaledCornerRadius = cornerRadius * scale

    if (targetCanvas != null) {
        drawRadialSegmentOnCanvas(
            canvas = targetCanvas,
            center = scaledCenter,
            radius = scaledRadius,
            angleDeg = angleDeg,
            width = scaledWidth,
            height = scaledHeight,
            cornerRadius = scaledCornerRadius,
            color = color,
            alpha = alpha
        )
        return
    }

    val topLeft = Offset(center.x - width / 2f, center.y - radius - height / 2f)

    rotate(degrees = angleDeg, pivot = center) {
        drawRoundRect(
            color = color.copy(alpha = alpha),
            topLeft = topLeft,
            size = Size(width, height),
            cornerRadius = CornerRadius(cornerRadius, cornerRadius)
        )
    }
}

/**
 * Draws a scaled radial segment onto the offscreen [canvas] used for the glow
 * layer. A [BlurMaskFilter] is applied to the paint so each segment produces a
 * soft halo. Rendering at [GlowBitmapScale] resolution keeps the blur cost
 * much lower than drawing full-size on the main canvas.
 */
private fun drawRadialSegmentOnCanvas(
    canvas: Canvas,
    center: Offset,
    radius: Float,
    angleDeg: Float,
    width: Float,
    height: Float,
    cornerRadius: Float,
    color: Color,
    alpha: Float
) {
    if (alpha <= GlowAlphaThreshold) return

    val glowWidth = width * GlowSizeMultiplier
    val glowHeight = height * GlowSizeMultiplier
    val glowCornerRadius = cornerRadius * GlowSizeMultiplier
    val topLeft = Offset(center.x - glowWidth / 2f, center.y - radius - glowHeight / 2f)

    val paint = Paint().apply {
        isAntiAlias = true
        this.color = color.toArgb()
        this.alpha = (alpha * 255 * GlowAlpha).toInt().coerceIn(0, 255)
        maskFilter = BlurMaskFilter(GlowBlurRadiusPx, BlurMaskFilter.Blur.NORMAL)
    }
    val rect = RectF(
        topLeft.x,
        topLeft.y,
        topLeft.x + glowWidth,
        topLeft.y + glowHeight
    )

    canvas.withRotation(angleDeg, center.x, center.y) {
        drawRoundRect(rect, glowCornerRadius, glowCornerRadius, paint)
    }
}

/**
 * Linearly interpolates between two colors in RGBA space.
 */
private fun lerpColor(start: Color, end: Color, fraction: Float): Color {
    val t = fraction.coerceIn(0f, 1f)
    return Color(
        red = start.red + (end.red - start.red) * t,
        green = start.green + (end.green - start.green) * t,
        blue = start.blue + (end.blue - start.blue) * t,
        alpha = start.alpha + (end.alpha - start.alpha) * t
    )
}

/**
 * Preview of the radial stacked-bar visualizer using simulated bar heights.
 */
@Preview(device = "id:pixel_5", name = "Visualizer")
@Composable
private fun RadialBarVisualizerPreview() {
    val barCount = DefaultBarCount
    val barHeights = remember {
        List(barCount) { index ->
            val wave = (sin(index * 0.45f) + 1f) / 2f
            MinBarHeight + wave * 0.85f
        }
    }

    SynthMusicTheme(darkTheme = true) {
        RadialBarVisualizerCanvas(
            barHeights = barHeights,
            barColors = listOf(Color(0xFFFF9A00)),
            segmentsPerBar = DefaultSegmentsPerBar,
            modifier = Modifier.size(260.dp)
        )
    }
}