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
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator

/**
 * Untouchable overlay: a thin ring around the front camera, a 50% opacity caption of what
 * Ahian says, and a virtual mouse pointer that follows Ahian's taps.
 *
 * The window is FLAG_NOT_TOUCHABLE, so every touch goes straight to the app underneath.
 */
class AhianOverlayService : Service() {

    enum class Status { IDLE, LISTENING, THINKING, SPEAKING }

    private lateinit var windowManager: WindowManager
    private var overlayView: AhianOverlayView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val idleFade = Runnable { overlayView?.fadeRingOut(); overlayView?.fadeCaptionOut() }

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

    fun setStatus(status: Status) {
        val view = overlayView ?: return
        handler.post {
            when (status) {
                Status.IDLE -> {
                    handler.removeCallbacks(idleFade)
                    handler.postDelayed(idleFade, IDLE_FADE_DELAY_MS)
                }
                Status.LISTENING -> {
                    handler.removeCallbacks(idleFade)
                    view.breathe(1700L)
                    view.fadeRingIn()
                }
                Status.THINKING -> {
                    handler.removeCallbacks(idleFade)
                    view.breathe(950L)
                    view.fadeRingIn()
                }
                Status.SPEAKING -> {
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
        handler.postDelayed({ view.fadeCursorOut() }, delayMs)
    }

    /** Starts the overlay and draws both the ring and the cursor once. */
    fun preview() {
        addOverlay()
        val view = overlayView ?: return
        handler.removeCallbacks(idleFade)
        view.breathe(1500L)
        view.fadeRingIn()
        view.setCaption("Ahian is here. Say Hey Ahian.")
        val width = view.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val height = view.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        view.moveCursor(width * 0.5f, height * 0.55f, showRipple = true)
        handler.postDelayed({ view.fadeCursorOut() }, 2600L)
        handler.postDelayed(idleFade, 3600L)
    }

    // ------------------------------------------------------------------ helpers

    private class AhianOverlayView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val scaledDensity = density * resources.configuration.fontScale

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.75f * density
            color = RING_COLOR
            strokeCap = Paint.Cap.ROUND
        }
        private val captionPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT_COLOR
            textSize = 14f * scaledDensity
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            letterSpacing = 0.005f
        }
        private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = CURSOR_COLOR
        }
        private val cursorOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.25f * density
            color = OUTLINE_COLOR
        }
        private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
            color = CURSOR_COLOR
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

        fun moveCursor(targetX: Float, targetY: Float, showRipple: Boolean) {
            val startX = if (cursorAlpha > 0.05f) cursorX else targetX
            val startY = if (cursorAlpha > 0.05f) cursorY else targetY - 36f * density
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 260
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    val f = it.animatedValue as Float
                    cursorX = startX + (targetX - startX) * f
                    cursorY = startY + (targetY - startY) * f
                    cursorAlpha = maxOf(cursorAlpha, f)
                    invalidate()
                }
                start()
            }
            if (showRipple) startRipple()
        }

        private fun startRipple() {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380
                startDelay = 200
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
            val alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            if (rippleProgress >= 0f) {
                val rippleRadius = (8f + 26f * rippleProgress) * density
                ripplePaint.alpha = ((1f - rippleProgress) * 0.65f * 255).toInt().coerceIn(0, 255)
                canvas.drawCircle(cursorX, cursorY, rippleRadius, ripplePaint)
            }
            cursorOutline.alpha = alpha
            canvas.drawCircle(cursorX, cursorY, 9.5f * density, cursorOutline)
            cursorFill.alpha = alpha
            canvas.drawCircle(cursorX, cursorY, 4.5f * density, cursorFill)
        }

        companion object {
            val RING_COLOR: Int = Color.parseColor("#F4F4F5")
            val TEXT_COLOR: Int = Color.parseColor("#F4F4F5")
            val CURSOR_COLOR: Int = Color.parseColor("#F4F4F5")
            val OUTLINE_COLOR: Int = Color.parseColor("#0B0B0C")
            const val CAPTION_HOLD_MS = 2500L
        }
    }

    companion object {
        private const val TAG = "AhianOverlay"
        private const val IDLE_FADE_DELAY_MS = 2600L
        const val ACTION_PREVIEW = "com.ahian.agent.action.PREVIEW_OVERLAY"
        const val ACTION_STOP = "com.ahian.agent.action.STOP_OVERLAY"

        @Volatile
        var instance: AhianOverlayService? = null
            private set

        fun canDrawOverlays(context: Context): Boolean =
            Settings.canDrawOverlays(context)

        /**
         * Returns the running overlay, or starts it when the permission is granted.
         * The first call can return null while the service boots.
         */
        fun ensureRunning(context: Context): AhianOverlayService? {
            instance?.let { return it }
            if (!canDrawOverlays(context)) return null
            return try {
                context.startService(Intent(context, AhianOverlayService::class.java))
                instance
            } catch (t: Throwable) {
                Log.w(TAG, "Could not start overlay service", t)
                null
            }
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
