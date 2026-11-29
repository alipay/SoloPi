package com.alipay.pi.skill.builtin

import com.alipay.pi.service.display.SecondaryCropObservation
import com.alipay.pi.service.display.SecondaryCropRect
import com.google.gson.JsonObject
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import java.math.BigDecimal

private fun exactInt(value: JsonElement?, label: String): Int {
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$label must be an integer" }
    return try { BigDecimal(value.asString).intValueExact() } catch (_: NumberFormatException) {
        throw IllegalArgumentException("$label must be an integer")
    } catch (_: ArithmeticException) {
        throw IllegalArgumentException("$label must be an integer")
    }
}

/** Bounds use the original display pixels; null denotes an unavailable observation. */
internal fun addKeyboardBounds(json: JsonObject, bounds: List<List<Int>>?) {
    json.addProperty("input_method_bounds_status", if (bounds == null) "unavailable" else "observed")
    if (bounds != null) json.add("input_method_bounds", JsonArray().apply {
        bounds.forEach { rect -> add(JsonArray().apply { rect.forEach(::add) }) }
    })
}

internal class ScreenshotPointOutsideException(val imageWidth: Int, val imageHeight: Int) :
    IllegalArgumentException("Point is outside screenshot")

internal fun clickCoordinateError(error: IllegalArgumentException): String =
    if (error is ScreenshotPointOutsideException) {
        "Click was not performed. With screenshot dimensions supplied, x and y must be screenshot pixels " +
            "(0 <= x < ${error.imageWidth}, 0 <= y < ${error.imageHeight}). Check the coordinate source: " +
            "for OCR screen coordinates omit all four screenshot dimension parameters; for screenshot " +
            "coordinates use the pixel location and dimensions from the same screenshot. " +
            "If the source is unclear, observe again; do not guess."
    } else error.message ?: "Invalid screenshot coordinates"

/** Screenshot coordinates are opt-in; unannotated coordinates remain screen pixels. */
internal fun mapScreenshotPoint(args: JsonObject, screenWidth: Int, screenHeight: Int,
                                displayId: Int = 0, crop: SecondaryCropObservation? = null,
                                latestIsCrop: Boolean = crop != null): Pair<Int, Int> {
    fun int(name: String): Int {
        return exactInt(args.get(name), name)
    }
    val x = int("x")
    val y = int("y")
    val cropFields = listOf("crop_id", "crop_left", "crop_top", "crop_right", "crop_bottom")
    if (cropFields.any(args::has)) {
        require(cropFields.all(args::has)) { "Crop coordinates require the complete screenshot crop metadata" }
        val idValue = args.get("crop_id")
        require(idValue.isJsonPrimitive && idValue.asJsonPrimitive.isString) { "crop_id must be a string" }
        val item = requireNotNull(crop) { "Crop screenshot is unavailable or expired; take a new screenshot" }
        require(idValue.asString == item.id && displayId == item.displayId) { "Crop screenshot source changed" }
        require(item.screenWidth == screenWidth && item.screenHeight == screenHeight &&
            int("screen_width") == screenWidth && int("screen_height") == screenHeight) { "Screen dimensions changed; take a new screenshot" }
        require(SecondaryCropRect(int("crop_left"), int("crop_top"), int("crop_right"), int("crop_bottom")) == item.rect) {
            "Crop rectangle does not match the screenshot"
        }
        require(int("image_width") == item.imageWidth && int("image_height") == item.imageHeight) {
            "Image dimensions do not match the screenshot sent to the model"
        }
        require(item.rect.isInside(screenWidth, screenHeight)) { "Crop rectangle is outside the screen" }
        if (x !in 0 until item.imageWidth || y !in 0 until item.imageHeight) {
            throw ScreenshotPointOutsideException(item.imageWidth, item.imageHeight)
        }
        return (item.rect.left + x.toLong() * (item.rect.right - item.rect.left) / item.imageWidth).toInt() to
            (item.rect.top + y.toLong() * (item.rect.bottom - item.rect.top) / item.imageHeight).toInt()
    }
    val fields = listOf("image_width", "image_height", "screen_width", "screen_height")
    if (fields.none(args::has)) {
        require(!latestIsCrop) { "Latest screenshot is a crop; include its complete crop metadata or read screen text again" }
        return x to y
    }
    require(!latestIsCrop) { "Latest screenshot is a crop; include its complete crop metadata" }
    require(fields.all(args::has)) { "Screenshot coordinates require image_width, image_height, screen_width and screen_height" }
    val imageWidth = int("image_width")
    val imageHeight = int("image_height")
    val observedWidth = int("screen_width")
    val observedHeight = int("screen_height")
    require(imageWidth > 0 && imageHeight > 0 && observedWidth > 0 && observedHeight > 0) { "Dimensions must be positive" }
    require(observedWidth == screenWidth && observedHeight == screenHeight) { "Screen dimensions changed; take a new screenshot" }
    if (x !in 0 until imageWidth || y !in 0 until imageHeight) {
        throw ScreenshotPointOutsideException(imageWidth, imageHeight)
    }
    // Rounding each compressed dimension by a pixel may slightly alter the aspect ratio.
    require(kotlin.math.abs(imageWidth.toLong() * screenHeight - imageHeight.toLong() * screenWidth) <=
        screenWidth.toLong() + screenHeight.toLong()) { "Screenshot dimensions do not match the screen" }
    return (x.toLong() * screenWidth / imageWidth).toInt() to (y.toLong() * screenHeight / imageHeight).toInt()
}

internal fun cropScreenshotId(args: JsonObject): String? = args.get("crop_id")?.takeIf {
    it.isJsonPrimitive && it.asJsonPrimitive.isString
}?.asString

internal fun screenshotCropRegion(args: JsonObject): SecondaryCropRect? {
    val value = args.get("region") ?: return null
    require(value.isJsonObject) { "region must be an object with left, top, right and bottom" }
    val region = value.asJsonObject
    fun int(name: String): Int {
        return exactInt(region.get(name), "region.$name")
    }
    return SecondaryCropRect(int("left"), int("top"), int("right"), int("bottom"))
}
