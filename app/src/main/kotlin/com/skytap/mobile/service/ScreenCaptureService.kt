package com.skytap.mobile.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import com.skytap.core.model.RectPx
import com.skytap.mobile.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference

/**
 * Encoded screen capture frame paired with its exact JPEG pixel dimensions,
 * enabling accurate model-space to physical-screen coordinate scaling.
 */
data class CapturedFrame(
    val base64: String,
    val width: Int,
    val height: Int
)

/**
 * Foreground MediaProjection service capturing downscaled JPEG screen frames.
 * - Change-gated: skips redundant re-encoding when pixels match the previous sample.
 * - Privacy blackout: paints solid black rectangles over every password field before encoding,
 *   and refuses to return any frame when a password manager is foregrounded.
 */
class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth: Int = 720
    private var captureHeight: Int = 1280
    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400
    private var densityDpi: Int = DisplayMetrics.DENSITY_DEFAULT

    private var lastFrameSampleHash: Long = 0L
    private var lastCapturedFrame: CapturedFrame? = null
    private var lastFrameMaxLongEdge: Int = 1080
    private var lastFrameQuality: Int = 78

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instanceRef = WeakReference(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        // Validate projection consent BEFORE calling startForeground with MEDIA_PROJECTION type
        if (resultCode != Activity.RESULT_OK || data == null) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_capture_title))
            .setContentText(getString(R.string.notif_capture_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()

        val fgsStarted = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        }.isSuccess

        if (!fgsStarted || !startProjection(resultCode, data)) {
            teardown()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun startProjection(resultCode: Int, data: Intent): Boolean {
        teardown()

        val (w, h, dpi) = resolveDisplayMetrics()
        screenWidth = w
        screenHeight = h
        densityDpi = dpi
        computeCaptureSize(w, h)

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull()
            ?: return false

        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                teardown()
                stopSelf()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    resizeCapture(width, height)
                }
            }
        }, null)

        val created = runCatching {
            val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                "SkyTapCapture",
                captureWidth,
                captureHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
        }.isSuccess

        if (!created) {
            teardown()
            return false
        }

        _isCapturing.value = true
        return true
    }

    @Synchronized
    private fun resizeCapture(newWidth: Int, newHeight: Int) {
        val vd = virtualDisplay ?: return
        screenWidth = newWidth.coerceAtLeast(320)
        screenHeight = newHeight.coerceAtLeast(320)
        computeCaptureSize(screenWidth, screenHeight)

        val oldReader = imageReader
        runCatching {
            val newReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            vd.resize(captureWidth, captureHeight, densityDpi)
            vd.surface = newReader.surface
            imageReader = newReader
            lastCapturedFrame = null
            lastFrameSampleHash = 0L
            oldReader?.close()
        }
    }

    private fun resolveDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            val dpi = resources.configuration.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_LOW)
            return Triple(
                bounds.width().coerceAtLeast(320),
                bounds.height().coerceAtLeast(320),
                dpi
            )
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return Triple(
            metrics.widthPixels.coerceAtLeast(320),
            metrics.heightPixels.coerceAtLeast(320),
            metrics.densityDpi.coerceAtLeast(DisplayMetrics.DENSITY_LOW)
        )
    }

    private fun computeCaptureSize(w: Int, h: Int) {
        // Downscale so long edge <= 1080 px (fast multimodal inference & low RAM)
        val scale = (1080f / maxOf(w, h)).coerceAtMost(1f)
        captureWidth = (w * scale).toInt().coerceAtLeast(320)
        captureHeight = (h * scale).toInt().coerceAtLeast(320)
    }

    /**
     * Grab latest screen frame, blackout password fields, optionally downscale to [maxLongEdge],
     * and return a [CapturedFrame] containing JPEG base64 plus exact encoded pixel dimensions.
     * Returns null if a password manager is foregrounded or projection isn't active.
     */
    @Synchronized
    fun captureJpegFrame(
        passwordBounds: List<RectPx> = emptyList(),
        maxLongEdge: Int = 1080,
        quality: Int = 78,
        isPasswordManagerForeground: Boolean = false
    ): CapturedFrame? {
        if (isPasswordManagerForeground) return null
        val reader = imageReader ?: return null
        val clampedMaxEdge = maxLongEdge.coerceAtLeast(320)
        val clampedQuality = quality.coerceIn(30, 95)

        val image = runCatching { reader.acquireLatestImage() }.getOrNull()
        if (image == null) {
            // Never return a stale cached frame when password fields are present or params changed
            val cached = lastCapturedFrame
            return if (
                passwordBounds.isEmpty() &&
                cached != null &&
                lastFrameMaxLongEdge == clampedMaxEdge &&
                lastFrameQuality == clampedQuality
            ) {
                cached
            } else {
                null
            }
        }

        var rawBitmap: Bitmap? = null
        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val imgWidth = image.width
            val imgHeight = image.height
            if (imgWidth <= 0 || imgHeight <= 0) return null

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            if (pixelStride <= 0) return null
            val rowStride = plane.rowStride
            val rowPadding = (rowStride - pixelStride * imgWidth).coerceAtLeast(0)

            val workingBitmap: Bitmap
            if (rowPadding == 0) {
                rawBitmap = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
                rawBitmap.copyPixelsFromBuffer(buffer)
                workingBitmap = rawBitmap
            } else {
                rawBitmap = Bitmap.createBitmap(
                    imgWidth + rowPadding / pixelStride,
                    imgHeight,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                cropped = Bitmap.createBitmap(rawBitmap, 0, 0, imgWidth, imgHeight)
                rawBitmap.recycle()
                rawBitmap = null
                workingBitmap = cropped
            }

            // Blackout every detected password field BEFORE hashing or JPEG encoding
            if (passwordBounds.isNotEmpty()) {
                val canvas = Canvas(workingBitmap)
                val paint = Paint().apply {
                    color = Color.BLACK
                    style = Paint.Style.FILL
                }
                val sx = imgWidth.toFloat() / screenWidth.coerceAtLeast(1).toFloat()
                val sy = imgHeight.toFloat() / screenHeight.coerceAtLeast(1).toFloat()
                for (box in passwordBounds) {
                    canvas.drawRect(
                        box.left * sx,
                        box.top * sy,
                        box.right * sx,
                        box.bottom * sy,
                        paint
                    )
                }
            }

            val sampleHash = computeSampleHash(workingBitmap)
            val cached = lastCapturedFrame
            if (
                passwordBounds.isEmpty() &&
                sampleHash == lastFrameSampleHash &&
                cached != null &&
                lastFrameMaxLongEdge == clampedMaxEdge &&
                lastFrameQuality == clampedQuality
            ) {
                return cached
            }

            val longEdge = maxOf(workingBitmap.width, workingBitmap.height)
            val finalBitmap = if (longEdge > clampedMaxEdge) {
                val scale = clampedMaxEdge.toFloat() / longEdge.toFloat()
                val targetW = (workingBitmap.width * scale).toInt().coerceAtLeast(1)
                val targetH = (workingBitmap.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(workingBitmap, targetW, targetH, true).also {
                    scaled = it
                }
            } else {
                workingBitmap
            }

            val out = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)

            val frame = CapturedFrame(
                base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                width = finalBitmap.width,
                height = finalBitmap.height
            )
            if (passwordBounds.isEmpty()) {
                lastFrameSampleHash = sampleHash
                lastCapturedFrame = frame
                lastFrameMaxLongEdge = clampedMaxEdge
                lastFrameQuality = clampedQuality
            } else {
                // Never cache frames from password screens as unmasked fallback
                lastFrameSampleHash = 0L
                lastCapturedFrame = null
            }
            return frame
        } finally {
            if (scaled != null && !scaled!!.isRecycled) scaled!!.recycle()
            if (cropped != null && !cropped.isRecycled) cropped.recycle()
            if (rawBitmap != null && !rawBitmap.isRecycled) rawBitmap.recycle()
            image.close()
        }
    }

    /**
     * Backwards-compatible wrapper returning only the JPEG base64 string.
     */
    @Synchronized
    fun captureJpegBase64(
        passwordBounds: List<RectPx>,
        isPasswordManagerForeground: Boolean
    ): String? = captureJpegFrame(
        passwordBounds = passwordBounds,
        maxLongEdge = 1080,
        quality = 78,
        isPasswordManagerForeground = isPasswordManagerForeground
    )?.base64

    private fun computeSampleHash(bmp: Bitmap): Long {
        var h = 1125899906842597L
        val stepX = (bmp.width / 16).coerceAtLeast(1)
        val stepY = (bmp.height / 24).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                h = 31L * h + bmp.getPixel(x, y).toLong()
                x += stepX
            }
            y += stepY
        }
        return h
    }

    @Synchronized
    private fun teardown() {
        _isCapturing.value = false
        lastCapturedFrame = null
        lastFrameSampleHash = 0L
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        val projection = mediaProjection
        mediaProjection = null
        runCatching { projection?.stop() }
    }

    override fun onDestroy() {
        teardown()
        instanceRef = WeakReference(null)
        super.onDestroy()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SkyTap Screen Vision",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Captures downscaled screen frames for SkyTap AI planning"
        }
        mgr.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "skytap_capture_channel"
        const val NOTIFICATION_ID = 4102
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val ACTION_STOP = "com.skytap.mobile.STOP_CAPTURE"

        @Volatile
        private var instanceRef = WeakReference<ScreenCaptureService>(null)

        private val _isCapturing = MutableStateFlow(false)
        val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        fun current(): ScreenCaptureService? = instanceRef.get()

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }
    }
}
