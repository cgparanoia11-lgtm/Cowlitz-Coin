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
import android.graphics.Paint
import android.graphics.RectF
import android.view.ViewGroup
import android.widget.FrameLayout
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
        @Volatile private var runningService: TikTokScanService? = null
        fun hasActiveProjection(): Boolean = runningService?.projection != null
        private const val CHANNEL_ID = "tiktok_screen_scanner"
        private const val NOTIFICATION_ID = 4201
        private const val FRAME_INTERVAL_MS = 2200L
        private const val ITEM_FRAME_INTERVAL_MS = 700L
        private const val ITEM_CAPTURE_TIMEOUT_MS = 45000L
        private const val ITEM_CAPTURE_WAIT_TIMEOUT_MS = 65000L
        private const val WIN_REARM_MISSES = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var lastFrameAt = 0L
    private var lastItemFrameAt = 0L
    private var lastItemSample: Bitmap? = null
    private var lastItemMotionAt = 0L
    @Volatile private var pendingItemCapture: CompletableDeferred<ByteArray?>? = null
    @Volatile private var itemCaptureStartedAt = 0L
    @Volatile private var itemCaptureWaitsForReveal = false
    @Volatile private var itemCaptureArmed = false
    @Volatile private var itemCaptureSawMotion = false
    @Volatile private var itemCaptureStableFrames = 0
    @Volatile private var itemCaptureLastMotionAt = 0L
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
    private var scanAreaSelector: FrameLayout? = null

    override fun onCreate() {
        super.onCreate()
        runningService = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SHOW_OVERLAY) {
            if (projection == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            trackingActive = false
            showFloatingOverlay()
            refreshOverlayState()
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
            if (!trackingActive || now - lastItemFrameAt < ITEM_FRAME_INTERVAL_MS) {
                reader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            lastItemFrameAt = now
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val frameAreas = cropBottomSaleArea(image)
                if (frameAreas == null) return@setOnImageAvailableListener
                monitorItemPresentation(frameAreas.second, now)
                if (now - lastFrameAt >= FRAME_INTERVAL_MS && processing.compareAndSet(false, true)) {
                    lastFrameAt = now
                    recognizeBottomArea(frameAreas.first)
                } else {
                    frameAreas.first.recycle()
                }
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

    private fun cropBottomSaleArea(image: Image): Pair<Bitmap, Bitmap>? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val paddedWidth = plane.rowStride / pixelStride
        val full = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        full.copyPixelsFromBuffer(buffer)
        // Use the user's saved normalized scan rectangle, mapped to the captured frame.
        val prefs = getSharedPreferences("scan_area", MODE_PRIVATE)
        val savedLeft = prefs.getFloat("left", 0.05f)
        val savedTop = prefs.getFloat("top", 0.58f)
        val savedRight = prefs.getFloat("right", 0.95f)
        val savedBottom = prefs.getFloat("bottom", 0.92f)
        val valid = savedLeft in 0f..0.99f && savedTop in 0f..0.99f &&
            savedRight > savedLeft && savedRight <= 1f &&
            savedBottom > savedTop && savedBottom <= 1f
        val normalized = if (valid) RectF(savedLeft, savedTop, savedRight, savedBottom)
            else RectF(0.05f, 0.58f, 0.95f, 0.92f)
        val left = (normalized.left * image.width).toInt().coerceIn(0, image.width - 1)
        val top = (normalized.top * image.height).toInt().coerceIn(0, image.height - 1)
        val right = (normalized.right * image.width).toInt().coerceIn(left + 1, image.width)
        val bottom = (normalized.bottom * image.height).toInt().coerceIn(top + 1, image.height)
        val crop = Bitmap.createBitmap(full, left, top, right - left, bottom - top)
        // Save a separate crop of the live-video region above the selected sale scan box.
        val itemLeft = (image.width * 0.04f).toInt().coerceIn(0, image.width - 1)
        val itemRight = (image.width * 0.96f).toInt().coerceIn(itemLeft + 1, image.width)
        val itemBottom = maxOf(top, (image.height * 0.55f).toInt()).coerceIn(1, image.height)
        val itemCrop = Bitmap.createBitmap(full, itemLeft, 0, itemRight - itemLeft, itemBottom)
        full.recycle()
        return crop to itemCrop
    }

    private fun recognizeBottomArea(bitmap: Bitmap) {
        recognizer.process(InputImage.fromBitmap(bitmap, 0))
            .addOnSuccessListener { result -> handleRecognizedText(result.text, bitmap) }
            .addOnFailureListener { bitmap.recycle() }
            .addOnCompleteListener { processing.set(false) }
    }

    private fun beginItemCapture(waitForReveal: Boolean): CompletableDeferred<ByteArray?> {
        pendingItemCapture?.complete(null)
        val capture = CompletableDeferred<ByteArray?>()
        pendingItemCapture = capture
        val now = SystemClock.elapsedRealtime()
        itemCaptureWaitsForReveal = waitForReveal
        itemCaptureArmed = !waitForReveal
        itemCaptureStartedAt = if (waitForReveal) 0L else now
        // Never count motion from the wheel spin or the sale screen as the item
        // presentation. For surprise sets, start fresh only after "Item Won".
        itemCaptureSawMotion = false
        itemCaptureStableFrames = 0
        itemCaptureLastMotionAt = 0L
        return capture
    }

    // Motion followed by a short stable period is used as a practical proxy for
    // the streamer moving an item into view and holding it up.
    private fun monitorItemPresentation(bitmap: Bitmap, now: Long) {
        // Compare an 8x8 grid instead of a whole-frame percentage. A presented
        // hand/item changes a connected patch; ticker text and broad flicker are filtered.
        val sample = Bitmap.createScaledBitmap(bitmap, 64, 64, false)
        val previous = lastItemSample
        var largestMotionCluster = 0
        if (previous != null) {
            val before = IntArray(64 * 64)
            val after = IntArray(64 * 64)
            previous.getPixels(before, 0, 64, 0, 0, 64, 64)
            sample.getPixels(after, 0, 64, 0, 0, 64, 64)
            val activeTiles = BooleanArray(64)
            for (tileY in 0 until 8) for (tileX in 0 until 8) {
                var changed = 0
                for (y in tileY * 8 until tileY * 8 + 8) for (x in tileX * 8 until tileX * 8 + 8) {
                    val index = y * 64 + x
                    val a = before[index]
                    val b = after[index]
                    val delta = (kotlin.math.abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) +
                        kotlin.math.abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) +
                        kotlin.math.abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b))) / 3
                    if (delta > 34) changed++
                }
                activeTiles[tileY * 8 + tileX] = changed >= 12
            }
            val visited = BooleanArray(64)
            for (start in 0 until 64) {
                if (!activeTiles[start] || visited[start]) continue
                val queue = java.util.ArrayDeque<Int>()
                queue.add(start)
                visited[start] = true
                var cluster = 0
                while (queue.isNotEmpty()) {
                    val current = queue.removeFirst()
                    cluster++
                    val cx = current % 8
                    val cy = current / 8
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = cx + dx
                        val ny = cy + dy
                        if (nx !in 0..7 || ny !in 0..7) continue
                        val next = ny * 8 + nx
                        if (activeTiles[next] && !visited[next]) {
                            visited[next] = true
                            queue.add(next)
                        }
                    }
                }
                largestMotionCluster = maxOf(largestMotionCluster, cluster)
            }
        }
        previous?.recycle()
        lastItemSample = sample

        val sensitivity = getSharedPreferences("item_capture", MODE_PRIVATE)
            .getFloat("sensitivity", 5f).coerceIn(1f, 10f)
        // 1 = conservative (10 connected tiles); 10 = sensitive (2 connected tiles).
        val requiredTiles = (11f - sensitivity).toInt().coerceIn(2, 10)
        val meaningfulMotion = largestMotionCluster >= requiredTiles && largestMotionCluster <= 48

        val capture = pendingItemCapture
        if (capture != null && itemCaptureArmed) {
            if (now - itemCaptureStartedAt >= ITEM_CAPTURE_TIMEOUT_MS) {
                capture.complete(null)
                pendingItemCapture = null
                return
            }
            if (meaningfulMotion) {
                itemCaptureSawMotion = true
                itemCaptureLastMotionAt = now
                itemCaptureStableFrames = 0
            } else if (itemCaptureSawMotion && now - itemCaptureLastMotionAt >= 900L) {
                itemCaptureStableFrames++
                if (itemCaptureStableFrames >= 2 && now - itemCaptureStartedAt >= 2200L) {
                    val output = ByteArrayOutputStream()
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, output)
                    capture.complete(output.toByteArray())
                    pendingItemCapture = null
                }
            }
        }
        if (meaningfulMotion) lastItemMotionAt = now
    }

    private fun handleRecognizedText(rawText: String, bitmap: Bitmap) {
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
        val normalized = lines.joinToString(" ").lowercase(Locale.US).replace(Regex("\\s+"), " ").trim()

        // The wheel's final "Item Won" result is the presentation trigger for
        // surprise sets. Handle it before the sale latch check because the original
        // winning-bid event has already been recorded.
        val itemWonReveal = Regex("""(?i)\\b(?:item\\s+won|you\\s+won|won\\s+item)\\b""")
            .containsMatchIn(normalized)
        if (itemWonReveal && pendingItemCapture != null && itemCaptureWaitsForReveal && !itemCaptureArmed) {
            val now = SystemClock.elapsedRealtime()
            itemCaptureWaitsForReveal = false
            itemCaptureArmed = true
            itemCaptureStartedAt = now
            itemCaptureSawMotion = false
            itemCaptureStableFrames = 0
            itemCaptureLastMotionAt = 0L
            lastItemMotionAt = 0L
        }

        // Raw OCR stays internal; unrelated TikTok text is never shown in the overlay.

        // Be permissive at the detection stage. This is a viewer-side sales log:
        // uncertain events go to Pending Review rather than being silently discarded.
        val hasSaleMarker = Regex("""\bwon\b""").containsMatchIn(normalized) ||
            normalized.contains("winning bid") ||
            normalized.contains("winning bidder") ||
            Regex("""\bwinner\b""").containsMatchIn(normalized) ||
            normalized.contains("auction ended") ||
            normalized.contains("sold to") ||
            normalized.contains("won by") ||
            normalized.contains("order failed") ||
            normalized.contains("payment failed") ||
            normalized.contains("failed order") ||
            normalized.contains("cancelled") ||
            normalized.contains("canceled") ||
            normalized.contains("declined")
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

        val failedOrder = listOf("order failed", "payment failed", "failed order", "cancelled", "canceled", "declined")
            .any { normalized.contains(it) }
        val completedSale = Regex("""\bwon\b""").containsMatchIn(normalized) ||
            normalized.contains("winning bid") || normalized.contains("winning bidder") ||
            Regex("""\bwinner\b""").containsMatchIn(normalized) ||
            normalized.contains("auction ended") || normalized.contains("sold to") || normalized.contains("won by")
        val shippingLine = Regex("""(?i)shipping|ship cost|shipping fee|postage|delivery fee""")
        val priceLine = lines.firstOrNull { line ->
            !shippingLine.containsMatchIn(line) && Regex("""\$\s?\d""").containsMatchIn(line)
        }
        val priceMatch = priceLine?.let { Regex("""\$\s?\d+(?:,\d{3})*(?:\.\d{2})?""").find(it) }
        val cents = priceMatch?.value?.replace("$", "")?.replace(",", "")?.trim()
            ?.toBigDecimalOrNull()?.movePointRight(2)
            ?.setScale(0, java.math.RoundingMode.HALF_UP)?.toLong()
            ?.takeIf { it > 0 } ?: 0L

        winEventLatched = true
        val excludedPhrases = listOf(
            "buyer", "winner", "winning bid", "winning bidder", "auction ended",
            "surprise set", "assigned item", "item revealed", "shipping", "postage",
            "delivery fee", "order failed", "payment failed", "cancelled", "canceled",
            "declined", "sold to", "won by", "remaining", "username", "tiktok"
        )
        val description = lines.firstOrNull { line ->
            val lower = line.lowercase(Locale.US)
            line.length >= 3 && !Regex("""\$\s?\d""").containsMatchIn(line) &&
                excludedPhrases.none { lower.contains(it) } &&
                !listOf("winning", "auction", "bid").any { lower.contains(it) }
        }?.take(120) ?: "Item not identified"
        val labeledBuyer = Regex("""(?i)(?:winning bidder|winner|won by|sold to|buyer)\s*(?:is\s+)?[:\-]?\s*@?([A-Za-z0-9_.]{2,32})""")
            .find(rawText)?.groupValues?.getOrNull(1)?.trim()
        val taggedBuyer = Regex("""@([A-Za-z0-9_.]{2,32})""").find(rawText)?.groupValues?.getOrNull(1)
        val buyer = (labeledBuyer ?: taggedBuyer).orEmpty().take(40)
        val saleType = if (normalized.contains("surprise set") || normalized.contains("item revealed") || normalized.contains("assigned item")) "SURPRISE_SET" else "REGULAR_AUCTION"
        val eventIdentity = cents.toString() + "|" + buyer.lowercase(Locale.US) + "|" + System.currentTimeMillis()
        val detectionKey = MessageDigest.getInstance("SHA-256")
            .digest(eventIdentity.toByteArray())
            .joinToString("") { "%02x".format(it) }

        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, output)
        bitmap.recycle()
        val screenshotBytes = output.toByteArray()
        // Regular auctions can begin looking for the item immediately. Surprise
        // sets wait for the wheel's explicit "Item Won" result before monitoring
        // presentation motion, so wheel animation cannot trigger the photo.
        val itemCapture = beginItemCapture(waitForReveal = saleType == "SURPRISE_SET")

        // Display only the sale fields, never the raw OCR transcript.
        Handler(mainLooper).post {
            val displayFields = listOf(
                buyer.takeIf { it.isNotBlank() },
                description.takeIf { it != "Item not identified" },
                cents.takeIf { it > 0L }?.let { moneyText(it) }
            ).filterNotNull()
            overlayLog?.text = displayFields.joinToString(" • ").ifBlank { "Sale needs review" }
        }

        scope.launch {
            val dao = CowlitzDatabase.get(applicationContext).dao()
            val inserted = dao.registerDetection(DetectionRecord(detectionKey = detectionKey))
            if (inserted == -1L) return@launch
            val sessionId = dao.getActiveSession()?.id ?: "session_initial"
            val directory = File(filesDir, "sale-captures").apply { mkdirs() }
            val filename = "tiktok_" + System.currentTimeMillis() + "_" + detectionKey.take(8) + ".jpg"
            val screenshot = File(directory, filename)
            withContext(Dispatchers.IO) { screenshot.writeBytes(screenshotBytes) }
            // Buyer and item are optional when the completed marker and winning price are clear.
            val needsReview = failedOrder || !completedSale || cents <= 0L
            if (needsReview) {
                val pendingId = dao.addPendingSale(
                    PendingSale(
                        description = description,
                        buyer = buyer,
                        platform = "TikTok",
                        soldPriceCents = cents,
                        sourceNote = when {
                            failedOrder -> "Order failed or was declined"
                            !completedSale -> "Sale completion could not be confirmed"
                            buyer.isBlank() -> "Buyer could not be identified"
                            else -> "Winning price could not be identified"
                        },
                        screenshotPath = screenshot.absolutePath,
                        itemScreenshotPath = null,
                        detectionKey = detectionKey,
                        saleType = saleType,
                        sessionId = sessionId
                    )
                )
                val itemBytes = withTimeoutOrNull(ITEM_CAPTURE_WAIT_TIMEOUT_MS) { itemCapture.await() }
                if (itemBytes != null) {
                    val itemFile = File(directory, "item_" + System.currentTimeMillis() + "_" + detectionKey.take(8) + ".jpg")
                    withContext(Dispatchers.IO) { itemFile.writeBytes(itemBytes) }
                    dao.updatePendingSaleItemScreenshotPath(pendingId, itemFile.absolutePath)
                }
            } else {
                val saleId = dao.addSale(
                    com.cowlitzcoin.app.data.Sale(
                        description = description,
                        buyer = buyer,
                        platform = "TikTok",
                        soldPriceCents = cents,
                        saleType = saleType,
                        screenshotPath = screenshot.absolutePath,
                        itemScreenshotPath = null,
                        sessionId = sessionId
                    )
                )
                val itemBytes = withTimeoutOrNull(ITEM_CAPTURE_TIMEOUT_MS) { itemCapture.await() }
                if (itemBytes != null) {
                    val itemFile = File(directory, "item_" + System.currentTimeMillis() + "_" + detectionKey.take(8) + ".jpg")
                    withContext(Dispatchers.IO) { itemFile.writeBytes(itemBytes) }
                    dao.updateSaleItemScreenshotPath(saleId, itemFile.absolutePath)
                }
            }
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
            maxLines = 2
        }
        controls.addView(startButton, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            marginEnd = dp(5)
        })
        controls.addView(stopButton, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            marginStart = dp(5)
        })
        val areaButton = controlButton("SET SCAN AREA", Color.rgb(45, 105, 155)) {
            showScanAreaSelector()
        }
        val closeButton = controlButton("CLOSE OVERLAY", Color.rgb(105, 75, 75)) {
            // Hide only the floating controls. Keep MediaProjection and this foreground
            // service alive so the app can reopen the overlay without asking for capture again.
            trackingActive = false
            hideFloatingOverlay()
            val launch = packageManager.getLaunchIntentForPackage(packageName)
            launch?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (launch != null) startActivity(launch)
        }
        root.addView(header)
        root.addView(controls)
        root.addView(areaButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
            topMargin = dp(6)
        })
        root.addView(closeButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
            topMargin = dp(6)
        })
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
                    Handler(mainLooper).post {
                        pendingOverlayCount = entries.size
                        refreshOverlayState()
                    }
                }
            }
        } catch (_: Exception) {
            overlayRoot = null
        }
    }

    private fun showScanAreaSelector() {
        if (scanAreaSelector != null || overlayManager == null) return
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val prefs = getSharedPreferences("scan_area", MODE_PRIVATE)
        val screenWidth = resources.displayMetrics.widthPixels.toFloat()
        val screenHeight = resources.displayMetrics.heightPixels.toFloat()
        val initial = RectF(0f, 0f, screenWidth, screenHeight)
        val selector = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val selection = ScanAreaSelectionView(this, initial, dp(120))
        selector.addView(selection, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 31, 36))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(82, 190, 130))
            }
        }
        val instructions = TextView(this).apply {
            text = "Drag box to move • drag corners to resize"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(4), 0, dp(8), 0)
        }
        val done = TextView(this).apply {
            text = "DONE"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(35, 135, 75))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener {
                val selectorWidth = selection.width.toFloat()
                val selectorHeight = selection.height.toFloat()
                if (selectorWidth <= 0f || selectorHeight <= 0f) {
                    overlayLog?.text = "Scan area wasn't saved. Please try again."
                    return@setOnClickListener
                }
                val r = selection.bounds()
                val left = (r.left / selectorWidth).coerceIn(0f, 1f)
                val top = (r.top / selectorHeight).coerceIn(0f, 1f)
                val right = (r.right / selectorWidth).coerceIn(0f, 1f)
                val bottom = (r.bottom / selectorHeight).coerceIn(0f, 1f)
                val saved = prefs.edit().putFloat("left", left).putFloat("top", top)
                    .putFloat("right", right).putFloat("bottom", bottom).commit()
                if (!saved || right <= left || bottom <= top) {
                    overlayLog?.text = "Scan area wasn't saved. Please try again."
                    return@setOnClickListener
                }
                overlayManager?.removeView(selector)
                scanAreaSelector = null
                overlayLog?.text = "Scan area saved and locked to the green box."
            }
        }
        val cancel = TextView(this).apply {
            text = "CANCEL"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(8), dp(9), dp(8), dp(9))
            setOnClickListener {
                overlayManager?.removeView(selector)
                scanAreaSelector = null
            }
        }
        toolbar.addView(instructions, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(cancel)
        toolbar.addView(done)
        selector.addView(toolbar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP
        ).apply { setMargins(dp(8), dp(34), dp(8), 0) })
        selector.post {
            val w = selection.width.toFloat()
            val h = selection.height.toFloat()
            if (w > 0f && h > 0f) {
                val l = prefs.getFloat("left", 0.05f).coerceIn(0f, 0.99f)
                val t = prefs.getFloat("top", 0.58f).coerceIn(0f, 0.99f)
                val r = prefs.getFloat("right", 0.95f).coerceIn(l + 0.01f, 1f)
                val b = prefs.getFloat("bottom", 0.92f).coerceIn(t + 0.01f, 1f)
                selection.setBounds(RectF(l * w, t * h, r * w, b * h))
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            overlayManager?.addView(selector, params)
            scanAreaSelector = selector
        } catch (_: Exception) {
            scanAreaSelector = null
            overlayLog?.text = "Couldn't open scan area selector."
        }
    }

    private class ScanAreaSelectionView(
        context: android.content.Context,
        initial: RectF,
        private val minimumSize: Int
    ) : View(context) {
        private val area = RectF(initial)
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(55, 0, 0, 0) }
        private val boxFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(45, 70, 210, 135) }
        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(70, 230, 145); style = Paint.Style.STROKE; strokeWidth = 4f
        }
        private val handles = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private var mode = 0
        private var lastX = 0f
        private var lastY = 0f
        private val handleRadius = 34f

        fun bounds(): RectF = RectF(area)

        fun setBounds(bounds: RectF) {
            area.set(
                bounds.left.coerceIn(0f, width.toFloat()),
                bounds.top.coerceIn(0f, height.toFloat()),
                bounds.right.coerceIn(0f, width.toFloat()),
                bounds.bottom.coerceIn(0f, height.toFloat())
            )
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fill)
            canvas.drawRect(area, boxFill)
            canvas.drawRect(area, border)
            val points = arrayOf(
                area.left to area.top, area.right to area.top,
                area.left to area.bottom, area.right to area.bottom
            )
            points.forEach { (x, y) -> canvas.drawCircle(x, y, handleRadius / 2f, handles) }
            val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; textSize = 34f; typeface = Typeface.DEFAULT_BOLD
            }
            canvas.drawText("SCAN AREA", area.left + 12f, (area.top + 42f).coerceAtMost(area.bottom - 8f), label)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x; lastY = event.y
                    val corners = arrayOf(
                        area.left to area.top, area.right to area.top,
                        area.left to area.bottom, area.right to area.bottom
                    )
                    mode = corners.indexOfFirst { (x, y) ->
                        kotlin.math.hypot(event.x - x, event.y - y) <= handleRadius
                    }.let { if (it >= 0) it + 1 else if (area.contains(event.x, event.y)) 5 else 0 }
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    when (mode) {
                        1 -> { area.left = (area.left + dx).coerceAtMost(area.right - minimumSize); area.top = (area.top + dy).coerceAtMost(area.bottom - minimumSize) }
                        2 -> { area.right = (area.right + dx).coerceAtLeast(area.left + minimumSize); area.top = (area.top + dy).coerceAtMost(area.bottom - minimumSize) }
                        3 -> { area.left = (area.left + dx).coerceAtMost(area.right - minimumSize); area.bottom = (area.bottom + dy).coerceAtLeast(area.top + minimumSize) }
                        4 -> { area.right = (area.right + dx).coerceAtLeast(area.left + minimumSize); area.bottom = (area.bottom + dy).coerceAtLeast(area.top + minimumSize) }
                        5 -> {
                            val w = area.width(); val h = area.height()
                            val l = (area.left + dx).coerceIn(0f, width - w)
                            val t = (area.top + dy).coerceIn(0f, height - h)
                            area.set(l, t, l + w, t + h)
                        }
                    }
                    lastX = event.x; lastY = event.y
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { mode = 0; return true }
            }
            return true
        }
    }

    private fun refreshOverlayState() {
        val state = if (trackingActive) "SCANNING" else "SCANNER OFF"
        overlayHeader?.text = "● Cowlitz Coin  •  $state"
    }

    private fun moneyText(cents: Long): String =
        java.text.NumberFormat.getCurrencyInstance(Locale.US).format(cents / 100.0)

    private fun hideFloatingOverlay() {
        scanAreaSelector?.let { view -> runCatching { overlayManager?.removeView(view) } }
        scanAreaSelector = null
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
        if (runningService === this) runningService = null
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
