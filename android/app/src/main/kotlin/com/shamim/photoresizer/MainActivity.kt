package com.shamim.photoresizer

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : FlutterActivity() {
    companion object {
        private const val SHORTCUT_CHANNEL = "com.shamim.photoresizer/shortcuts"
        private const val IMAGE_CHANNEL = "com.shamim.photoresizer/image"
        private const val EXTRA_SHORTCUT_ROUTE = "shortcut_route"

        private val imageExecutor = Executors.newSingleThreadExecutor()
        private val mainHandler = Handler(Looper.getMainLooper())
    }

    private var shortcutChannel: MethodChannel? = null
    private var imageChannel: MethodChannel? = null
    private var initialShortcutRoute: String? = null
    private var cachedProcessedBitmap: Bitmap? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        initialShortcutRoute = intent?.getStringExtra(EXTRA_SHORTCUT_ROUTE)

        val messenger = flutterEngine.dartExecutor.binaryMessenger

        shortcutChannel = MethodChannel(messenger, SHORTCUT_CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "getInitialShortcut" -> {
                        result.success(initialShortcutRoute)
                        initialShortcutRoute = null
                    }
                    else -> result.notImplemented()
                }
            }
        }

        imageChannel = MethodChannel(messenger, IMAGE_CHANNEL).apply {
            setMethodCallHandler { call, result ->
                when (call.method) {
                    "cropAndTransform" -> handleCropAndTransform(call, result)
                    "compressCached" -> handleCompressCached(call, result)
                    "getCachedRawRgba" -> handleGetCachedRawRgba(result)
                    "compressRgba" -> handleCompressRgba(call, result)
                    "clearCache" -> handleClearCache(result)
                    else -> result.notImplemented()
                }
            }
        }
    }

    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        shortcutChannel?.setMethodCallHandler(null)
        shortcutChannel = null
        imageChannel?.setMethodCallHandler(null)
        imageChannel = null
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onDestroy() {
        imageExecutor.execute {
            cachedProcessedBitmap?.recycle()
            cachedProcessedBitmap = null
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val route = intent.getStringExtra(EXTRA_SHORTCUT_ROUTE)
        if (!route.isNullOrEmpty()) {
            shortcutChannel?.invokeMethod("onShortcut", route)
        }
    }

    private fun handleClearCache(result: MethodChannel.Result) {
        imageExecutor.execute {
            cachedProcessedBitmap?.recycle()
            cachedProcessedBitmap = null
            mainHandler.post { result.success(null) }
        }
    }

    private fun handleCropAndTransform(call: MethodCall, result: MethodChannel.Result) {
        val sourcePath = call.argument<String>("sourcePath")
        val sourceBytes = call.argument<ByteArray>("sourceBytes")
        val fallbackExif = call.argument<Number>("exifOrientation")?.toInt() ?: 1
        val rotationTurns = call.argument<Number>("rotationTurns")?.toInt() ?: 0
        val left = call.argument<Number>("left")?.toInt() ?: 0
        val top = call.argument<Number>("top")?.toInt() ?: 0
        val width = call.argument<Number>("width")?.toInt() ?: 1
        val height = call.argument<Number>("height")?.toInt() ?: 1
        val fineRotation = call.argument<Number>("fineRotation")?.toDouble() ?: 0.0
        val perspectiveX = call.argument<Number>("perspectiveX")?.toDouble() ?: 0.0
        val perspectiveY = call.argument<Number>("perspectiveY")?.toDouble() ?: 0.0
        val perspectivePoints = call.argument<List<Number>>("perspectivePoints")
            ?.map { it.toDouble() }
        val targetWidth = max(1, call.argument<Number>("targetWidth")?.toInt() ?: 1)
        val targetHeight = max(1, call.argument<Number>("targetHeight")?.toInt() ?: 1)
        val cutShape = call.argument<String>("cutShape") ?: "Square"
        val exportFormat = call.argument<String>("exportFormat") ?: "JPG"
        val sizeLimitKb = call.argument<Number>("sizeLimitKb")?.toInt()

        imageExecutor.execute {
            var decodedRaw: Bitmap? = null
            var oriented: Bitmap? = null
            var outBitmap: Bitmap? = null
            try {
                val file = if (!sourcePath.isNullOrEmpty()) File(sourcePath) else null
                val canReadFile = file != null && file.exists() && file.canRead()
                if (!canReadFile && sourceBytes == null) {
                    mainHandler.post {
                        result.error("FILE_UNREADABLE", "Source path is not readable", null)
                    }
                    return@execute
                }

                // 1. Read bounds and EXIF orientation without allocating pixel memory.
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                if (canReadFile) {
                    BitmapFactory.decodeFile(file!!.absolutePath, boundsOpts)
                } else {
                    BitmapFactory.decodeByteArray(sourceBytes!!, 0, sourceBytes.size, boundsOpts)
                }
                val rawW = boundsOpts.outWidth
                val rawH = boundsOpts.outHeight
                if (rawW <= 0 || rawH <= 0) {
                    mainHandler.post {
                        result.error("DECODE_ERROR", "Unable to decode source image bounds", null)
                    }
                    return@execute
                }

                val exifOrientation = readExifOrientation(file, sourceBytes, fallbackExif)
                val turns = ((rotationTurns % 4) + 4) % 4
                val swappedByExif = exifOrientation in 5..8
                val swappedByTurns = (turns % 2) != 0
                val swapAxes = swappedByExif xor swappedByTurns
                val expectedOrientedW = if (swapAxes) rawH else rawW
                val expectedOrientedH = if (swapAxes) rawW else rawH

                // 2. Safely downsample ultra-high-res photos only when >= 2x target resolution remains.
                val sampleSize = computeSafeSampleSize(
                    croppedW = if (perspectivePoints != null) expectedOrientedW else max(1, width),
                    croppedH = if (perspectivePoints != null) expectedOrientedH else max(1, height),
                    targetW = targetWidth,
                    targetH = targetHeight,
                )

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                decodedRaw = if (canReadFile) {
                    BitmapFactory.decodeFile(file!!.absolutePath, decodeOpts)
                } else {
                    BitmapFactory.decodeByteArray(sourceBytes!!, 0, sourceBytes.size, decodeOpts)
                }
                if (decodedRaw == null) {
                    mainHandler.post {
                        result.error("DECODE_ERROR", "Unable to decode source image", null)
                    }
                    return@execute
                }

                val orientedBitmap = applyExifAndRotation(decodedRaw, exifOrientation, turns)
                if (orientedBitmap !== decodedRaw) {
                    decodedRaw.recycle()
                }
                decodedRaw = null
                oriented = orientedBitmap

                // 3. Render crop/warp, scaling, and shape mask into target Bitmap.
                val targetBitmap = Bitmap.createBitmap(
                    targetWidth,
                    targetHeight,
                    Bitmap.Config.ARGB_8888,
                )
                outBitmap = targetBitmap
                val canvas = Canvas(targetBitmap)
                applyShapeClip(canvas, targetWidth, targetHeight, cutShape)

                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                if (perspectivePoints != null && perspectivePoints.size >= 8) {
                    val ow = orientedBitmap.width.toFloat()
                    val oh = orientedBitmap.height.toFloat()
                    val srcPoly = floatArrayOf(
                        (perspectivePoints[0] * ow).toFloat(),
                        (perspectivePoints[1] * oh).toFloat(),
                        (perspectivePoints[2] * ow).toFloat(),
                        (perspectivePoints[3] * oh).toFloat(),
                        (perspectivePoints[4] * ow).toFloat(),
                        (perspectivePoints[5] * oh).toFloat(),
                        (perspectivePoints[6] * ow).toFloat(),
                        (perspectivePoints[7] * oh).toFloat(),
                    )
                    val dstPoly = floatArrayOf(
                        0f, 0f,
                        targetWidth.toFloat(), 0f,
                        targetWidth.toFloat(), targetHeight.toFloat(),
                        0f, targetHeight.toFloat(),
                    )
                    val polyMatrix = Matrix()
                    polyMatrix.setPolyToPoly(srcPoly, 0, dstPoly, 0, 4)
                    canvas.drawBitmap(orientedBitmap, polyMatrix, paint)
                } else {
                    val scaleX = orientedBitmap.width.toFloat() / expectedOrientedW.toFloat()
                    val scaleY = orientedBitmap.height.toFloat() / expectedOrientedH.toFloat()
                    val safeLeft = (left * scaleX).roundToInt().coerceIn(0, orientedBitmap.width - 1)
                    val safeTop = (top * scaleY).roundToInt().coerceIn(0, orientedBitmap.height - 1)
                    val safeW = (width * scaleX).roundToInt().coerceIn(1, orientedBitmap.width - safeLeft)
                    val safeH = (height * scaleY).roundToInt().coerceIn(1, orientedBitmap.height - safeTop)

                    canvas.save()
                    if (fineRotation != 0.0 || perspectiveX != 0.0 || perspectiveY != 0.0) {
                        val matrix = Matrix()
                        if (perspectiveX != 0.0 || perspectiveY != 0.0) {
                            val camera = Camera()
                            camera.save()
                            camera.rotateX((-perspectiveX).toFloat())
                            camera.rotateY(perspectiveY.toFloat())
                            camera.getMatrix(matrix)
                            camera.restore()
                            matrix.preTranslate(-targetWidth / 2f, -targetHeight / 2f)
                            matrix.postTranslate(targetWidth / 2f, targetHeight / 2f)
                        }
                        if (fineRotation != 0.0) {
                            matrix.postRotate(
                                (-fineRotation).toFloat(),
                                targetWidth / 2f,
                                targetHeight / 2f,
                            )
                        }
                        canvas.concat(matrix)
                    }
                    val srcRect = Rect(safeLeft, safeTop, safeLeft + safeW, safeTop + safeH)
                    val dstRect = RectF(0f, 0f, targetWidth.toFloat(), targetHeight.toFloat())
                    canvas.drawBitmap(orientedBitmap, srcRect, dstRect, paint)
                    canvas.restore()
                }

                orientedBitmap.recycle()
                oriented = null

                // Cache processed bitmap for instant format switching on PreviewScreen.
                cachedProcessedBitmap?.recycle()
                cachedProcessedBitmap = targetBitmap

                val compressedBytes = compressBitmap(targetBitmap, exportFormat, 90, sizeLimitKb)
                val maxDim = max(targetWidth, targetHeight)
                val displayBytes = if (maxDim > 1400) {
                    val scale = 1400f / maxDim.toFloat()
                    val dw = max(1, (targetWidth * scale).roundToInt())
                    val dh = max(1, (targetHeight * scale).roundToInt())
                    val thumb = Bitmap.createScaledBitmap(targetBitmap, dw, dh, true)
                    try {
                        encodeBitmap(thumb, Bitmap.CompressFormat.PNG, 100)
                    } finally {
                        if (thumb !== targetBitmap) thumb.recycle()
                    }
                } else if (exportFormat.equals("PNG", ignoreCase = true) && compressedBytes != null) {
                    compressedBytes
                } else {
                    encodeBitmap(targetBitmap, Bitmap.CompressFormat.PNG, 100)
                }

                outBitmap = null // Ownership retained by cachedProcessedBitmap

                val payload = HashMap<String, Any?>(5)
                payload["bytes"] = compressedBytes
                payload["displayBytes"] = displayBytes
                payload["width"] = targetWidth
                payload["height"] = targetHeight
                if (compressedBytes == null) {
                    val rawBuf = ByteBuffer.allocate(targetBitmap.byteCount)
                    targetBitmap.copyPixelsToBuffer(rawBuf)
                    payload["rawRgba"] = rawBuf.array()
                }

                mainHandler.post { result.success(payload) }
            } catch (oom: OutOfMemoryError) {
                decodedRaw?.recycle()
                oriented?.recycle()
                outBitmap?.recycle()
                mainHandler.post {
                    result.error(
                        "OOM",
                        "Out of memory while processing image: ${oom.message}",
                        null,
                    )
                }
            } catch (t: Throwable) {
                decodedRaw?.recycle()
                oriented?.recycle()
                outBitmap?.recycle()
                mainHandler.post {
                    result.error("PROCESS_ERROR", t.message ?: "Processing failed", null)
                }
            }
        }
    }

    private fun handleCompressCached(call: MethodCall, result: MethodChannel.Result) {
        val format = call.argument<String>("format") ?: "JPG"
        val quality = call.argument<Number>("quality")?.toInt() ?: 90
        val sizeLimitKb = call.argument<Number>("sizeLimitKb")?.toInt()

        imageExecutor.execute {
            val bitmap = cachedProcessedBitmap
            if (bitmap == null || bitmap.isRecycled) {
                mainHandler.post {
                    result.error("NO_CACHE", "No cached processed bitmap available", null)
                }
                return@execute
            }
            try {
                val encoded = compressBitmap(bitmap, format, quality, sizeLimitKb)
                mainHandler.post {
                    if (encoded != null) {
                        result.success(encoded)
                    } else {
                        result.error(
                            "UNSUPPORTED_FORMAT",
                            "Native lossless WebP requires Android 11+",
                            null,
                        )
                    }
                }
            } catch (oom: OutOfMemoryError) {
                mainHandler.post {
                    result.error(
                        "OOM",
                        "Out of memory while compressing image: ${oom.message}",
                        null,
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    result.error("COMPRESS_ERROR", t.message ?: "Compression failed", null)
                }
            }
        }
    }

    private fun handleGetCachedRawRgba(result: MethodChannel.Result) {
        imageExecutor.execute {
            val bitmap = cachedProcessedBitmap
            if (bitmap == null || bitmap.isRecycled) {
                mainHandler.post {
                    result.error("NO_CACHE", "No cached processed bitmap available", null)
                }
                return@execute
            }
            try {
                val rawBuf = ByteBuffer.allocate(bitmap.byteCount)
                bitmap.copyPixelsToBuffer(rawBuf)
                val bytes = rawBuf.array()
                mainHandler.post { result.success(bytes) }
            } catch (oom: OutOfMemoryError) {
                mainHandler.post {
                    result.error("OOM", "Out of memory reading cached bitmap: ${oom.message}", null)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    result.error("READ_ERROR", t.message ?: "Failed to read cached bitmap", null)
                }
            }
        }
    }

    private fun handleCompressRgba(call: MethodCall, result: MethodChannel.Result) {
        val rgba = call.argument<ByteArray>("rgba")
        val width = call.argument<Number>("width")?.toInt() ?: 0
        val height = call.argument<Number>("height")?.toInt() ?: 0
        val format = call.argument<String>("format") ?: "JPG"
        val quality = call.argument<Number>("quality")?.toInt() ?: 90
        val sizeLimitKb = call.argument<Number>("sizeLimitKb")?.toInt()

        val expectedBytes = width.toLong() * height.toLong() * 4L
        if (rgba == null || width <= 0 || height <= 0 || rgba.size < expectedBytes) {
            result.error("INVALID_ARGS", "Invalid RGBA image buffer", null)
            return
        }

        imageExecutor.execute {
            var bitmap: Bitmap? = null
            try {
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(rgba))
                val encoded = compressBitmap(bitmap, format, quality, sizeLimitKb)
                mainHandler.post {
                    if (encoded != null) {
                        result.success(encoded)
                    } else {
                        result.error(
                            "UNSUPPORTED_FORMAT",
                            "Native lossless WebP requires Android 11+",
                            null,
                        )
                    }
                }
            } catch (oom: OutOfMemoryError) {
                mainHandler.post {
                    result.error(
                        "OOM",
                        "Out of memory while compressing image: ${oom.message}",
                        null,
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    result.error("COMPRESS_ERROR", t.message ?: "Compression failed", null)
                }
            } finally {
                bitmap?.recycle()
            }
        }
    }

    private fun readExifOrientation(
        file: File?,
        sourceBytes: ByteArray?,
        fallbackExif: Int,
    ): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val exif = if (file != null && file.exists() && file.canRead()) {
                    ExifInterface(file.absolutePath)
                } else if (sourceBytes != null) {
                    ExifInterface(ByteArrayInputStream(sourceBytes))
                } else {
                    null
                }
                val orientation = exif?.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                ) ?: 0
                if (orientation in 1..8) return orientation
            } catch (_: Throwable) {
            }
        }
        return if (fallbackExif in 1..8) fallbackExif else ExifInterface.ORIENTATION_NORMAL
    }

    private fun computeSafeSampleSize(
        croppedW: Int,
        croppedH: Int,
        targetW: Int,
        targetH: Int,
    ): Int {
        var sample = 1
        while (
            (croppedW / (sample * 2)) >= targetW * 2 &&
            (croppedH / (sample * 2)) >= targetH * 2
        ) {
            sample *= 2
        }
        return sample
    }

    private fun applyExifAndRotation(
        raw: Bitmap,
        exifOrientation: Int,
        turns: Int,
    ): Bitmap {
        if ((exifOrientation <= 1 || exifOrientation > 8) && turns == 0) {
            return raw
        }
        val matrix = Matrix()
        when (exifOrientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(270f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postScale(-1f, 1f)
                matrix.postRotate(90f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        }
        if (turns != 0) {
            matrix.postRotate(90f * turns)
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }

    private fun applyShapeClip(
        canvas: Canvas,
        width: Int,
        height: Int,
        cutShape: String,
    ) {
        when (cutShape.lowercase()) {
            "circle" -> {
                val path = Path().apply {
                    addCircle(
                        width / 2f,
                        height / 2f,
                        min(width, height) / 2f,
                        Path.Direction.CW,
                    )
                }
                canvas.clipPath(path)
            }
            "triangle" -> {
                val path = Path().apply {
                    moveTo(width / 2f, 0f)
                    lineTo(width.toFloat(), height.toFloat())
                    lineTo(0f, height.toFloat())
                    close()
                }
                canvas.clipPath(path)
            }
        }
    }

    private fun compressBitmap(
        bitmap: Bitmap,
        format: String,
        quality: Int,
        sizeLimitKb: Int?,
    ): ByteArray? {
        val hasLimit = sizeLimitKb != null && sizeLimitKb > 0
        when (format.uppercase()) {
            "PNG" -> return encodeBitmap(bitmap, Bitmap.CompressFormat.PNG, 100)
            "WEBP" -> {
                if (!hasLimit) {
                    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        // Quality controls compression effort in WEBP_LOSSLESS; 75 keeps lossless output fast.
                        encodeBitmap(bitmap, Bitmap.CompressFormat.WEBP_LOSSLESS, 75)
                    } else {
                        null
                    }
                }
                val lossyFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                return binarySearchCompress(bitmap, lossyFormat, sizeLimitKb!!)
            }
            else -> {
                if (!hasLimit) {
                    return encodeBitmap(bitmap, Bitmap.CompressFormat.JPEG, quality)
                }
                return binarySearchCompress(bitmap, Bitmap.CompressFormat.JPEG, sizeLimitKb!!)
            }
        }
    }

    private fun encodeBitmap(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        quality: Int,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(format, quality.coerceIn(0, 100), out)
        return out.toByteArray()
    }

    private fun binarySearchCompress(
        bitmap: Bitmap,
        format: Bitmap.CompressFormat,
        sizeLimitKb: Int,
    ): ByteArray {
        val limitBytes = sizeLimitKb * 1024
        var low = 1
        var high = 100
        var bestBytes = encodeBitmap(bitmap, format, 1)
        while (low <= high) {
            val mid = (low + high) / 2
            val candidate = encodeBitmap(bitmap, format, mid)
            if (candidate.size <= limitBytes) {
                bestBytes = candidate
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return bestBytes
    }
}
