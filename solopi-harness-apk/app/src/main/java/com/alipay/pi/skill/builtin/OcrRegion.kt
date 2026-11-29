package com.alipay.pi.skill.builtin

import com.alipay.pi.service.display.SecondaryCropRect

/** Bounds for the source frame and doubled OCR bitmap are both half-open. */
internal fun isValidOcrRegion(region: SecondaryCropRect, screenWidth: Int, screenHeight: Int): Boolean {
    if (!region.isInside(screenWidth, screenHeight)) return false
    val width = region.right.toLong() - region.left
    val height = region.bottom.toLong() - region.top
    return width * height <= 4_000_000L && width <= Int.MAX_VALUE / 2 && height <= Int.MAX_VALUE / 2
}

/** Map a recognized box in a 2x bitmap back to the source display without clipping characters. */
internal fun mapOcrRegionBounds(box: SecondaryCropRect, region: SecondaryCropRect): SecondaryCropRect? {
    val width = (region.right.toLong() - region.left) * 2
    val height = (region.bottom.toLong() - region.top) * 2
    if (width <= 0 || height <= 0 || width > Int.MAX_VALUE || height > Int.MAX_VALUE ||
        !box.isInside(width.toInt(), height.toInt())) return null
    return SecondaryCropRect(
        region.left + box.left / 2, region.top + box.top / 2,
        region.left + (box.right + 1) / 2, region.top + (box.bottom + 1) / 2,
    )
}
