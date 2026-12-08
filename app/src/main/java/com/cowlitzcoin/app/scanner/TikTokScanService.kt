package com.cowlitzcoin.app.scanner

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.cowlitzcoin.app.data.CowlitzDatabase
import com.cowlitzcoin.app.data.DetectionRecord
import com.cowlitzcoin.app.data.PendingSale
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class TikTokScanService : Service() {
    companion object {
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        const val ACTION_SHOW_OVERLAY = "com.cowlitzcoin.app.SHOW_OVERLAY"
        const val ACTION_START_SCANNING = "com.cowlitzcoin.app.START_SCANNING"
        private const val CHANNEL_ID = "tiktok_screen_scanner"
        private const val NOTIFICATION_ID = 4201
        private const val FRAME_INTERVAL_MS = 2200L
        private const val WIN_REARM_MISSES = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var lastFrameAt = 0L
    private val processing = AtomicBoolean(false)
    private var winEventLatched = false
    private var consecutiveNoWinScans = 0
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var overlayManager: WindowManager? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayHeader: TextView? = null
    private var overlayLog: TextView? = null
    private var overlayExpanded = true
    private var trackingActive = false
    private var pendingOverlayCount = 0
    private var overlayParams: WindowManager.LayoutParams? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHOW_OVERLAY) {
            showFloatingOverlay()
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START_SCANNING) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode == 0 || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Cowlitz Coin is scanning TikTok")
            .setContentText("Screen capture is ready. Use Start or Stop in the floating overlay to control scanning.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        try {
            trackingActive = false
            beginProjection(resultCode, resultData)
            showFloatingOverlay()
            refreshOverlayState()
        } catch (_: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun beginProjection(resultCode: Int, data: Intent) {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val activeProjection = manager.getMediaProjection(resultCode, data)
        projection = activeProjection
        activeProjection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(mainLooper))

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        workerThread = HandlerThread("CowlitzTikTokFrameReader").also { it.start() }
        workerHandler = Handler(workerThread!!.looper)
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader?.setOnImageAvailableListener({ reader ->
            val now = SystemClock.elapsedRealtime()
            if (!trackingActive || now - lastFrameAt < FRAME_INTERVAL_MS || !processing.compareAndSet(false, true)) {
                reader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            lastFrameAt = now
            val image = reader.acquireLatestImage()
            if (image == null) {
                processing.set(false)
                return@setOnImageAvailableListener
            }
            try {
                val saleArea = cropBottomSaleArea(image)
                if (saleArea == null) processing.set(false) else recognizeBottomArea(saleArea)
            } catch (_: Exception) {
                processing.set(false)
            } finally {
                image.close()
            }
        }, workerHandler)

        virtualDisplay = activeProjection.createVirtualDisplay(
            "CowlitzCoinTikTokScanner", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, workerHandler
        )
    }

    private fun cropBottomSaleArea(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val paddedWidth = plane.rowStride / pixelStride
        val full = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        full.copyPixelsFromBuffer(buffer)
        // TikTok's viewer-side auction result and Surprise Set reveal appear in the lower LIVE interface.
        // Scan the lower third rather than a tiny strip fixed to the physical bottom edge.
        val cropHeight = (image.height * 0.34f).toInt().coerceIn(1, image.height)
        val top = image.height - cropHeight
        val crop = Bitmap.createBitmap(full, 0, top, image.width, cropHeight)
        full.recycle()
        return crop
    }

    private fun recognizeBottomArea(bitmap: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result -> handleRecognizedText(result.text, bitmap) }
            .addOnFailureListener { bitmap.recycle() }
            .addOnCompleteListener { processing.set(false) }
    }

    private fun handleRecognizedText(rawText: String, bitmap: Bitmap) {
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
        val normalized = lines.joinToString(" ").lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()

        // Show what OCR actually sees so a blank crop/capture failure is immediately visible.
        Handler(mainLooper).post {
            overlayLog?.text = if (normalized.isBlank()) {
                "OCR: no text found in scan area."
            } else {
                "OCR: " + normalized.take(220)
            }
        }

        // Be permissive at the detection stage. This is a viewer-side sales log:
        // uncertain events go to Pending Review rather than being silently discarded.
        val hasSaleMarker = Regex("""\\bwon\\b""").containsMatchIn(normalized) ||
            normalized.contains("winning bid") ||
            normalized.contains("winning bidder") ||
            Regex("""\\bwinner\\b""").containsMatchIn(normalized) ||
            normalized.contains("auction ended") ||
            normalized.contains("sold to") ||
            normalized.contains("won by") ||
            normalized.contains("surprise set") ||
            normalized.contains("item revealed") ||
            normalized.contains("assigned item")
        if (!hasSaleMarker) {
            consecutiveNoWinScans++
            if (consecutiveNoWinScans >= WIN_REARM_MISSES) winEventLatched = false
            bitmap.recycle()
            return
        }
        consecutiveNoWinScans = 0
        if (winEventLatched) {
            bitmap.recycle()
            return
        }

        val priceMatch = Regex("""\\$\\s?\\d{1,3}(?:,\\d{3})*(?:\\.\\d{2})?""").find(normalized)
        val cents = priceMatch?.value?.replace("$", "")?.replace(",", "")?.trim()
            ?.toBigDecimalOrNull()?.movePointRight(2)
            ?.setScale(0, java.math.RoundingMode.HALF_UP)?.toLong()
            ?.takeIf { it > 0 } ?: 0L

        winEventLatched = true
        val excluded = listOf(
            "buyer", "winner", "winning bid", "winning bidder", "auction ended",
            "surprise set", "assigned item", "item revealed", "sold to", "won by"
        )
        val description = lines.firstOrNull { line ->
            line.length >= 3 && !Regex("""\\$\\s?\\d""").containsMatchIn(line) &&
                excluded.none { line.lowercase(Locale.US).contains(it) } &&
                !line.lowercase(Locale.US).contains("remaining")
        }?.take(120) ?: if (normalized.contains("surprise set")) "Surprise Set — item needs review" else "TikTok auction — item needs review"
        val buyer = Regex("""(?i)(?:winning bidder|winner|won by|sold to|buyer)\\s*(?:is\\s+)?[:\\-]?\\s*@?([A-Za-z0-9_.]{2,32})""")
            .find(rawText)?.groupValues?.getOrNull(1)?.trim()?.take(40).orEmpty()
        val saleType = if (normalized.contains("surprise set") || normalized.contains("item revealed") || normalized.contains("assigned item")) "SURPRISE_SET" else "REGULAR_AUCTION"
        val eventIdentity = cents.toString() + "|" + description.lowercase(Locale.US) + "|" + System.currentTimeMillis()
        val detectionKey = MessageDigest.getInstance("SHA-256")
            .digest(eventIdentity.toByteArray())
            .joinToString("") { "%02x".format(it) }

        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
        bitmap.recycle()
        val screenshotBytes = output.toByteArray()

        scope.launch {
            val dao = CowlitzDatabase.get(applicationContext).dao()
            val inserted = dao.registerDetection(DetectionRecord(detectionKey = detectionKey))
            if (inserted == -1L) return@launch
            val directory = File(filesDir, "sale-captures").apply { mkdirs() }
            val filename = "tiktok_" + System.currentTimeMillis() + "_" + detectionKey.take(8) + ".jpg"
            val screenshot = File(directory, filename)
            withContext(Dispatchers.IO) { screenshot.writeBytes(screenshotBytes) }
            dao.addPendingSale(
                PendingSale(
                    description = description,
                    buyer = buyer,
                    platform = "TikTok",
                    soldPriceCents = cents,
                    sourceNote = if (cents == 0L) "Price not detected — enter it during review" else "Viewer-side TikTok sale event",
                    screenshotPath = screenshot.absolutePath,
                    detectionKey = detectionKey,
                    saleType = saleType
                )
            )
        }
    }

    private fun showFloatingOverlay() {
        if (!Settings.canDrawOverlays(this) || overlayRoot != null) return
        overlayManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 31, 36))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(82, 190, 130))
            }
        }
        val header = TextView(this).apply {
            text = "● Cowlitz Coin  •  SCANNING"
            setTextColor(Color.rgb(135, 235, 170))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(5))
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun controlButton(label: String, color: Int, action: () -> Unit): TextView =
            TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = GradientDrawable().apply {
                    setColor(color)
                    cornerRadius = dp(8).toFloat()
                }
                setOnClickListener { action() }
            }
        val startButton = controlButton("START", Color.rgb(35, 135, 75)) {
            trackingActive = true
            refreshOverlayState()
        }
        val stopButton = controlButton("STOP", Color.rgb(170, 55, 55)) {
            trackingActive = false
            refreshOverlayState()
        }
        val log = TextView(this).apply {
            text = "Scanning is off. Tap START when ready."
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 5
        }
        controls.addView(startButton, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            marginEnd = dp(5)
        })
        controls.addView(stopButton, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            marginStart = dp(5)
        })
        root.addView(header)
        root.addView(controls)
        root.addView(log)
        val params = WindowManager.LayoutParams(
            dp(220), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(10)
            y = dp(130)
        }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        header.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y; moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(5)) moved = true
                    params.x = (startX - dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(0)
                    runCatching { overlayManager?.updateViewLayout(root, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        overlayExpanded = !overlayExpanded
                        log.visibility = if (overlayExpanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> true
            }
        }
        root.setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (launch != null) startActivity(launch)
        }
        try {
            overlayManager?.addView(root, params)
            overlayRoot = root
            overlayHeader = header
            overlayLog = log
            refreshOverlayState()
            scope.launch {
                CowlitzDatabase.get(applicationContext).dao().observePendingSales().collect { entries ->
                    val latest = entries.take(3).joinToString("\\n") { item ->
                        val label = item.description.take(26)
                        "$label  ${moneyText(item.soldPriceCents)}"
                    }.ifBlank { "Waiting for possible sales…" }
                    Handler(mainLooper).post {
                        pendingOverlayCount = entries.size
                        refreshOverlayState()
                        overlayLog?.text = latest
                    }
                }
            }
        } catch (_: Exception) {
            overlayRoot = null
        }
    }

    private fun refreshOverlayState() {
        val state = if (trackingActive) "SCANNING" else "SCANNER OFF"
        overlayHeader?.text = "● Cowlitz Coin  •  $state  •  $pendingOverlayCount pending"
    }

    private fun moneyText(cents: Long): String =
        java.text.NumberFormat.getCurrencyInstance(Locale.US).format(cents / 100.0)

    private fun hideFloatingOverlay() {
        overlayRoot?.let { view -> runCatching { overlayManager?.removeView(view) } }
        overlayRoot = null
        overlayHeader = null
        overlayLog = null
        overlayManager = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "TikTok screen scanner", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        hideFloatingOverlay()
        virtualDisplay?.release()
        imageReader?.close()
        projection?.stop()
        workerThread?.quitSafely()
        recognizer.close()
        scope.cancel()
        super.onDestroy()
    }
}
