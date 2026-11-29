package com.alipay.pi.testing

/** Verified input-reader mapping from a direct touchscreen into primary-display pixel cells. */
internal data class RawTouchCoordinateMapper(
    val xAxis: IntRange, val yAxis: IntRange, val width: Int, val height: Int, val rotation: Int,
    val api: Int, val surfaceWidth: Int, val surfaceHeight: Int, val left: Int, val top: Int,
    val physicalWidth: Int, val physicalHeight: Int,
    val rotatedViewport: RotatedViewport? = null
) {
    data class RotatedViewport(val deviceWidth: Int, val deviceHeight: Int, val left: Int, val top: Int,
        val physicalWidth: Int, val physicalHeight: Int)

    fun map(rawX: Int, rawY: Int): RawTouchParser.Point? {
        if (rawX !in xAxis || rawY !in yAxis) return null
        rotatedViewport?.let { view ->
            val rw = xAxis.last.toLong() - xAxis.first.toLong() + 1
            val rh = yAxis.last.toLong() - yAxis.first.toLong() + 1
            val rx = rawX.toLong() - xAxis.first.toLong()
            val ry = rawY.toLong() - yAxis.first.toLong()
            val (xRaw, yRaw) = when (rotation) {
                0 -> rx to ry
                1 -> ry to (rw - 1 - rx)
                2 -> (rw - 1 - rx) to (rh - 1 - ry)
                else -> (rh - 1 - ry) to rx
            }
            val rotatedWidth = if (rotation % 2 == 0) rw else rh
            val rotatedHeight = if (rotation % 2 == 0) rh else rw
            val x = (xRaw.toFloat() * (view.deviceWidth.toFloat() / rotatedWidth.toFloat()) - view.left) * width / view.physicalWidth
            val y = (yRaw.toFloat() * (view.deviceHeight.toFloat() / rotatedHeight.toFloat()) - view.top) * height / view.physicalHeight
            // Code security: reject an out-of-viewport contact rather than clamp it into another location.
            if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= width || y >= height) return null
            return RawTouchParser.Point(x.toInt(), y.toInt())
        }
        val naturalWidth = if (rotation % 2 == 0) width else height
        val naturalHeight = if (rotation % 2 == 0) height else width
        val scaleX = surfaceWidth.toFloat() / (xAxis.last.toLong() - xAxis.first.toLong() + 1).toFloat()
        val scaleY = surfaceHeight.toFloat() / (yAxis.last.toLong() - yAxis.first.toLong() + 1).toFloat()
        val sx = (rawX.toLong() - xAxis.first.toLong()).toFloat() * scaleX
        val sy = (rawY.toLong() - yAxis.first.toLong()).toFloat() * scaleY
        val lx: Float
        val ly: Float
        if (api >= 33) {
            lx = (sx - left) * naturalWidth / physicalWidth
            ly = (sy - top) * naturalHeight / physicalHeight
        } else {
            lx = sx - left
            ly = sy - top
        }
        val reverseX = when {
            api >= 33 -> naturalWidth - lx
            api == 30 -> naturalWidth + left - sx
            api in 31..32 -> (xAxis.last.toLong() - rawX).toFloat() * scaleX - (surfaceWidth - (left + naturalWidth))
            api == 29 && rotation == 2 -> (xAxis.last.toLong() - rawX).toFloat() * scaleX
            else -> (xAxis.last.toLong() - rawX).toFloat() * scaleX - left
        }
        val reverseY = when {
            api >= 33 -> naturalHeight - ly
            api == 30 -> naturalHeight + top - sy
            api in 31..32 -> (yAxis.last.toLong() - rawY).toFloat() * scaleY - (surfaceHeight - (top + naturalHeight))
            api == 29 && rotation == 3 -> (yAxis.last.toLong() - rawY).toFloat() * scaleY
            else -> (yAxis.last.toLong() - rawY).toFloat() * scaleY - top
        }
        val (x, y) = when (rotation) {
            0 -> lx to ly
            1 -> ly to reverseX
            2 -> reverseX to reverseY
            else -> reverseY to lx
        }
        // Code security: never clamp an uncertain or out-of-window contact into a different location.
        if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= width || y >= height) return null
        return RawTouchParser.Point(x.toInt(), y.toInt())
    }

    companion object {
        private val eventHeader = Regex("(?m)^ {4}-?\\d+: ([^\\r\\n]+)\\r?$")
        private val readerHeader = Regex("(?m)^ {2}Device \\d+: ([^\\r\\n]+)\\r?$")
        private val viewport = Regex("(?m)^\\s*Viewport(?: [A-Z]+)?: displayId=(\\d+),.*?orientation=(\\d+),[^\\r\\n]*?logicalFrame=\\[(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+)\\], physicalFrame=\\[(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+)\\], deviceSize=\\[(\\d+),\\s*(\\d+)\\].*$")

        fun parse(dump: String, device: RawTouchDeviceDiscovery.Device, api: Int, width: Int, height: Int, rotation: Int): RawTouchCoordinateMapper? {
            if (dump.length > 512 * 1024 || api < 26 || width !in 2..16384 || height !in 2..16384 || rotation !in 0..3) return null
            val readerStart = Regex("(?m)^Input Reader State(?: \\([^\\r\\n]*\\))?:[ \\t]*\\r?$").find(dump) ?: return null
            val eventHub = dump.substring(0, readerStart.range.first).substringAfter("Event Hub State:", "")
            val reader = dump.substring(readerStart.range.last + 1).substringBefore("Input Dispatcher State:")
            fun sections(input: String, regex: Regex): List<Pair<String, String>> {
                val matches = regex.findAll(input).toList()
                return matches.mapIndexed { i, m -> m.groupValues[1] to input.substring(m.range.first, matches.getOrNull(i + 1)?.range?.first ?: input.length) }
            }
            val event = sections(eventHub, eventHeader).filter { (_, block) ->
                Regex("(?m)^ {6}Path: ${Regex.escape(device.path)}\\s*$").containsMatchIn(block)
            }.singleOrNull() ?: return null
            val block = sections(reader, readerHeader).filter { it.first == event.first }.singleOrNull()?.second ?: return null
            val associated = block.contains("hasAssociatedDisplay=true") || (api >= 34 &&
                Regex("(?m)^\\s*AssociatedDisplay: isExternal=false, displayId=''\\s*$").containsMatchIn(block))
            if (!block.contains("Touch Input Mapper (mode - direct)", ignoreCase = true) ||
                !associated || !block.contains("OrientationAware: true")) return null
            if (api >= 33 && !Regex("(?m)^\\s*InputDeviceOrientation: (?:0|Rotation0)\\s*$").containsMatchIn(block)) return null
            val axes = block.substringAfter("Raw Touch Axes:", "").substringBefore("Calibration:")
            fun axis(name: String): IntRange? {
                val m = Regex("(?m)^\\s*$name: min=(-?\\d+), max=(-?\\d+),.*$").find(axes) ?: return null
                val min = m.groupValues[1].toIntOrNull() ?: return null
                val max = m.groupValues[2].toIntOrNull() ?: return null
                return if (min < max) min..max else null
            }
            if (axis("X") != device.xAxis || axis("Y") != device.yAxis) return null
            val affine = block.substringAfter("Affine Transformation:", "").substringBefore("Viewport")
            for ((name, expected) in listOf("X scale" to 1.0, "X ymix" to 0.0, "X offset" to 0.0, "Y xmix" to 0.0, "Y scale" to 1.0, "Y offset" to 0.0)) {
                val m = Regex("(?m)^\\s*${Regex.escape(name)}: (-?[0-9.]+)\\s*$").find(affine) ?: return null
                if (m.groupValues[1].toDoubleOrNull() != expected) return null
            }
            val view = viewport.find(block) ?: return null
            val v = view.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
            if (v[0] != 0 || v[1] != rotation || v[2] != 0 || v[3] != 0 || v[4] != width || v[5] != height ||
                "isActive=[0]" in view.value) return null
            val pl = v[6]; val pt = v[7]; val pr = v[8]; val pb = v[9]; val dw = v[10]; val dh = v[11]
            if (dw !in 2..16384 || dh !in 2..16384 || pl < 0 || pt < 0 || pr > dw || pb > dh || pl >= pr || pt >= pb) return null
            val nw = if (rotation % 2 == 0) width else height
            val nh = if (rotation % 2 == 0) height else width
            val natural = when (rotation) {
                0 -> listOf(pr - pl, pb - pt, pl, pt, dw, dh)
                1 -> listOf(pb - pt, pr - pl, dh - pb, pl, dh, dw)
                2 -> listOf(pr - pl, pb - pt, dw - pr, dh - pb, dw, dh)
                else -> listOf(pb - pt, pr - pl, pt, dw - pr, dh, dw)
            }
            val pw = natural[0]; val ph = natural[1]; val px = natural[2]; val py = natural[3]; val ndw = natural[4]; val ndh = natural[5]
            fun intField(name: String): Int? = Regex("(?m)^\\s*${Regex.escape(name)}: (-?\\d+)(?:px)?\\s*$")
                .find(block)?.groupValues?.get(1)?.toIntOrNull()
            val expectedWidth = (nw.toLong() * ndw / pw).toInt()
            val expectedHeight = (nh.toLong() * ndh / ph).toInt()
            val expectedLeft = (px.toLong() * nw / pw).toInt()
            val expectedTop = (py.toLong() * nh / ph).toInt()
            if (api >= 34 && Regex("(?m)^\\s*DisplayBounds:").containsMatchIn(block)) {
                val bounds = Regex("(?m)^\\s*DisplayBounds: (\\d+)x(\\d+)\\s*$").find(block) ?: return null
                val frame = Regex("(?m)^\\s*PhysicalFrameInRotatedDisplay: Rect\\{(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+),\\s*(-?\\d+)\\}\\s*$")
                    .find(block) ?: return null
                val b = bounds.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
                val f = frame.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
                // Code security: the input reader and active display must describe the same viewport.
                if (b != listOf(ndw, ndh) || f != listOf(pl, pt, pr, pb)) return null
                val rotated = RotatedViewport(dw, dh, pl, pt, pr - pl, pb - pt)
                return RawTouchCoordinateMapper(device.xAxis, device.yAxis, width, height, rotation, api, ndw, ndh, px, py, pw, ph, rotated)
            }
            if (api >= 33) {
                if (intField("DisplayWidth") != ndw || intField("DisplayHeight") != ndh ||
                    intField("PhysicalWidth") != pw || intField("PhysicalHeight") != ph ||
                    intField("PhysicalLeft") != px || intField("PhysicalTop") != py) return null
                return RawTouchCoordinateMapper(device.xAxis, device.yAxis, width, height, rotation, api, ndw, ndh, px, py, pw, ph)
            }
            val sw = intField("RawSurfaceWidth") ?: intField("SurfaceWidth") ?: return null
            val sh = intField("RawSurfaceHeight") ?: intField("SurfaceHeight") ?: return null
            val left = intField("SurfaceLeft") ?: return null
            val top = intField("SurfaceTop") ?: return null
            if (sw != expectedWidth || sh != expectedHeight || left != expectedLeft || top != expectedTop ||
                intField("SurfaceOrientation") != rotation) return null
            return RawTouchCoordinateMapper(device.xAxis, device.yAxis, width, height, rotation, api, sw, sh, left, top, pw, ph)
        }
    }
}
