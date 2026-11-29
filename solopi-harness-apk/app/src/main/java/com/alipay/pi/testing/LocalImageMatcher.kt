package com.alipay.pi.testing

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Bounded, dependency-free template matching used instead of SoloPi's unpublished image patch. */
internal object LocalImageMatcher {
    private const val MAX_COARSE_EDGE = 160
    private const val MAX_COARSE_SAMPLES_PER_AXIS = 24
    private const val MAX_REFINE_SAMPLES_PER_AXIS = 48
    private const val MAX_REFINED_CANDIDATES = 16

    data class PixelImage(
        val width: Int,
        val height: Int,
        val argb: IntArray
    ) {
        init {
            require(width > 0 && height > 0) { "Image dimensions must be positive" }
            require(argb.size == width * height) { "Pixel buffer does not match image dimensions" }
        }

        operator fun get(x: Int, y: Int): Int = argb[y * width + x]
    }

    data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top

        init {
            require(left >= 0 && top >= 0 && right > left && bottom > top) {
                "Search region must be non-empty and positive"
            }
        }
    }

    data class Match(
        val region: Region,
        val similarity: Double,
        val evaluatedCandidates: Int
    )

    /** Foreground shape agreement for a proposed candidate; null means insufficient evidence. */
    internal fun foregroundOverlap(source: PixelImage, template: PixelImage, left: Int, top: Int,
                                   checkpoint: () -> Unit = {}): Double? {
        require(left >= 0 && top >= 0 && left.toLong() + template.width <= source.width &&
            top.toLong() + template.height <= source.height) { "Candidate exceeds source image" }
        val templateHistogram = IntArray(256)
        val sourceHistogram = IntArray(256)
        var count = 0
        for (y in 0 until template.height) {
            checkpoint()
            for (x in 0 until template.width) {
                val pixel = template[x, y]
                if ((pixel ushr 24) < 128) continue
                templateHistogram[luma(pixel)]++
                sourceHistogram[luma(source[left + x, top + y])]++
                count++
            }
        }
        if (count < 64) return null
        fun median(histogram: IntArray): Int {
            var seen = 0
            for (i in histogram.indices) { seen += histogram[i]; if (seen > count / 2) return i }
            return 255
        }
        val templateBackground = median(templateHistogram)
        val sourceBackground = median(sourceHistogram)
        var templateForeground = 0
        var sourceForeground = 0
        var intersection = 0
        for (y in 0 until template.height) {
            checkpoint()
            for (x in 0 until template.width) {
                val pixel = template[x, y]
                if ((pixel ushr 24) < 128) continue
                val a = kotlin.math.abs(luma(pixel) - templateBackground) > 40
                val b = kotlin.math.abs(luma(source[left + x, top + y]) - sourceBackground) > 40
                if (a) templateForeground++
                if (b) sourceForeground++
                if (a && b) intersection++
            }
        }
        if (templateForeground < 16 || templateForeground.toLong() * 100 > count.toLong() * 35) return null
        return 2.0 * intersection / (templateForeground + sourceForeground)
    }

    internal data class AlternativeResult(val found: Boolean, val evaluatedCandidates: Int)

    /** Use a wider band for ambiguity, relative to the accepted candidate's shape quality. */
    internal fun alternativeForegroundThreshold(primary: Double): Double {
        require(primary.isFinite() && primary in 0.90..1.0)
        return maxOf(0.85, primary - 0.04)
    }

    /** Bounded search for another candidate; an exhausted budget is treated as ambiguous. */
    internal fun hasForegroundAlternative(source: PixelImage, template: PixelImage, region: Region,
                                          accepted: Match, threshold: Double, minForeground: Double,
                                          checkpoint: () -> Unit = {}): AlternativeResult {
        val gap = 8
        val bands = java.util.ArrayDeque<Region>()
        fun split(domain: Region, x: Int, y: Int) {
            val minX = domain.left; val maxX = domain.right - template.width
            val minY = domain.top; val maxY = domain.bottom - template.height
            fun add(x1: Int, y1: Int, x2: Int, y2: Int) {
                if (x1 <= x2 && y1 <= y2)
                    bands.add(Region(x1, y1, x2 + template.width, y2 + template.height))
            }
            add(minX, minY, minOf(maxX, x - gap), maxY)
            add(maxOf(minX, x + gap), minY, maxX, maxY)
            val middleLeft = maxOf(minX, x - gap + 1)
            val middleRight = minOf(maxX, x + gap - 1)
            add(middleLeft, minY, middleRight, minOf(maxY, y - gap))
            add(middleLeft, maxOf(minY, y + gap), middleRight, maxY)
        }
        split(region, accepted.region.left, accepted.region.top)
        var evaluated = 0
        var searches = 0
        while (bands.isNotEmpty()) {
            checkpoint()
            if (++searches > 32) return AlternativeResult(true, evaluated)
            val band = bands.removeFirst()
            val candidate = find(source, template, band, checkpoint)
            evaluated += candidate.evaluatedCandidates
            if (candidate.similarity < threshold) continue
            val foreground = foregroundOverlap(source, template, candidate.region.left, candidate.region.top, checkpoint)
                ?: return AlternativeResult(true, evaluated)
            if (foreground >= minForeground) return AlternativeResult(true, evaluated)
            split(band, candidate.region.left, candidate.region.top)
        }
        return AlternativeResult(false, evaluated)
    }

    internal fun mappedTemplateSize(
        width: Int, height: Int, sourceWidth: Int, sourceHeight: Int,
        screenWidth: Int, screenHeight: Int, matchScale: Double, legacyCapture: Boolean
    ): Pair<Int, Int> {
        if (legacyCapture) {
            val legacyScale = screenWidth.toFloat() / sourceWidth.toFloat()
            val sourceScaledWidth = (width * legacyScale).toInt()
            val sourceScaledHeight = (height * legacyScale).toInt()
            if (sourceScaledWidth <= 0 || sourceScaledHeight <= 0) return 0 to 0
            return maxOf(1, (sourceScaledWidth * matchScale).roundToInt()) to
                maxOf(1, (sourceScaledHeight * matchScale).roundToInt())
        }
        val scaleX = screenWidth.toDouble() / sourceWidth * matchScale
        val scaleY = screenHeight.toDouble() / sourceHeight * matchScale
        return maxOf(1, (width * scaleX).roundToInt()) to maxOf(1, (height * scaleY).roundToInt())
    }

    fun find(
        source: PixelImage,
        template: PixelImage,
        searchRegion: Region = Region(0, 0, source.width, source.height),
        checkpoint: () -> Unit = {}
    ): Match {
        require(searchRegion.right <= source.width && searchRegion.bottom <= source.height) {
            "Search region exceeds source image"
        }
        require(template.width <= searchRegion.width && template.height <= searchRegion.height) {
            "Template is larger than the search region"
        }

        checkpoint()
        var best = findCoarse(source, template, searchRegion, checkpoint)
        if (best.similarity >= 0.999999) return best
        // Small foreground details can disappear in a full-screen coarse image,
        // and a high-scoring near match can hide an exact match elsewhere.
        // Partition possible top-left positions, extending each tile by the template
        // size so that a match crossing a tile boundary is still considered.
        val availableX = searchRegion.width - template.width
        val availableY = searchRegion.height - template.height
        var evaluated = best.evaluatedCandidates
        for (row in 0 until 3) {
            for (column in 0 until 3) {
                val left = searchRegion.left + availableX * column / 3
                val top = searchRegion.top + availableY * row / 3
                val right = searchRegion.left + availableX * (column + 1) / 3 + template.width
                val bottom = searchRegion.top + availableY * (row + 1) / 3 + template.height
                checkpoint()
                val candidate = findCoarse(source, template, Region(left, top, right, bottom), checkpoint)
                evaluated += candidate.evaluatedCandidates
                if (candidate.similarity > best.similarity) best = candidate
                if (best.similarity >= 0.999999) return best.copy(evaluatedCandidates = evaluated)
            }
        }
        return best.copy(evaluatedCandidates = evaluated)
    }

    private fun findCoarse(source: PixelImage, template: PixelImage, searchRegion: Region, checkpoint: () -> Unit): Match {

        val coarseScale = minOf(
            1.0,
            MAX_COARSE_EDGE.toDouble() / max(searchRegion.width, searchRegion.height).toDouble()
        )
        val coarseWidth = max(template.width, (searchRegion.width * coarseScale).roundToInt())
        val coarseHeight = max(template.height, (searchRegion.height * coarseScale).roundToInt())
        val coarseSource = resizeRegion(source, searchRegion, coarseWidth, coarseHeight)
        val coarseTemplateWidth = max(1, (template.width * coarseWidth.toDouble() / searchRegion.width).roundToInt())
        val coarseTemplateHeight = max(1, (template.height * coarseHeight.toDouble() / searchRegion.height).roundToInt())
        val coarseTemplate = resize(template, coarseTemplateWidth, coarseTemplateHeight)
        val coarseSamples = samplePoints(coarseTemplate, MAX_COARSE_SAMPLES_PER_AXIS)

        val coarseCandidates = ArrayList<Candidate>(MAX_REFINED_CANDIDATES)
        var evaluated = 0
        for (y in 0..coarseSource.height - coarseTemplate.height) {
            checkpoint()
            for (x in 0..coarseSource.width - coarseTemplate.width) {
                val score = similarityAt(coarseSource, coarseTemplate, x, y, coarseSamples)
                evaluated += 1
                retainCandidate(
                    coarseCandidates,
                    Candidate(x, y, score),
                    minDistanceX = max(1, coarseTemplate.width / 3),
                    minDistanceY = max(1, coarseTemplate.height / 3)
                )
            }
        }

        val refineSamples = samplePoints(template, MAX_REFINE_SAMPLES_PER_AXIS)
        val radiusX = max(2, ceil(searchRegion.width.toDouble() / coarseSource.width).toInt())
        val radiusY = max(2, ceil(searchRegion.height.toDouble() / coarseSource.height).toInt())
        var best = Candidate(searchRegion.left, searchRegion.top, Double.NEGATIVE_INFINITY)
        val seen = HashSet<Long>()

        coarseCandidates.forEach { candidate ->
            val roughX = searchRegion.left +
                (candidate.x.toDouble() * searchRegion.width / coarseSource.width).roundToInt()
            val roughY = searchRegion.top +
                (candidate.y.toDouble() * searchRegion.height / coarseSource.height).roundToInt()
            val minX = maxOf(searchRegion.left, roughX - radiusX)
            val maxX = minOf(searchRegion.right - template.width, roughX + radiusX)
            val minY = maxOf(searchRegion.top, roughY - radiusY)
            val maxY = minOf(searchRegion.bottom - template.height, roughY + radiusY)
            for (y in minY..maxY) {
                checkpoint()
                for (x in minX..maxX) {
                    val key = (y.toLong() shl 32) or (x.toLong() and 0xffffffffL)
                    if (!seen.add(key)) continue
                    val score = similarityAt(source, template, x, y, refineSamples)
                    evaluated += 1
                    if (score > best.similarity) best = Candidate(x, y, score)
                }
            }
        }

        check(best.similarity.isFinite()) { "No template candidates were evaluated" }
        return Match(
            region = Region(best.x, best.y, best.x + template.width, best.y + template.height),
            similarity = best.similarity.coerceIn(0.0, 1.0),
            evaluatedCandidates = evaluated
        )
    }

    internal fun resize(image: PixelImage, targetWidth: Int, targetHeight: Int): PixelImage {
        require(targetWidth > 0 && targetHeight > 0) { "Target dimensions must be positive" }
        if (targetWidth == image.width && targetHeight == image.height) return image
        val pixels = IntArray(targetWidth * targetHeight)
        for (y in 0 until targetHeight) {
            val sourceY = minOf(image.height - 1, y * image.height / targetHeight)
            for (x in 0 until targetWidth) {
                val sourceX = minOf(image.width - 1, x * image.width / targetWidth)
                pixels[y * targetWidth + x] = image[sourceX, sourceY]
            }
        }
        return PixelImage(targetWidth, targetHeight, pixels)
    }

    private fun resizeRegion(image: PixelImage, region: Region, width: Int, height: Int): PixelImage {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val sourceY = minOf(region.bottom - 1, region.top + y * region.height / height)
            for (x in 0 until width) {
                val sourceX = minOf(region.right - 1, region.left + x * region.width / width)
                pixels[y * width + x] = image[sourceX, sourceY]
            }
        }
        return PixelImage(width, height, pixels)
    }

    private fun samplePoints(image: PixelImage, maxPerAxis: Int): IntArray {
        val width = image.width
        val height = image.height
        val columns = minOf(width, maxPerAxis)
        val rows = minOf(height, maxPerAxis)
        return IntArray((columns * rows + 2) * 2).also { result ->
            var index = 0
            for (row in 0 until rows) {
                val y = minOf(height - 1, ((row + 0.5) * height / rows).toInt())
                for (column in 0 until columns) {
                    val x = minOf(width - 1, ((column + 0.5) * width / columns).toInt())
                    result[index++] = x
                    result[index++] = y
                }
            }
            var darkest = image.argb.indexOfFirst { it ushr 24 >= 128 }.coerceAtLeast(0)
            var lightest = darkest
            for (i in image.argb.indices) {
                if (image.argb[i] ushr 24 < 128) continue
                if (luma(image.argb[i]) < luma(image.argb[darkest])) darkest = i
                if (luma(image.argb[i]) > luma(image.argb[lightest])) lightest = i
            }
            result[index++] = darkest % width
            result[index++] = darkest / width
            result[index++] = lightest % width
            result[index] = lightest / width
        }
    }

    private fun similarityAt(
        source: PixelImage,
        template: PixelImage,
        left: Int,
        top: Int,
        samples: IntArray
    ): Double {
        var totalDifference = 0L
        var comparedChannels = 0L
        var templateLumaSum = 0L
        var sourceLumaSum = 0L
        var comparedPixels = 0
        var index = 0
        while (index < samples.size) {
            val x = samples[index++]
            val y = samples[index++]
            val templatePixel = template[x, y]
            if ((templatePixel ushr 24) < 128) continue
            val sourcePixel = source[left + x, top + y]
            totalDifference += kotlin.math.abs((sourcePixel shr 16 and 0xff) - (templatePixel shr 16 and 0xff))
            totalDifference += kotlin.math.abs((sourcePixel shr 8 and 0xff) - (templatePixel shr 8 and 0xff))
            totalDifference += kotlin.math.abs((sourcePixel and 0xff) - (templatePixel and 0xff))
            templateLumaSum += luma(templatePixel)
            sourceLumaSum += luma(sourcePixel)
            comparedChannels += 3
            comparedPixels += 1
        }
        if (comparedChannels == 0L) return 0.0
        val colorSimilarity = 1.0 - totalDifference.toDouble() / (comparedChannels * 255.0)
        val templateMean = templateLumaSum.toDouble() / comparedPixels
        val sourceMean = sourceLumaSum.toDouble() / comparedPixels
        var covariance = 0.0
        var templateVariance = 0.0
        var sourceVariance = 0.0
        index = 0
        while (index < samples.size) {
            val x = samples[index++]
            val y = samples[index++]
            val templatePixel = template[x, y]
            if ((templatePixel ushr 24) < 128) continue
            val templateDelta = luma(templatePixel) - templateMean
            val sourceDelta = luma(source[left + x, top + y]) - sourceMean
            covariance += templateDelta * sourceDelta
            templateVariance += templateDelta * templateDelta
            sourceVariance += sourceDelta * sourceDelta
        }
        if (templateVariance < 1.0) return colorSimilarity
        if (sourceVariance < 1.0) return 0.0
        val correlation = covariance / kotlin.math.sqrt(templateVariance * sourceVariance)
        return (0.8 * correlation.coerceIn(0.0, 1.0) + 0.2 * colorSimilarity).coerceIn(0.0, 1.0)
    }

    private fun luma(pixel: Int): Int =
        ((pixel shr 16 and 0xff) * 77 + (pixel shr 8 and 0xff) * 150 + (pixel and 0xff) * 29) shr 8

    private fun retainCandidate(
        candidates: MutableList<Candidate>,
        candidate: Candidate,
        minDistanceX: Int,
        minDistanceY: Int
    ) {
        val nearby = candidates.indexOfFirst {
            kotlin.math.abs(it.x - candidate.x) < minDistanceX &&
                kotlin.math.abs(it.y - candidate.y) < minDistanceY
        }
        if (nearby >= 0) {
            if (candidate.similarity > candidates[nearby].similarity) candidates[nearby] = candidate
            return
        }
        if (candidates.size < MAX_REFINED_CANDIDATES) {
            candidates += candidate
            return
        }
        var weakestIndex = 0
        for (index in 1 until candidates.size) {
            if (candidates[index].similarity < candidates[weakestIndex].similarity) weakestIndex = index
        }
        if (candidate.similarity > candidates[weakestIndex].similarity) candidates[weakestIndex] = candidate
    }

    private data class Candidate(val x: Int, val y: Int, val similarity: Double)
}
