package com.example.pathsense.vision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import com.example.pathsense.model.AppLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class NoteFitnessRating(val label: String) {
    INTACT("INTACT"),
    MINOR_WEAR("MINOR WEAR"),
    TAPED_OR_DAMAGED("TAPED / DAMAGED"),
    UNFIT("UNFIT / SEVERELY DAMAGED"),
    UNREADABLE("UNREADABLE FRAME")
}

data class ConditionDefect(
    val type: String,         // TAPE, TEAR_OR_CORNER, PINHOLE, CREASE, STAIN_OR_INK, FADING
    val severity: String,     // LOW, MEDIUM, HIGH
    val confidencePct: Int,
    val region: String,       // e.g., "top-right", "center", "mid-left"
    val detail: String,
    val box: RectF            // normalized 0..1 coordinates inside framed note
)

data class FrameQualityMetrics(
    val meanBrightness: Float,
    val shadowRatio: Float,
    val glareRatio: Float,
    val sharpnessScore: Float,
    val framedRect: RectF,
    val warnings: List<String>
)

data class DenominationCandidate(
    val denominationInr: Int,
    val scorePct: Int
)

data class NoteInspectionReport(
    val isCurrencyCandidate: Boolean,
    val denominationInr: Int,
    val confidencePct: Int,
    val topCandidates: List<DenominationCandidate>,
    val fitnessRating: NoteFitnessRating,
    val wearScore: Int,                    // 0 = pristine, 100 = severely worn/damaged
    val tapeDetected: Boolean,
    val tearDetected: Boolean,
    val creaseDetected: Boolean,
    val stainOrInkDetected: Boolean,
    val pinholeDetected: Boolean,
    val defects: List<ConditionDefect>,
    val quality: FrameQualityMetrics,
    val engineLabel: String,
    val spokenSummary: String,
    val transliteratedSummary: String,
    val formattedReport: String
)

/**
 * Heavy multi-stage, 100% offline currency inspection & physical condition audit pipeline.
 * Runs pure Kotlin/Android pixel analytics on Dispatchers.Default with zero network required.
 *
 * Stages:
 *  A. Quality, framing & glare/shadow compensation
 *  B. Deterministic INR template matching (₹10–₹2000 HSV chroma + aspect + texture)
 *  C. Physical condition & defect audit (taping/adhesive sheen, tears/missing corners,
 *     pinholes, creases/folds, stains/ink marks, fading/wear score, bounding regions)
 */
object OfflineNoteAuditPipeline {

    private data class InrTemplate(
        val denom: Int,
        val label: String,
        val hueDeg: Float,
        val hueTolDeg: Float,
        val satMin: Float,
        val satMax: Float,
        val valMin: Float,
        val aspect: Float
    )

    // Reference profiles for Mahatma Gandhi New Series INR banknotes.
    private val INR_TEMPLATES = listOf(
        InrTemplate(10, "₹10 (Chocolate brown)", 24f, 18f, 0.16f, 0.65f, 0.25f, 1.95f),
        InrTemplate(20, "₹20 (Greenish yellow)", 66f, 19f, 0.16f, 0.68f, 0.35f, 2.05f),
        InrTemplate(50, "₹50 (Fluorescent blue)", 190f, 24f, 0.16f, 0.72f, 0.35f, 2.05f),
        InrTemplate(100, "₹100 (Lavender)", 268f, 28f, 0.08f, 0.45f, 0.38f, 2.15f),
        InrTemplate(200, "₹200 (Bright orange-yellow)", 41f, 15f, 0.26f, 0.80f, 0.40f, 2.21f),
        InrTemplate(500, "₹500 (Stone grey)", 75f, 180f, 0.03f, 0.21f, 0.30f, 2.27f),
        InrTemplate(2000, "₹2000 (Magenta)", 324f, 24f, 0.18f, 0.75f, 0.35f, 2.52f)
    )

    suspend fun inspectBitmap(
        bitmap: Bitmap,
        language: AppLanguage,
        enhancedPackInstalled: Boolean = false
    ): NoteInspectionReport = withContext(Dispatchers.Default) {
        val targetW = min(bitmap.width, 384).coerceAtLeast(32)
        val scale = targetW.toFloat() / bitmap.width.coerceAtLeast(1).toFloat()
        val targetH = (bitmap.height * scale).toInt().coerceAtLeast(32)
        val scaled = if (targetW != bitmap.width || targetH != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }

        val pixels = IntArray(targetW * targetH)
        scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        if (scaled !== bitmap) scaled.recycle()

        // Stage A: Exposure, blur, glare & framing
        val quality = analyzeFrameQuality(pixels, targetW, targetH)
        val fx0 = (quality.framedRect.left * targetW).toInt().coerceIn(0, targetW - 1)
        val fy0 = (quality.framedRect.top * targetH).toInt().coerceIn(0, targetH - 1)
        val fx1 = (quality.framedRect.right * targetW).toInt().coerceIn(fx0 + 1, targetW)
        val fy1 = (quality.framedRect.bottom * targetH).toInt().coerceIn(fy0 + 1, targetH)
        val cropW = (fx1 - fx0).coerceAtLeast(16)
        val cropH = (fy1 - fy0).coerceAtLeast(16)

        // Contrast/gamma normalized working buffers for framed note region
        val cropLum = FloatArray(cropW * cropH)
        val cropHue = FloatArray(cropW * cropH)
        val cropSat = FloatArray(cropW * cropH)
        val hsvTmp = FloatArray(3)
        var minLum = 255f
        var maxLum = 0f

        for (y in 0 until cropH) {
            val srcRow = (fy0 + y) * targetW + fx0
            val dstRow = y * cropW
            for (x in 0 until cropW) {
                val c = pixels[srcRow + x]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = 0.299f * r + 0.587f * g + 0.114f * b
                cropLum[dstRow + x] = lum
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                Color.RGBToHSV(r, g, b, hsvTmp)
                cropHue[dstRow + x] = hsvTmp[0]
                cropSat[dstRow + x] = hsvTmp[1]
            }
        }
        // Adaptive stretch for uneven shadows/glare
        val lumSpan = (maxLum - minLum).coerceAtLeast(1f)
        for (i in cropLum.indices) {
            cropLum[i] = ((cropLum[i] - minLum) / lumSpan).coerceIn(0f, 1f)
        }

        // Stage B: Offline INR denomination matching
        val aspect = max(cropW, cropH).toFloat() / min(cropW, cropH).coerceAtLeast(1).toFloat()
        val (candidates, isCurrency, bestDenom, bestScore) = matchDenomination(
            cropHue, cropSat, cropLum, aspect, quality
        )

        // Stage C: Physical condition & defect audit
        val defects = auditConditionDefects(cropLum, cropHue, cropSat, cropW, cropH, pixels, targetW, targetH, fx0, fy0)
        val tapeDetected = defects.any { it.type == "TAPE_OR_ADHESIVE" }
        val tearDetected = defects.any { it.type == "TEAR_OR_MISSING_CORNER" }
        val creaseDetected = defects.any { it.type == "CREASE_OR_FOLD" }
        val stainOrInkDetected = defects.any { it.type == "STAIN_OR_INK" }
        val pinholeDetected = defects.any { it.type == "PINHOLE" }

        val wearScore = computeWearScore(defects, cropSat, bestDenom)
        val fitness = when {
            quality.meanBrightness < 32f || quality.sharpnessScore < 10f -> NoteFitnessRating.UNREADABLE
            wearScore >= 68 || (tearDetected && tapeDetected) -> NoteFitnessRating.UNFIT
            tapeDetected || tearDetected || defects.any { it.severity == "HIGH" } -> NoteFitnessRating.TAPED_OR_DAMAGED
            wearScore >= 28 || defects.isNotEmpty() -> NoteFitnessRating.MINOR_WEAR
            else -> NoteFitnessRating.INTACT
        }

        val engineLabel = if (enhancedPackInstalled) "OFFLINE PACK + AUDIT" else "OFFLINE AUDIT"
        val (spoken, translit) = buildSpokenSummary(
            isCurrency, bestDenom, bestScore, fitness, tapeDetected, tearDetected, quality, language
        )
        val formatted = buildFormattedReport(
            isCurrency, bestDenom, bestScore, candidates, fitness, wearScore, defects, quality, engineLabel
        )

        NoteInspectionReport(
            isCurrencyCandidate = isCurrency,
            denominationInr = if (isCurrency) bestDenom else 0,
            confidencePct = bestScore,
            topCandidates = candidates,
            fitnessRating = fitness,
            wearScore = wearScore,
            tapeDetected = tapeDetected,
            tearDetected = tearDetected,
            creaseDetected = creaseDetected,
            stainOrInkDetected = stainOrInkDetected,
            pinholeDetected = pinholeDetected,
            defects = defects,
            quality = quality,
            engineLabel = engineLabel,
            spokenSummary = spoken,
            transliteratedSummary = translit,
            formattedReport = formatted
        )
    }

    private fun analyzeFrameQuality(pixels: IntArray, w: Int, h: Int): FrameQualityMetrics {
        var lumSum = 0.0
        var shadowCount = 0
        var glareCount = 0
        var edgeSum = 0.0
        var edgeSqSum = 0.0
        var edgeSamples = 0
        val rowEnergy = FloatArray(h)
        val colEnergy = FloatArray(w)

        val lum = FloatArray(w * h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val y = 0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
            lum[i] = y
            lumSum += y
            if (y < 28f) shadowCount++
            if (y > 245f) glareCount++
        }

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x
                val lap = 4f * lum[idx] - lum[idx - 1] - lum[idx + 1] - lum[idx - w] - lum[idx + w]
                val absLap = abs(lap)
                edgeSum += absLap
                edgeSqSum += absLap * absLap
                edgeSamples++
                rowEnergy[y] += absLap
                colEnergy[x] += absLap
            }
        }

        val total = pixels.size.coerceAtLeast(1).toFloat()
        val meanBrightness = (lumSum / total).toFloat()
        val shadowRatio = shadowCount / total
        val glareRatio = glareCount / total
        val meanEdge = if (edgeSamples > 0) edgeSum / edgeSamples else 0.0
        val sharpness = if (edgeSamples > 0) {
            sqrt(((edgeSqSum / edgeSamples) - meanEdge * meanEdge).coerceAtLeast(0.0)).toFloat()
        } else 0f

        // Estimate framed note region using high-energy bounding percentiles
        val rowThreshold = (rowEnergy.maxOrNull() ?: 1f) * 0.28f
        val colThreshold = (colEnergy.maxOrNull() ?: 1f) * 0.28f
        var top = 0
        while (top < h - 1 && rowEnergy[top] < rowThreshold) top++
        var bottom = h - 1
        while (bottom > top + 1 && rowEnergy[bottom] < rowThreshold) bottom--
        var left = 0
        while (left < w - 1 && colEnergy[left] < colThreshold) left++
        var right = w - 1
        while (right > left + 1 && colEnergy[right] < colThreshold) right--

        val framedRect = if ((right - left) > w * 0.28f && (bottom - top) > h * 0.20f) {
            RectF(
                left.toFloat() / w,
                top.toFloat() / h,
                right.toFloat() / w,
                bottom.toFloat() / h
            )
        } else {
            RectF(0.04f, 0.04f, 0.96f, 0.96f)
        }

        val warnings = mutableListOf<String>()
        if (meanBrightness < 45f || shadowRatio > 0.35f) {
            warnings.add("Low light / heavy shadows detected — turn on flashlight for better accuracy.")
        } else if (meanBrightness > 218f) {
            warnings.add("Frame overexposed — move slightly away from direct lamp or sunlight.")
        }
        if (glareRatio > 0.12f) {
            warnings.add(String.format(Locale.US, "Surface glare %.0f%% — tilt note slightly to reduce reflection.", glareRatio * 100f))
        }
        if (sharpness < 14f) {
            warnings.add("Motion blur / soft focus detected — hold steady closer to the note.")
        }
        return FrameQualityMetrics(meanBrightness, shadowRatio, glareRatio, sharpness, framedRect, warnings)
    }

    private data class MatchOutput(
        val candidates: List<DenominationCandidate>,
        val isCurrency: Boolean,
        val bestDenom: Int,
        val bestScore: Int
    )

    private fun matchDenomination(
        hue: FloatArray,
        sat: FloatArray,
        lum: FloatArray,
        aspect: Float,
        quality: FrameQualityMetrics
    ): MatchOutput {
        if (quality.meanBrightness < 30f || quality.sharpnessScore < 9f) {
            return MatchOutput(emptyList(), false, 0, 0)
        }

        var sinSum = 0.0
        var cosSum = 0.0
        var satSum = 0.0
        var lumSum = 0.0
        var validWeight = 0.0
        for (i in hue.indices) {
            if (lum[i] in 0.10f..0.95f) {
                val w = if (sat[i] > 0.10f) sat[i].toDouble() else 0.15
                val rad = Math.toRadians(hue[i].toDouble())
                sinSum += kotlin.math.sin(rad) * w
                cosSum += kotlin.math.cos(rad) * w
                satSum += sat[i]
                lumSum += lum[i]
                validWeight += w
            }
        }
        val avgHue = ((Math.toDegrees(kotlin.math.atan2(sinSum, cosSum)) + 360.0) % 360.0).toFloat()
        val avgSat = (satSum / hue.size.coerceAtLeast(1)).toFloat()
        val avgLum = (lumSum / lum.size.coerceAtLeast(1)).toFloat()

        val scored = INR_TEMPLATES.map { t ->
            val rawHueDiff = abs(avgHue - t.hueDeg)
            val hueDiff = min(rawHueDiff, 360f - rawHueDiff)
            val hueScore = if (t.denom == 500) {
                // Stone grey ₹500 relies on low saturation rather than hue angle.
                if (avgSat <= 0.22f) 1.0f else (1f - (avgSat - 0.22f) * 2.5f).coerceIn(0f, 1f)
            } else {
                (1f - (hueDiff / (t.hueTolDeg * 2.1f))).coerceIn(0f, 1f)
            }
            val satScore = when {
                avgSat in t.satMin..t.satMax -> 1.0f
                avgSat < t.satMin -> (1f - (t.satMin - avgSat) * 2.8f).coerceIn(0f, 1f)
                else -> (1f - (avgSat - t.satMax) * 2.4f).coerceIn(0f, 1f)
            }
            val valScore = if (avgLum >= t.valMin) 1.0f else (avgLum / t.valMin).coerceIn(0f, 1f)
            val aspectDiff = abs(aspect - t.aspect)
            val aspectScore = (1f - (aspectDiff / 1.4f)).coerceIn(0.2f, 1f)

            val total = (hueScore * 0.46f + satScore * 0.28f + aspectScore * 0.16f + valScore * 0.10f)
            val pct = (total * 100f).toInt().coerceIn(0, 96)
            DenominationCandidate(t.denom, pct)
        }.sortedByDescending { it.scorePct }

        val best = scored.first()
        val isCurrency = best.scorePct >= 52 && quality.sharpnessScore >= 11f
        return MatchOutput(scored.take(3), isCurrency, best.denominationInr, best.scorePct)
    }

    private fun auditConditionDefects(
        lum: FloatArray,
        hue: FloatArray,
        sat: FloatArray,
        w: Int,
        h: Int,
        fullPixels: IntArray,
        fullW: Int,
        fullH: Int,
        fx0: Int,
        fy0: Int
    ): List<ConditionDefect> {
        val defects = mutableListOf<ConditionDefect>()
        val regions = arrayOf(
            arrayOf("top-left", "top-center", "top-right"),
            arrayOf("mid-left", "center", "mid-right"),
            arrayOf("bottom-left", "bottom-center", "bottom-right")
        )

        // Compute note-wide baseline statistics
        val globalLumMean = lum.average().toFloat()
        val globalSatMean = sat.average().toFloat()
        var globalHueSin = 0.0
        var globalHueCos = 0.0
        for (hv in hue) {
            val r = Math.toRadians(hv.toDouble())
            globalHueSin += kotlin.math.sin(r)
            globalHueCos += kotlin.math.cos(r)
        }
        val globalHue = ((Math.toDegrees(kotlin.math.atan2(globalHueSin, globalHueCos)) + 360.0) % 360.0).toFloat()

        // 3x3 localized inspection grid for tape sheen, stains/ink, pinholes & folds
        for (gy in 0 until 3) {
            for (gx in 0 until 3) {
                val x0 = (gx * w) / 3
                val x1 = ((gx + 1) * w) / 3
                val y0 = (gy * h) / 3
                val y1 = ((gy + 1) * h) / 3
                val box = RectF(x0.toFloat() / w, y0.toFloat() / h, x1.toFloat() / w, y1.toFloat() / h)

                var lSum = 0.0
                var sSum = 0.0
                var glarePx = 0
                var darkInkPx = 0
                var stainPx = 0
                var ridgeCount = 0
                var count = 0
                var lSq = 0.0

                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val idx = y * w + x
                        val l = lum[idx]
                        val s = sat[idx]
                        lSum += l
                        lSq += l * l
                        sSum += s
                        count++

                        // Specular low-chroma patch typical of cello-tape / glossy adhesive
                        if (l > (globalLumMean + 0.24f) && s < (globalSatMean * 0.62f)) glarePx++
                        // Very dark localized marks typical of pen/marker ink
                        if (l < (globalLumMean - 0.34f)) darkInkPx++
                        // Strong hue shift patch typical of oil/tea/water/ink stain
                        val rawHd = abs(hue[idx] - globalHue)
                        val hd = min(rawHd, 360f - rawHd)
                        if (hd > 52f && s > 0.24f && abs(l - globalLumMean) > 0.08f) stainPx++

                        // Linear edge ridge metric for creases/folds
                        if (x in 1 until w - 1 && y in 1 until h - 1) {
                            val gxDiff = abs(lum[idx + 1] - lum[idx - 1])
                            val gyDiff = abs(lum[idx + w] - lum[idx - w])
                            if (gxDiff > 0.22f || gyDiff > 0.22f) ridgeCount++
                        }
                    }
                }
                if (count == 0) continue
                val regMeanL = (lSum / count).toFloat()
                val regStdL = sqrt(((lSq / count) - regMeanL * regMeanL).coerceAtLeast(0.0)).toFloat()
                val glareFrac = glarePx.toFloat() / count
                val inkFrac = darkInkPx.toFloat() / count
                val stainFrac = stainPx.toFloat() / count
                val ridgeFrac = ridgeCount.toFloat() / count
                val regionName = regions[gy][gx]

                if (glareFrac > 0.14f && regStdL < 0.24f) {
                    defects.add(
                        ConditionDefect(
                            type = "TAPE_OR_ADHESIVE",
                            severity = if (glareFrac > 0.28f) "HIGH" else "MEDIUM",
                            confidencePct = (55 + (glareFrac * 110f).toInt()).coerceIn(55, 92),
                            region = regionName,
                            detail = "Glossy low-chroma sheen patch (possible cello-tape / adhesive repair).",
                            box = box
                        )
                    )
                }

                if (inkFrac > 0.08f || stainFrac > 0.16f) {
                    defects.add(
                        ConditionDefect(
                            type = "STAIN_OR_INK",
                            severity = if (inkFrac > 0.18f || stainFrac > 0.28f) "HIGH" else "MEDIUM",
                            confidencePct = (52 + (max(inkFrac, stainFrac) * 120f).toInt()).coerceIn(52, 90),
                            region = regionName,
                            detail = if (inkFrac > stainFrac) "Dark ink / pen mark cluster detected." else "Discolored stain or pigment blotch detected.",
                            box = box
                        )
                    )
                }

                if (ridgeFrac > 0.26f && (gx == 1 || gy == 1)) {
                    defects.add(
                        ConditionDefect(
                            type = "CREASE_OR_FOLD",
                            severity = if (ridgeFrac > 0.38f) "HIGH" else "MEDIUM",
                            confidencePct = (50 + (ridgeFrac * 95f).toInt()).coerceIn(50, 88),
                            region = regionName,
                            detail = "Heavy crease / fold line ridge density across $regionName.",
                            box = box
                        )
                    )
                }
            }
        }

        // Corner tear / missing corner check against center baseline
        val cornerSize = (min(w, h) / 7).coerceAtLeast(6)
        val corners = listOf(
            "top-left" to RectF(0f, 0f, cornerSize.toFloat() / w, cornerSize.toFloat() / h),
            "top-right" to RectF((w - cornerSize).toFloat() / w, 0f, 1f, cornerSize.toFloat() / h),
            "bottom-left" to RectF(0f, (h - cornerSize).toFloat() / h, cornerSize.toFloat() / w, 1f),
            "bottom-right" to RectF((w - cornerSize).toFloat() / w, (h - cornerSize).toFloat() / h, 1f, 1f)
        )
        val sampleBg = fullPixels[min(fullH - 1, max(0, fy0)) * fullW + min(fullW - 1, max(0, fx0))]
        val bgLum = (0.299f * Color.red(sampleBg) + 0.587f * Color.green(sampleBg) + 0.114f * Color.blue(sampleBg)) / 255f
        for ((name, rect) in corners) {
            val cx0 = (rect.left * w).toInt().coerceIn(0, w - 1)
            val cy0 = (rect.top * h).toInt().coerceIn(0, h - 1)
            val cx1 = (rect.right * w).toInt().coerceIn(cx0 + 1, w)
            val cy1 = (rect.bottom * h).toInt().coerceIn(cy0 + 1, h)
            var outlier = 0
            var total = 0
            for (y in cy0 until cy1) {
                for (x in cx0 until cx1) {
                    val l = lum[y * w + x]
                    if (abs(l - globalLumMean) > 0.36f || (abs(l - bgLum) < 0.06f && abs(globalLumMean - bgLum) > 0.25f)) {
                        outlier++
                    }
                    total++
                }
            }
            val ratio = outlier.toFloat() / total.coerceAtLeast(1)
            if (ratio > 0.38f) {
                defects.add(
                    ConditionDefect(
                        type = "TEAR_OR_MISSING_CORNER",
                        severity = if (ratio > 0.62f) "HIGH" else "MEDIUM",
                        confidencePct = (55 + (ratio * 55f).toInt()).coerceIn(55, 91),
                        region = name,
                        detail = "Corner notch / abrupt brightness discontinuity (possible tear or missing corner).",
                        box = rect
                    )
                )
            }
        }

        // Pinhole heuristic: tiny extreme isolated brightness spots vs immediate 4-neighbors
        var pinholes = 0
        var lastPinholeX = 0
        var lastPinholeY = 0
        for (y in 2 until h - 2 step 2) {
            for (x in 2 until w - 2 step 2) {
                val idx = y * w + x
                val c = lum[idx]
                val avgN = (lum[idx - 2] + lum[idx + 2] + lum[idx - 2 * w] + lum[idx + 2 * w]) * 0.25f
                if (abs(c - avgN) > 0.56f) {
                    pinholes++
                    lastPinholeX = x
                    lastPinholeY = y
                }
            }
        }
        if (pinholes in 3..45) {
            defects.add(
                ConditionDefect(
                    type = "PINHOLE",
                    severity = if (pinholes > 16) "MEDIUM" else "LOW",
                    confidencePct = 58,
                    region = "body",
                    detail = "Detected $pinholes isolated high-contrast micro-puncture candidates (possible pinholes/staple holes).",
                    box = RectF(
                        ((lastPinholeX - 6).coerceAtLeast(0)).toFloat() / w,
                        ((lastPinholeY - 6).coerceAtLeast(0)).toFloat() / h,
                        ((lastPinholeX + 6).coerceAtMost(w)).toFloat() / w,
                        ((lastPinholeY + 6).coerceAtMost(h)).toFloat() / h
                    )
                )
            )
        }

        return defects
    }

    private fun computeWearScore(
        defects: List<ConditionDefect>,
        sat: FloatArray,
        bestDenom: Int
    ): Int {
        var score = 0
        for (d in defects) {
            val weight = when (d.type) {
                "TAPE_OR_ADHESIVE" -> 22
                "TEAR_OR_MISSING_CORNER" -> 26
                "STAIN_OR_INK" -> 12
                "CREASE_OR_FOLD" -> 10
                "PINHOLE" -> 8
                else -> 6
            }
            val mult = when (d.severity) {
                "HIGH" -> 1.35f
                "MEDIUM" -> 1.0f
                else -> 0.65f
            }
            score += (weight * mult).toInt()
        }
        // Fading penalty relative to expected vividness for colored notes
        if (bestDenom != 500) {
            val avgSat = sat.average().toFloat()
            if (avgSat < 0.14f) score += 16
        }
        return score.coerceIn(0, 100)
    }

    private fun buildSpokenSummary(
        isCurrency: Boolean,
        denom: Int,
        confPct: Int,
        fitness: NoteFitnessRating,
        tape: Boolean,
        tear: Boolean,
        quality: FrameQualityMetrics,
        language: AppLanguage
    ): Pair<String, String> {
        if (fitness == NoteFitnessRating.UNREADABLE || (!isCurrency && quality.warnings.isNotEmpty())) {
            return when (language) {
                AppLanguage.HINDI ->
                    "नोट साफ नहीं दिख रहा। अच्छी रोशनी में कैमरा स्थिर रखकर दोबारा जांचें।" to
                        "Note saaf nahi dikh raha. Acchi roshni mein camera sthir rakhkar dobara jaanchein."
                AppLanguage.PUNJABI ->
                    "ਨੋਟ ਸਾਫ਼ ਨਹੀਂ ਦਿੱਸ ਰਿਹਾ। ਚੰਗੀ ਰੋਸ਼ਨੀ ਵਿੱਚ ਕੈਮਰਾ ਟਿਕਾ ਕੇ ਮੁੜ ਜਾਂਚੋ।" to
                        "Note saaf nahi diss reha. Changi roshni vich camera tika ke mud jaancho."
                AppLanguage.ENGLISH ->
                    "Image too dark, blurry, or unclear for a reliable note audit. Hold steady in better light." to
                        "Image too dark, blurry, or unclear for a reliable note audit. Hold steady in better light."
            }
        }
        if (!isCurrency) {
            return when (language) {
                AppLanguage.HINDI ->
                    "कोई भारतीय नोट स्पष्ट रूप से नहीं मिला। ऑनलाइन Gemini से पूरा दृश्य जांचें।" to
                        "Koi Bharatiya note spasht roop se nahi mila. Online Gemini se poora drishya jaanchein."
                AppLanguage.PUNJABI ->
                    "ਕੋਈ ਭਾਰਤੀ ਨੋਟ ਸਾਫ਼ ਨਹੀਂ ਮਿਲਿਆ। ਆਨਲਾਈਨ Gemini ਨਾਲ ਪੂਰਾ ਦ੍ਰਿਸ਼ ਜਾਂਚੋ।" to
                        "Koi Bharati note saaf nahi milya. Online Gemini naal poora drishya jaancho."
                AppLanguage.ENGLISH ->
                    "No Indian currency note confidently detected offline. Use online Gemini for full scene guidance." to
                        "No Indian currency note confidently detected offline. Use online Gemini for full scene guidance."
            }
        }
        val condEn = when {
            tape && tear -> "taped and torn damage detected"
            tape -> "possible tape or adhesive patch detected"
            tear -> "possible tear or missing corner detected"
            else -> fitness.label.lowercase(Locale.US)
        }
        val condHi = when {
            tape && tear -> "टेप और फटा हिस्सा मिला"
            tape -> "टेप या चिपकाने का निशान मिला"
            tear -> "फटा किनारा या नुकसान मिला"
            else -> "हालत ${fitness.label}"
        }
        val condPa = when {
            tape && tear -> "ਟੇਪ ਅਤੇ ਫਟਿਆ ਹਿੱਸਾ ਮਿਲਿਆ"
            tape -> "ਟੇਪ ਜਾਂ ਚਿਪਕਾਉਣ ਦਾ ਨਿਸ਼ਾਨ ਮਿਲਿਆ"
            tear -> "ਫਟਿਆ ਕੋਨਾ ਜਾਂ ਨੁਕਸਾਨ ਮਿਲਿਆ"
            else -> "ਹਾਲਤ ${fitness.label}"
        }
        return when (language) {
            AppLanguage.HINDI ->
                "ऑफ़लाइन अनुमान: $denom रुपये का नोट ($confPct% भरोसा), $condHi।" to
                    "Offline anuman: $denom rupaye ka note ($confPct% bharosa)."
            AppLanguage.PUNJABI ->
                "ਆਫ਼ਲਾਈਨ ਅੰਦਾਜ਼ਾ: $denom ਰੁਪਏ ਦਾ ਨੋਟ ($confPct% ਭਰੋਸਾ), $condPa।" to
                    "Offline andaza: $denom rupaye da note ($confPct% bharosa)."
            AppLanguage.ENGLISH ->
                "Offline audit: ₹$denom note candidate ($confPct% match), $condEn." to
                    "Offline audit: ₹$denom note candidate ($confPct% match), $condEn."
        }
    }

    private fun buildFormattedReport(
        isCurrency: Boolean,
        denom: Int,
        score: Int,
        candidates: List<DenominationCandidate>,
        fitness: NoteFitnessRating,
        wearScore: Int,
        defects: List<ConditionDefect>,
        quality: FrameQualityMetrics,
        engineLabel: String
    ): String = buildString {
        appendLine("══ OFFLINE CURRENCY & CONDITION REPORT ══")
        appendLine("Engine: $engineLabel")
        appendLine("Denomination: ${if (isCurrency) "₹$denom ($score% match)" else "Uncertain / Non-currency"}")
        if (candidates.isNotEmpty()) {
            appendLine("Top Candidates: " + candidates.joinToString(", ") { "₹${it.denominationInr} (${it.scorePct}%)" })
        }
        appendLine("Fitness Rating: ${fitness.label}  |  Wear Score: $wearScore/100")
        appendLine()
        appendLine("• Quality & Framing:")
        appendLine(
            String.format(
                Locale.US,
                "  Brightness %.0f/255 | Shadows %.0f%% | Glare %.0f%% | Sharpness %.1f",
                quality.meanBrightness, quality.shadowRatio * 100f, quality.glareRatio * 100f, quality.sharpnessScore
            )
        )
        quality.warnings.forEach { appendLine("  ⚠ $it") }
        appendLine()
        appendLine("• Physical Defects (${defects.size}):")
        if (defects.isEmpty()) {
            appendLine("  None strongly detected (clean surface & intact corners).")
        } else {
            defects.forEach { d ->
                appendLine("  - [${d.severity}] ${d.type.replace('_', ' ')} @ ${d.region} (${d.confidencePct}%)")
                appendLine("    ${d.detail}")
                appendLine(
                    String.format(
                        Locale.US,
                        "    Box: [%.2f, %.2f, %.2f, %.2f]",
                        d.box.left, d.box.top, d.box.right, d.box.bottom
                    )
                )
            }
        }
        appendLine()
        append("Note: Deterministic offline heuristic audit — verify high-value notes in good light or with online Gemini.")
    }
}
