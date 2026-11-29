package com.alipay.pi.service.display

import java.util.UUID

internal data class SecondaryCropRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun isInside(width: Int, height: Int): Boolean = width > 0 && height > 0 &&
        left >= 0 && top >= 0 && right <= width && bottom <= height && left < right && top < bottom
}

internal data class SecondaryCropObservation(
    val id: String,
    val displayId: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val rect: SecondaryCropRect,
    val imageWidth: Int,
    val imageHeight: Int,
    val createdAtNanos: Long,
    val rotation: Int,
    val windowFingerprint: String,
    val pixelsHash: List<Byte>,
)

internal enum class SecondaryObservationKind { CROP, OCR, FULL_SCREEN }

/** Stores metadata only, scoped to one display task and cleared after an action. */
internal class SecondaryCropObservationStore(private val nowNanos: () -> Long = System::nanoTime) {
    private var current: SecondaryCropObservation? = null
    private var latestWasCrop = false
    private var cropEverUsed = false
    private var sourceId: String? = null
    private var sourceKind: SecondaryObservationKind? = null
    private var sourceCreatedAtNanos = 0L

    @Synchronized
    fun register(displayId: Int, screenWidth: Int, screenHeight: Int, rect: SecondaryCropRect,
                 imageWidth: Int, imageHeight: Int, rotation: Int, windowFingerprint: String,
                 pixelsHash: List<Byte>): SecondaryCropObservation {
        require(displayId > 0 && rect.isInside(screenWidth, screenHeight))
        require(validImageSize(rect, imageWidth, imageHeight))
        require(windowFingerprint.isNotBlank())
        require(pixelsHash.size == 32)
        return SecondaryCropObservation(UUID.randomUUID().toString(), displayId, screenWidth, screenHeight,
            rect, imageWidth, imageHeight, nowNanos(), rotation, windowFingerprint, pixelsHash).also {
            current = it; latestWasCrop = true; cropEverUsed = true
            sourceId = it.id; sourceKind = SecondaryObservationKind.CROP
            sourceCreatedAtNanos = it.createdAtNanos
        }
    }

    @Synchronized
    fun updateImageSize(id: String, imageWidth: Int, imageHeight: Int): Boolean {
        val item = current?.takeIf { it.id == id && isFresh(it) } ?: return false
        if (!validImageSize(item.rect, imageWidth, imageHeight)) return false
        current = item.copy(imageWidth = imageWidth, imageHeight = imageHeight)
        return true
    }

    @Synchronized
    fun find(id: String): SecondaryCropObservation? = current?.takeIf { it.id == id && isFresh(it) }

    @Synchronized
    fun current(): SecondaryCropObservation? = current?.takeIf(::isFresh)

    @Synchronized
    fun hasCrop(): Boolean = latestWasCrop

    @Synchronized
    fun requiresSource(): Boolean = cropEverUsed

    @Synchronized
    fun markHistoricalCrop() { cropEverUsed = true }

    @Synchronized
    fun registerSource(kind: SecondaryObservationKind): String? {
        current = null
        latestWasCrop = false
        require(kind != SecondaryObservationKind.CROP)
        return UUID.randomUUID().toString().also { sourceId = it; sourceKind = kind; sourceCreatedAtNanos = nowNanos() }
    }

    @Synchronized
    fun sourceMatches(id: String?, kind: SecondaryObservationKind): Boolean =
        cropEverUsed && id != null && id == sourceId && sourceKind == kind &&
            nowNanos() - sourceCreatedAtNanos in 0..MAX_AGE_NANOS

    @Synchronized
    fun isCurrentCrop(item: SecondaryCropObservation): Boolean = current == item && isFresh(item) &&
        sourceMatches(item.id, SecondaryObservationKind.CROP)

    @Synchronized
    fun invalidate() { current = null; sourceId = null; sourceKind = null }

    @Synchronized
    fun clear() { current = null; latestWasCrop = false; cropEverUsed = false; sourceId = null; sourceKind = null }

    private fun isFresh(item: SecondaryCropObservation): Boolean {
        val elapsed = nowNanos() - item.createdAtNanos
        return elapsed in 0..MAX_AGE_NANOS
    }

    private fun validImageSize(rect: SecondaryCropRect, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val cropWidth = rect.right - rect.left
        val cropHeight = rect.bottom - rect.top
        return kotlin.math.abs(width.toLong() * cropHeight - height.toLong() * cropWidth) <=
            cropWidth.toLong() + cropHeight.toLong()
    }

    private companion object { const val MAX_AGE_NANOS = 120_000_000_000L }
}
