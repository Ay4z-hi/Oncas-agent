package com.ahian.agent.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import com.ahian.agent.data.AppSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Untouchable overlay: a thin ring around the front camera, a 50% opacity caption of what
 * Ahian says, and a virtual mouse pointer that follows Ahian's taps.
 *
 * The window is FLAG_NOT_TOUCHABLE, so every touch goes straight to the app underneath.
 * Every view update and every animator runs on the main looper.
 */
class AhianOverlayService : Service() {

    enum class Status { IDLE, LISTENING, THINKING, SPEAKING }

    private lateinit var windowManager: WindowManager
    private var overlayView: AhianOverlayView? = null
    private val handler = Handler(Looper.getMainLooper())

    /** True only between beginSession() and the end of a command. */
    @Volatile
    private var sessionActive = false

    private val idleFade = Runnable {
        overlayView?.fadeRingOut()
        overlayView?.fadeCaptionOut()
    }
    private val sessionFade = Runnable {
        sessionActive = false
        overlayView?.fadeCursorOut()
        overlayView?.fadeRingOut()
        overlayView?.fadeCaptionOut()
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        addOverlay()
        if (intent?.action == ACTION_PREVIEW) handler.postDelayed({ preview() }, 120L)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        overlayView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        overlayView = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ window

    private fun addOverlay() {
        if (overlayView != null) return
        if (!canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission is missing")
            return
        }
        val view = AhianOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        try {
            windowManager.addView(view, params)
            overlayView = view
        } catch (t: Throwable) {
            Log.e(TAG, "Could not add overlay", t)
        }
    }

    // ------------------------------------------------------------------ public API

    /**
     * Starts a command session: ring on, cursor spawned at the screen center and faded
     * in. The cursor stays visible until [endSession] is called.
     */
    fun beginSession() {
        handler.post {
            addOverlay()
            val view = overlayView ?: return@post
            handler.removeCallbacks(idleFade)
            handler.removeCallbacks(sessionFade)
            sessionActive = true
            view.breathe(1100L)
            view.fadeRingIn()
            view.showCursorAtCenter()
        }
    }

    /** Ends a command session: the cursor and the ring fade out about 1.5 s later. */
    fun endSession() {
        handler.post {
            handler.removeCallbacks(idleFade)
            handler.removeCallbacks(sessionFade)
            handler.postDelayed(sessionFade, SESSION_FADE_DELAY_MS)
        }
    }

    fun setStatus(status: Status) {
        val view = overlayView ?: return
        handler.post {
            when (status) {
                Status.IDLE -> {
                    handler.removeCallbacks(idleFade)
                    if (sessionActive) handler.postDelayed(idleFade, IDLE_FADE_DELAY_MS)
                }
                // The ring and the cursor only exist during a command session.
                Status.LISTENING -> {
                    if (!sessionActive) return@post
                    handler.removeCallbacks(idleFade)
                    view.breathe(1700L)
                    view.fadeRingIn()
                }
                Status.THINKING -> {
                    if (!sessionActive) return@post
                    handler.removeCallbacks(idleFade)
                    view.breathe(950L)
                    view.fadeRingIn()
                }
                Status.SPEAKING -> {
                    if (!sessionActive) return@post
                    handler.removeCallbacks(idleFade)
                    view.breathe(1300L)
                    view.fadeRingIn()
                }
            }
        }
    }

    /** Shows one short caption line under the ring at 50% opacity. */
    fun showCaption(text: String) {
        val view = overlayView ?: return
        handler.post {
            handler.removeCallbacks(idleFade)
            view.setCaption(text)
        }
    }

    /** Fire-and-forget glide. */
    fun animateCursorTo(x: Float, y: Float, showRipple: Boolean) {
        val view = overlayView ?: return
        handler.post { view.moveCursor(x, y, showRipple) }
    }

    fun hideCursor() {
        val view = overlayView ?: return
        handler.post { view.fadeCursorOut() }
    }

    fun hideCursorAfter(delayMs: Long) {
        val view = overlayView ?: return
        handler.postDelayed({
            handler.removeCallbacks(sessionFade)
            view.fadeCursorOut()
        }, delayMs)
    }

    /**
     * Glides the cursor to the target and blocks the calling (background) thread until
     * the pointer arrives, or until [timeoutMs] passes. The tap is fired only after the
     * cursor is on the target. Returns false if the overlay is not available.
     */
    fun glideCursorToAwait(
        x: Float,
        y: Float,
        ripple: Boolean = true,
        timeoutMs: Long = CURSOR_TIMEOUT_MS
    ): Boolean {
        val view = overlayView ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.moveCursor(x, y, ripple)
            return true
        }
        val latch = CountDownLatch(1)
        handler.post {
            handler.removeCallbacks(sessionFade)
            view.moveCursor(x, y, ripple) { latch.countDown() }
        }
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /**
     * Moves the cursor along a straight line (a swipe vector) and blocks until it lands.
     * Used together with dispatchGesture so the pointer and the gesture move in lockstep.
     */
    fun glideCursorAlongAwait(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = SWIPE_GLIDE_MS,
        timeoutMs: Long = CURSOR_TIMEOUT_MS
    ): Boolean {
        val view = overlayView ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.moveCursorAlong(fromX, fromY, toX, toY, durationMs, null)
            return true
        }
        val latch = CountDownLatch(1)
        handler.post {
            handler.removeCallbacks(sessionFade)
            view.moveCursorAlong(fromX, fromY, toX, toY, durationMs) { latch.countDown() }
        }
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /** Starts the overlay and draws the ring, the caption and the cursor once. */
    fun preview() {
        addOverlay()
        val view = overlayView ?: return
        handler.removeCallbacks(idleFade)
        handler.removeCallbacks(sessionFade)
        view.breathe(1500L)
        view.fadeRingIn()
        view.setCaption("Ahian is here. Say Hey Ahian.")
        val width = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        view.showCursorAtCenter()
        view.moveCursor(width * 0.5f, height * 0.62f, showRipple = true)
        handler.postDelayed({ view.fadeCursorOut() }, 3000L)
        handler.postDelayed(idleFade, 4000L)
        handler.postDelayed({ sessionActive = false }, 4200L)
    }

    // ------------------------------------------------------------------ view

    private class AhianOverlayView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.75f * density
            color = RING_COLOR
            strokeCap = Paint.Cap.ROUND
        }
        private val scaledDensity = density * resources.configuration.fontScale
        private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT_COLOR
            textSize = 14f * scaledDensity
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            letterSpacing = 0.005f
        }
        private val pointerFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = CURSOR_COLOR
        }
        private val pointerOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.25f * density
            strokeJoin = Paint.Join.ROUND
            color = OUTLINE_COLOR
        }
        /** Tiny flat lowercase label right above the pointer tip. */
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = CURSOR_COLOR
            textSize = 9.5f * scaledDensity
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            alpha = (0.72f * 255).toInt()
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = CURSOR_COLOR
        }

        /** Flat pointer arrow, tip at (0,0), about 21dp tall. */
        private val pointerPath = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 20f * density)
            lineTo(4.9f * density, 15.4f * density)
            lineTo(7.8f * density, 21f * density)
            lineTo(10.9f * density, 19.5f * density)
            lineTo(8.2f * density, 14f * density)
            lineTo(14f * density, 13.6f * density)
            close()
        }

        private var ringAlpha = 0f
        private var ringScale = 1f
        private var captionText = ""
        private var captionAlpha = 0f
        private var cursorX = 0f
        private var cursorY = 0f
        private var cursorAlpha = 0f
        private var rippleProgress = -1f
        private var breath: ValueAnimator? = null
        private var moveAnimator: ValueAnimator? = null
        private var rippleAnimator: ValueAnimator? = null
        private var captionLayout: StaticLayout? = null
        private var captionLayoutWidth = 0

        private val ringCenter = PointF()
        private var ringRadius = 22f * density
        private val textHandler = Handler(Looper.getMainLooper())

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateGeometry(w, h)
            captionLayout = null
        }

        private fun updateGeometry(w: Int, h: Int) {
            var centerX = w / 2f
            var centerY = 18f * density
            var radius = 17f * density
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cutout = rootWindowInsets?.displayCutout
                val bounds: Rect? = cutout?.boundingRects?.firstOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    centerX = bounds.exactCenterX()
                    centerY = bounds.exactCenterY()
                    radius = maxOf(bounds.width(), bounds.height()) / 2f + 9f * density
                }
            }
            ringCenter.set(centerX, centerY)
            ringRadius = radius
            if (cursorX == 0f && cursorY == 0f) {
                cursorX = w / 2f
                cursorY = h / 2f
            }
            if (h > 0) {
                // Keep the fallback ring fully inside the window.
                ringCenter.y = ringCenter.y.coerceAtLeast(ringRadius)
            }
        }

        fun fadeRingIn() {
            if (ringAlpha >= 1f) return
            ValueAnimator.ofFloat(ringAlpha, 1f).apply {
                duration = 220
                addUpdateListener {
                    ringAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun fadeRingOut() {
            if (ringAlpha <= 0f) return
            ValueAnimator.ofFloat(ringAlpha, 0f).apply {
                duration = 420
                addUpdateListener {
                    ringAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun breathe(periodMs: Long) {
            breath?.cancel()
            breath = ValueAnimator.ofFloat(1f, 1.05f).apply {
                duration = periodMs
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener {
                    ringScale = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun setCaption(text: String) {
            captionText = text.trim()
            captionLayout = null
            if (captionText.isEmpty()) {
                fadeCaptionOut()
                return
            }
            ValueAnimator.ofFloat(captionAlpha, 1f).apply {
                duration = 200
                addUpdateListener {
                    captionAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            textHandler.removeCallbacks(fadeCaptionTask)
            textHandler.postDelayed(fadeCaptionTask, CAPTION_HOLD_MS)
        }

        private val fadeCaptionTask = Runnable { fadeCaptionOut() }

        fun fadeCaptionOut() {
            if (captionAlpha <= 0f) return
            ValueAnimator.ofFloat(captionAlpha, 0f).apply {
                duration = 400
                addUpdateListener {
                    captionAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        /** Puts the pointer at the screen center and fades it in. */
        fun showCursorAtCenter() {
            moveAnimator?.cancel()
            val centerX = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels) / 2f
            val centerY = (height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels) / 2f
            cursorX = centerX
            cursorY = centerY
            cursorAlpha = 0f
            rippleProgress = -1f
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 200
                addUpdateListener {
                    cursorAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        /**
         * Moves the pointer the way a human hand does: a cubic Bézier arc with both control
         * points pushed sideways off the straight line, evaluated by hand on every frame.
         * The bend side is random per move, so two jumps to the same place still look
         * different. The tap ripple plays when the pointer lands.
         */
        fun moveCursor(
            targetX: Float,
            targetY: Float,
            showRipple: Boolean,
            durationMs: Long = CURSOR_GLIDE_MS,
            onArrive: (() -> Unit)? = null
        ) {
            moveAnimator?.cancel()
            if (!AppSettings.cursorEnabled(context)) {
                onArrive?.invoke()
                return
            }
            if (cursorAlpha <= 0.01f && cursorX == 0f && cursorY == 0f) showCursorAtCenter()
            val startX = cursorX
            val startY = cursorY
            val dx = targetX - startX
            val dy = targetY - startY
            val dist = hypot(dx, dy)

            // Settings tab: the curved path can be turned off, and the speed picks the
            // glide time. Both are read per move, so a change applies at once.
            val curved = AppSettings.curvedPath(context)
            val speedFactor = AppSettings.cursorSpeed(context).factor

            // Unit vector at 90 degrees to the travel line: the bend goes along it.
            val perpX = if (curved && dist > 1f) -dy / dist else 0f
            val perpY = if (curved && dist > 1f) dx / dist else 0f

            // Random side per move, so the hand never repeats the same arc.
            val side = if (Random.nextBoolean()) 1f else -1f

            // P1 sits at 30% of the line, pushed 18-28% of dist sideways (48dp-130dp).
            val bend1 = (dist * (0.18f + Random.nextFloat() * 0.10f))
                .coerceIn(MIN_BEND_DP * density, MAX_BEND_DP * density) * side
            // P2 sits at 72% of the line. Long jumps curve back the other way (a soft S),
            // short ones keep the same side with a smaller bend.
            val bend2Raw = dist * (0.08f + Random.nextFloat() * 0.08f)
            val bend2 = if (dist > LONG_JUMP_DP * density) {
                -bend2Raw * side * 0.55f
            } else {
                bend2Raw * side * 0.8f
            }

            val p1x = startX + dx * 0.30f + perpX * bend1
            val p1y = startY + dy * 0.30f + perpY * bend1
            val p2x = startX + dx * 0.72f + perpX * bend2
            val p2y = startY + dy * 0.72f + perpY * bend2

            // Short taps stay snappy (280 ms), long sweeps take 420 ms.
            val span = (dist / (640f * density)).coerceIn(0f, 1f)
            val baseTravel = maxOf(durationMs, (280f + 140f * span).toLong())
            val travel = (baseTravel * speedFactor).toLong().coerceIn(120L, 900L)

            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = travel
                // Ease-in-out with a soft overshoot feel at the end.
                interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    val u = 1f - t
                    // Cubic Bézier: B(t) = (1-t)^3 P0 + 3(1-t)^2 t P1 + 3(1-t) t^2 P2 + t^3 P3.
                    val a = u * u * u
                    val b = 3f * u * u * t
                    val c = 3f * u * t * t
                    val d = t * t * t
                    cursorX = a * startX + b * p1x + c * p2x + d * targetX
                    cursorY = a * startY + b * p1y + c * p2y + d * targetY
                    cursorAlpha = maxOf(cursorAlpha, minOf(1f, t * 3f))
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        cursorX = targetX
                        cursorY = targetY
                        cursorAlpha = 1f
                        invalidate()
                        if (showRipple) startRipple()
                        onArrive?.invoke()
                    }
                })
                start()
            }
        }

        /** Moves the pointer along a straight line, used for swipe gestures. */
        fun moveCursorAlong(
            fromX: Float,
            fromY: Float,
            toX: Float,
            toY: Float,
            durationMs: Long,
            onArrive: (() -> Unit)?
        ) {
            moveAnimator?.cancel()
            cursorX = fromX
            cursorY = fromY
            cursorAlpha = 1f
            invalidate()
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.coerceIn(80L, 1200L)
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    cursorX = fromX + (toX - fromX) * f
                    cursorY = fromY + (toY - fromY) * f
                    cursorAlpha = maxOf(cursorAlpha, f)
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        cursorX = toX
                        cursorY = toY
                        cursorAlpha = 1f
                        invalidate()
                        onArrive?.invoke()
                    }
                })
                start()
            }
        }

        private fun startRipple() {
            rippleAnimator?.cancel()
            rippleProgress = 0f
            rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 420
                addUpdateListener {
                    rippleProgress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        rippleProgress = -1f
                        invalidate()
                    }
                })
                start()
            }
        }

        fun fadeCursorOut() {
            if (cursorAlpha <= 0f) return
            moveAnimator?.cancel()
            ValueAnimator.ofFloat(cursorAlpha, 0f).apply {
                duration = 260
                addUpdateListener {
                    cursorAlpha = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            drawRing(canvas)
            drawCaption(canvas)
            drawCursor(canvas)
        }

        private fun drawRing(canvas: Canvas) {
            if (ringAlpha <= 0.01f) return
            ringPaint.alpha = (ringAlpha * 255).toInt().coerceIn(0, 255)
            canvas.drawCircle(ringCenter.x, ringCenter.y, ringRadius * ringScale, ringPaint)
        }

        private fun drawCaption(canvas: Canvas) {
            if (captionAlpha <= 0.01f || captionText.isEmpty()) return
            val maxWidth = (width - 56f * density).toInt().coerceAtLeast(120)
            val layout = captionLayout?.takeIf { captionLayoutWidth == maxWidth }
                ?: StaticLayout.Builder
                    .obtain(captionText, 0, captionText.length, captionPaint, maxWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(2f * density, 1f)
                    .build()
                    .also {
                        captionLayout = it
                        captionLayoutWidth = maxWidth
                    }
            // 50% opacity caption, as specified.
            captionPaint.alpha = (0.5f * captionAlpha * 255).toInt().coerceIn(0, 255)
            val top = ringCenter.y + ringRadius * ringScale + 14f * density
            canvas.save()
            canvas.translate((width - maxWidth) / 2f, top)
            layout.draw(canvas)
            canvas.restore()
        }

        private fun drawCursor(canvas: Canvas) {
            if (cursorAlpha <= 0.01f) return
            // Settings tab: the virtual cursor can be turned off completely.
            if (!AppSettings.cursorEnabled(context)) return
            val alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            if (rippleProgress >= 0f) {
                val rippleRadius = (10f + 30f * rippleProgress) * density
                ripplePaint.alpha = ((1f - rippleProgress) * 0.7f * 255).toInt().coerceIn(0, 255)
                canvas.drawCircle(cursorX, cursorY, rippleRadius, ripplePaint)
            }
            canvas.save()
            canvas.translate(cursorX, cursorY)
            pointerFill.alpha = alpha
            pointerOutline.alpha = alpha
            canvas.drawPath(pointerPath, pointerFill)
            canvas.drawPath(pointerPath, pointerOutline)
            canvas.restore()

            if (!AppSettings.labelEnabled(context)) return
            // Very small "ahian" label floating right above the pointer tip. It is drawn in
            // the same frame as the tip, so it never lags or jitters behind it.
            labelPaint.alpha = (alpha * 0.72f).toInt().coerceIn(0, 255)
            val labelWidth = labelPaint.measureText(LABEL)
            val labelX = (cursorX - 1.5f * density)
                .coerceIn(2f * density, (width - labelWidth - 2f * density).coerceAtLeast(2f * density))
            val labelY = (cursorY - 4f * density).coerceAtLeast(labelPaint.textSize)
            canvas.drawText(LABEL, labelX, labelY, labelPaint)
        }

        companion object {
            val RING_COLOR: Int = Color.parseColor("#F4F4F5")
            val TEXT_COLOR: Int = Color.parseColor("#F4F4F5")
            val CURSOR_COLOR: Int = Color.parseColor("#F4F4F5")
            val OUTLINE_COLOR: Int = Color.parseColor("#0B0B0C")
            const val CAPTION_HOLD_MS = 2500L
            const val MIN_BEND_DP = 48f
            const val MAX_BEND_DP = 130f
            const val LONG_JUMP_DP = 300f
            const val LABEL = "ahian"
        }
    }

    companion object {
        private const val TAG = "AhianOverlay"
        private const val IDLE_FADE_DELAY_MS = 2600L
        private const val SESSION_FADE_DELAY_MS = 1500L
        private const val CURSOR_GLIDE_MS = 210L
        private const val SWIPE_GLIDE_MS = 400L
        private const val CURSOR_TIMEOUT_MS = 1400L
        const val ACTION_PREVIEW = "com.ahian.agent.action.PREVIEW_OVERLAY"
        const val ACTION_STOP = "com.ahian.agent.action.STOP_OVERLAY"

        @Volatile
        var instance: AhianOverlayService? = null
            private set

        fun canDrawOverlays(context: Context): Boolean =
            Settings.canDrawOverlays(context)

        /**
         * Returns the running overlay, or starts it when the permission is granted.
         * On a background thread it waits up to 600 ms for the service to boot, so a
         * command always gets a live overlay without the user tapping Preview first.
         */
        fun ensureRunning(context: Context): AhianOverlayService? {
            instance?.let { return it }
            if (!canDrawOverlays(context)) return null
            try {
                context.startService(Intent(context, AhianOverlayService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "Could not start overlay service", t)
                return null
            }
            if (Looper.myLooper() == Looper.getMainLooper()) return instance
            val deadline = SystemClock.uptimeMillis() + 700L
            while (instance?.overlayView == null && SystemClock.uptimeMillis() < deadline) {
                runCatching { Thread.sleep(20L) }
            }
            return instance
        }

        /** Starts the overlay and shows the ring, the caption and the cursor. */
        fun showPreview(context: Context): Boolean {
            if (!canDrawOverlays(context)) return false
            return try {
                val intent = Intent(context, AhianOverlayService::class.java)
                    .setAction(ACTION_PREVIEW)
                context.startService(intent)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Could not preview overlay", t)
                false
            }
        }
    }
}
