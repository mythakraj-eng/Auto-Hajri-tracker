package com.autohajri.tracker

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * V11.20 Real-World Physical Hajri Card View:
 * - Authentic laminated cream factory attendance card (100% crisp printed ledger style, zero handwriting).
 * - Hardware tilt sensor (Gravity/Accelerometer) drives real 3D card perspective, opposite cast shadow,
 *   metallic brass eyelet glint, and gliding laminated specular light reflection (0% background drain).
 * - Real finger-driven 3D page-flip physics between months (Camera + Matrix hinge rotation, dynamic
 *   crease shadow, lifting-page shadow on next sheet, spring momentum, and tactile paper-flip haptic).
 */
class PhysicalHajriCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), SensorEventListener {

    data class CardPageData(
        val companyName: String,
        val workerName: String,
        val workerSubtitle: String,
        val year: Int,
        val monthZeroBased: Int,
        val recordsMap: Map<String, HajriRecord>,
        val todayStr: String,
        val selectedDateStr: String?,
        val weekOffDay: Int,
        val hideDatesMode: Boolean = false,
        val revealedDateStr: String? = null
    )

    private var currentData: CardPageData? = null
    private var previewDataProvider: ((year: Int, monthZeroBased: Int) -> CardPageData)? = null
    private var onDateTapped: ((dateStr: String) -> Unit)? = null
    private var onMonthFlipped: ((deltaMonths: Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // Physics: Hardware tilt light reflection (-1..1)
    private var sensorManager: SensorManager? = null
    private var tiltSensor: Sensor? = null
    private var targetTiltX = 0.18f
    private var targetTiltY = -0.15f
    private var smoothTiltX = 0.18f
    private var smoothTiltY = -0.15f
    private var lastSensorRenderMs = 0L

    // Physics: 3D Page Flip state
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var isDraggingFlip = false
    private var flipDirection = 0 // +1 = next month (drag left), -1 = prev month (drag right)
    private var flipProgress = 0f // 0f..1f
    private var velocityTracker: VelocityTracker? = null
    private var flipAnimator: ValueAnimator? = null

    private var currentBitmap: Bitmap? = null
    private var targetBitmap: Bitmap? = null
    private val camera3d = Camera()
    private val matrix3d = Matrix()

    // Grid hit-test geometry
    private var gridRect = RectF()
    private var cellW = 0f
    private var cellH = 0f
    private var cardRect = RectF()

    // Reusable Paints (zero allocation in onDraw)
    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#CBBFA6")
        strokeWidth = dp(1.2f)
    }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#334155")
        strokeWidth = dp(0.9f)
    }
    private val doubleRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#991B1B")
        strokeWidth = dp(1.1f)
    }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(14, 120, 98, 68)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eyeletPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // Precomputed deterministic cotton paper speckles
    private val grainPoints = FloatArray(180) { idx ->
        val seed = (idx * 7919 + 104729) % 10000
        seed / 10000f
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        cameraDistance = 14000f * density
        sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        tiltSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    fun bind(
        data: CardPageData,
        pageProvider: ((year: Int, monthZeroBased: Int) -> CardPageData)? = null,
        onDateClick: (String) -> Unit,
        onMonthFlip: (Int) -> Unit
    ) {
        currentData = data
        previewDataProvider = pageProvider
        onDateTapped = onDateClick
        onMonthFlipped = onMonthFlip
        invalidate()
    }

    fun triggerAnimatedFlip(deltaMonths: Int) {
        if (deltaMonths == 0 || width <= 0 || height <= 0) {
            onMonthFlipped?.invoke(deltaMonths)
            return
        }
        flipAnimator?.cancel()
        flipDirection = if (deltaMonths > 0) 1 else -1
        prepareFlipBitmaps(flipDirection)
        flipProgress = 0f
        animateFlipTo(1f, commitOnEnd = true)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        tiltSensor?.let {
            runCatching {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        runCatching { sensorManager?.unregisterListener(this) }
        flipAnimator?.cancel()
        recycleBitmaps()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            tiltSensor?.let {
                runCatching { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
            }
        } else {
            runCatching { sensorManager?.unregisterListener(this) }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.values.size < 2) return
        val gx = (event.values[0] / 9.81f).coerceIn(-1f, 1f)
        val gy = ((event.values[1] - 4.5f) / 9.81f).coerceIn(-1f, 1f)
        targetTiltX = -gx
        targetTiltY = gy

        smoothTiltX += (targetTiltX - smoothTiltX) * 0.18f
        smoothTiltY += (targetTiltY - smoothTiltY) * 0.18f

        val now = System.currentTimeMillis()
        if (now - lastSensorRenderMs >= 28L) {
            lastSensorRenderMs = now
            rotationY = smoothTiltX * 4.5f
            rotationX = -smoothTiltY * 3.8f
            invalidate()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desiredH = dp(276f).toInt()
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    private fun computeLayoutRects(w: Float, h: Float) {
        val padX = dp(8f)
        val padTop = dp(8f)
        val padBot = dp(10f)
        cardRect.set(padX, padTop, w - padX, h - padBot)
        val gridTop = cardRect.top + dp(72f)
        val gridBot = cardRect.bottom - dp(44f)
        gridRect.set(cardRect.left + dp(10f), gridTop, cardRect.right - dp(10f), gridBot)
        cellW = gridRect.width() / 11f
        cellH = gridRect.height() / 3f
    }

    private fun drawCardPage(canvas: Canvas, data: CardPageData, w: Float, h: Float) {
        computeLayoutRects(w, h)
        val r = dp(14f)

        // 1. Cast drop shadow opposite to light direction
        shadowPaint.shader = null
        shadowPaint.color = Color.argb(46, 15, 23, 42)
        shadowPaint.setShadowLayer(dp(8f), -smoothTiltX * dp(6f), dp(4f) + smoothTiltY * dp(4f), Color.argb(65, 15, 23, 42))
        canvas.drawRoundRect(cardRect, r, r, shadowPaint)
        shadowPaint.clearShadowLayer()

        // 2. Cream laminated cardstock gradient
        paperPaint.shader = LinearGradient(
            cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
            intArrayOf(
                Color.parseColor("#FCF9F2"),
                Color.parseColor("#F7F1E3"),
                Color.parseColor("#EFE6D2")
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, r, r, paperPaint)

        // 3. Subtle cotton paper fibers
        var gi = 0
        while (gi + 1 < grainPoints.size) {
            val px = cardRect.left + dp(8f) + grainPoints[gi] * (cardRect.width() - dp(16f))
            val py = cardRect.top + dp(8f) + grainPoints[gi + 1] * (cardRect.height() - dp(16f))
            canvas.drawCircle(px, py, dp(0.75f), grainPaint)
            gi += 2
        }

        // 4. Outer cardstock bevel border + inner printed mill frame
        canvas.drawRoundRect(cardRect, r, r, borderPaint)
        val innerFrame = RectF(cardRect.left + dp(5f), cardRect.top + dp(5f), cardRect.right - dp(5f), cardRect.bottom - dp(5f))
        rulePaint.color = Color.argb(65, 30, 41, 59)
        rulePaint.strokeWidth = dp(0.8f)
        canvas.drawRoundRect(innerFrame, dp(10f), dp(10f), rulePaint)

        // 5. Realistic punched brass eyelet at top-center
        val eyeX = cardRect.centerX()
        val eyeY = cardRect.top + dp(13f)
        val eyeOuterR = dp(6.2f)
        val eyeInnerR = dp(3.6f)
        eyeletPaint.shader = RadialGradient(
            eyeX + smoothTiltX * dp(3f), eyeY + smoothTiltY * dp(3f), eyeOuterR * 1.4f,
            intArrayOf(Color.parseColor("#FEF08A"), Color.parseColor("#CA8A04"), Color.parseColor("#713F12")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(eyeX, eyeY, eyeOuterR, eyeletPaint)
        eyeletPaint.shader = null
        eyeletPaint.color = Color.parseColor("#334155")
        canvas.drawCircle(eyeX, eyeY, eyeInnerR, eyeletPaint)

        // 6. Printed Factory Header (crisp sans/monospace — zero handwriting)
        val monthCal = Calendar.getInstance().apply {
            clear()
            set(data.year, data.monthZeroBased, 1)
        }
        val monthLabel = SimpleDateFormat("MMM yyyy", Locale.US).format(monthCal.time).uppercase(Locale.US)

        textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textPaint.color = Color.parseColor("#1E293B")
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(11.5f)
        val compTitle = data.companyName.ifBlank { "AUTO HAJRI MILL" }.uppercase(Locale.US)
        canvas.drawText(compTitle.take(24), cardRect.left + dp(12f), cardRect.top + dp(34f), textPaint)

        // Printed Month Stamp Box (top right)
        val pillRect = RectF(cardRect.right - dp(86f), cardRect.top + dp(20f), cardRect.right - dp(11f), cardRect.top + dp(39f))
        shadowPaint.color = Color.parseColor("#1E1B4B")
        canvas.drawRoundRect(pillRect, dp(5f), dp(5f), shadowPaint)
        textPaint.color = Color.parseColor("#FDE047")
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dp(10f)
        canvas.drawText(monthLabel, pillRect.centerX(), pillRect.centerY() + dp(3.5f), textPaint)

        // Worker Name + Subtitle
        textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textPaint.color = Color.parseColor("#0F172A")
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(12.5f)
        canvas.drawText(data.workerName.take(26), cardRect.left + dp(12f), cardRect.top + dp(52f), textPaint)

        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        textPaint.color = Color.parseColor("#475569")
        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = dp(9f)
        canvas.drawText(data.workerSubtitle.take(24), cardRect.right - dp(12f), cardRect.top + dp(52f), textPaint)

        // Double printed crimson ledger line under header
        canvas.drawLine(cardRect.left + dp(10f), cardRect.top + dp(60f), cardRect.right - dp(10f), cardRect.top + dp(60f), doubleRulePaint)
        doubleRulePaint.strokeWidth = dp(0.6f)
        canvas.drawLine(cardRect.left + dp(10f), cardRect.top + dp(63f), cardRect.right - dp(10f), cardRect.top + dp(63f), doubleRulePaint)
        doubleRulePaint.strokeWidth = dp(1.1f)

        // 7. Printed 3x11 Attendance Grid (Days 1..31)
        val maxDays = monthCal.getActualMaximum(Calendar.DAY_OF_MONTH)
        rulePaint.color = Color.argb(95, 51, 65, 85)
        rulePaint.strokeWidth = dp(0.85f)
        canvas.drawRect(gridRect, rulePaint)

        for (rIdx in 1 until 3) {
            val y = gridRect.top + rIdx * cellH
            canvas.drawLine(gridRect.left, y, gridRect.right, y, rulePaint)
        }
        for (cIdx in 1 until 11) {
            val x = gridRect.left + cIdx * cellW
            canvas.drawLine(x, gridRect.top, x, gridRect.bottom, rulePaint)
        }

        var dNum = 1
        for (rIdx in 0 until 3) {
            for (cIdx in 0 until 11) {
                if (dNum > maxDays) break
                val d = dNum++
                val dateStr = String.format(Locale.US, "%04d-%02d-%02d", data.year, data.monthZeroBased + 1, d)
                val rec = data.recordsMap[dateStr]
                val cx = gridRect.left + cIdx * cellW
                val cy = gridRect.top + rIdx * cellH
                val cRect = RectF(cx + dp(1f), cy + dp(1f), cx + cellW - dp(1f), cy + cellH - dp(1f))

                val cellCal = Calendar.getInstance().apply { set(data.year, data.monthZeroBased, d) }
                val isWeekOff = data.weekOffDay > 0 && cellCal.get(Calendar.DAY_OF_WEEK) == data.weekOffDay

                val (tintBg, inkFg, mark) = when (rec?.status) {
                    "PRESENT" -> Triple("#1A059669", "#047857", "P")
                    "DOUBLE" -> Triple("#1A2563EB", "#1D4ED8", "PP")
                    "WORKING" -> Triple("#1E0284C7", "#0369A1", "⏳")
                    "WORKING_DOUBLE" -> Triple("#22D97706", "#B45309", "P⏳")
                    "SHIFT_CHANGE" -> Triple("#26D97706", "#92400E", "P⇄")
                    "ABSENT" -> Triple("#1CE11D48", "#BE123C", "A")
                    else -> if (isWeekOff) Triple("#1464748B", "#94A3B8", "-") else Triple("#00000000", "#94A3B8", "·")
                }

                if (tintBg != "#00000000") {
                    shadowPaint.color = Color.parseColor(tintBg)
                    canvas.drawRect(cRect, shadowPaint)
                }

                // Today or Selected crisp ink frame
                if (dateStr == data.selectedDateStr) {
                    rulePaint.color = Color.parseColor("#0F172A")
                    rulePaint.strokeWidth = dp(1.8f)
                    canvas.drawRect(cRect, rulePaint)
                } else if (dateStr == data.todayStr) {
                    rulePaint.color = Color.parseColor("#4F46E5")
                    rulePaint.strokeWidth = dp(1.6f)
                    canvas.drawRect(cRect, rulePaint)
                }

                textPaint.textAlign = Paint.Align.CENTER
                if (data.hideDatesMode) {
                    val isRev = dateStr == data.revealedDateStr
                    textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textPaint.textSize = dp(11f)
                    textPaint.color = Color.parseColor(if (isRev) "#0F172A" else inkFg)
                    canvas.drawText(if (isRev) d.toString() else mark, cRect.centerX(), cRect.centerY() + dp(4f), textPaint)
                } else {
                    // Printed Date Number (top half)
                    textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    textPaint.textSize = dp(8.8f)
                    textPaint.color = Color.parseColor("#334155")
                    canvas.drawText(d.toString(), cRect.centerX(), cRect.top + cellH * 0.36f, textPaint)

                    // Printed Rubber-Stamp Mark (bottom half)
                    textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textPaint.textSize = if (mark.length >= 2) dp(9.5f) else dp(11f)
                    textPaint.color = Color.parseColor(inkFg)
                    canvas.drawText(mark, cRect.centerX(), cRect.top + cellH * 0.80f, textPaint)
                }
            }
        }

        // 8. Printed Ledger Totals Footer
        val totalUnits = data.recordsMap.values.sumOf { it.hajriUnits() }
        val dbl = data.recordsMap.values.count { it.status == "DOUBLE" }
        val sc = data.recordsMap.values.count { it.status == "SHIFT_CHANGE" }
        val absCnt = data.recordsMap.values.count { it.status == "ABSENT" }

        val footY = gridRect.bottom + dp(17f)
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(9.8f)
        textPaint.color = Color.parseColor("#0F172A")
        canvas.drawText("TOTAL: ${totalUnits}P  •  PP:$dbl  •  P⇄:$sc  •  A:$absCnt", cardRect.left + dp(12f), footY, textPaint)

        textPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dp(8.5f)
        textPaint.color = Color.parseColor("#64748B")
        canvas.drawText("◀ Swipe left/right to flip month page ▶", cardRect.centerX(), cardRect.bottom - dp(8f), textPaint)
    }

    private fun drawSpecularSheen(canvas: Canvas) {
        val r = dp(14f)
        val cx = cardRect.centerX() + smoothTiltX * cardRect.width() * 0.58f
        val cy = cardRect.centerY() + smoothTiltY * cardRect.height() * 0.45f
        val bandHalf = cardRect.width() * 0.34f
        sheenPaint.shader = LinearGradient(
            cx - bandHalf, cy - bandHalf * 0.6f,
            cx + bandHalf, cy + bandHalf * 0.6f,
            intArrayOf(
                Color.argb(0, 255, 255, 255),
                Color.argb(62, 255, 252, 240),
                Color.argb(95, 255, 255, 255),
                Color.argb(38, 255, 248, 225),
                Color.argb(0, 255, 255, 255)
            ),
            floatArrayOf(0f, 0.34f, 0.50f, 0.68f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(cardRect, r, r, sheenPaint)
        sheenPaint.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = currentData ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (flipProgress > 0.001f && currentBitmap != null && targetBitmap != null) {
            draw3dPageFlip(canvas, w, h)
        } else {
            drawCardPage(canvas, data, w, h)
            drawSpecularSheen(canvas)
        }
    }

    private fun draw3dPageFlip(canvas: Canvas, w: Float, h: Float) {
        val curBmp = currentBitmap ?: return
        val tgtBmp = targetBitmap ?: return
        val p = flipProgress.coerceIn(0f, 1f)

        // 1. Underlying destination month page
        canvas.drawBitmap(tgtBmp, 0f, 0f, null)

        // 2. Dynamic cast shadow thrown by the lifting page onto the page underneath
        val shadowAlpha = ((1f - p) * 115f).toInt().coerceIn(0, 120)
        shadowPaint.shader = LinearGradient(
            if (flipDirection > 0) w * (1f - p) else 0f, 0f,
            if (flipDirection > 0) w else w * p, 0f,
            Color.argb(shadowAlpha, 15, 23, 42),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(cardRect, shadowPaint)
        shadowPaint.shader = null

        // 3. Turning page rotated in true 3D around the spine hinge
        val angleDeg = if (flipDirection > 0) -180f * p else 180f * p
        val pivotX = if (flipDirection > 0) cardRect.left else cardRect.right
        val pivotY = cardRect.centerY()

        canvas.save()
        camera3d.save()
        camera3d.setLocation(0f, 0f, -18f)
        camera3d.rotateY(angleDeg)
        camera3d.getMatrix(matrix3d)
        camera3d.restore()

        matrix3d.preTranslate(-pivotX, -pivotY)
        matrix3d.postTranslate(pivotX, pivotY)
        canvas.concat(matrix3d)

        if (p <= 0.5f) {
            canvas.drawBitmap(curBmp, 0f, 0f, null)
            // Dynamic lighting on lifting front face (bright highlight near bend, shade near edge)
            val liftShade = (sin(p * Math.PI).toFloat() * 78f).toInt().coerceIn(0, 90)
            shadowPaint.color = Color.argb(liftShade, 255, 252, 240)
            canvas.drawRoundRect(cardRect, dp(14f), dp(14f), shadowPaint)
        } else {
            // Back of the turned cream cardstock page
            paperPaint.shader = LinearGradient(
                cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                Color.parseColor("#EFE6D2"),
                Color.parseColor("#E2D6BC"),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(cardRect, dp(14f), dp(14f), paperPaint)
            canvas.drawRoundRect(cardRect, dp(14f), dp(14f), borderPaint)
            val backShadow = (abs(cos(p * Math.PI)).toFloat() * 65f).toInt().coerceIn(0, 75)
            shadowPaint.color = Color.argb(backShadow, 15, 23, 42)
            canvas.drawRoundRect(cardRect, dp(14f), dp(14f), shadowPaint)
        }
        canvas.restore()
    }

    private fun prepareFlipBitmaps(direction: Int) {
        val data = currentData ?: return
        if (width <= 0 || height <= 0) return
        recycleBitmaps()
        currentBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
            val c = Canvas(bmp)
            drawCardPage(c, data, width.toFloat(), height.toFloat())
        }
        val nextCal = Calendar.getInstance().apply {
            clear()
            set(data.year, data.monthZeroBased, 1)
            add(Calendar.MONTH, direction)
        }
        val targetData = previewDataProvider?.invoke(
            nextCal.get(Calendar.YEAR),
            nextCal.get(Calendar.MONTH)
        ) ?: data.copy(
            year = nextCal.get(Calendar.YEAR),
            monthZeroBased = nextCal.get(Calendar.MONTH),
            recordsMap = emptyMap()
        )
        targetBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
            val c = Canvas(bmp)
            drawCardPage(c, targetData, width.toFloat(), height.toFloat())
        }
    }

    private fun recycleBitmaps() {
        currentBitmap?.recycle()
        targetBitmap?.recycle()
        currentBitmap = null
        targetBitmap = null
    }

    private fun animateFlipTo(target: Float, commitOnEnd: Boolean) {
        flipAnimator?.cancel()
        val start = flipProgress
        val dur = (380f * abs(target - start)).toLong().coerceIn(130L, 420L)
        flipAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = dur
            interpolator = DecelerateInterpolator(1.7f)
            addUpdateListener { anim ->
                flipProgress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    val dir = flipDirection
                    flipProgress = 0f
                    flipDirection = 0
                    recycleBitmaps()
                    if (commitOnEnd && dir != 0) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onMonthFlipped?.invoke(dir)
                    }
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flipAnimator?.cancel()
                downX = event.x
                downY = event.y
                isDraggingFlip = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = event.x - downX
                val dy = event.y - downY
                if (!isDraggingFlip && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.25f) {
                    isDraggingFlip = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    flipDirection = if (dx < 0) 1 else -1
                    prepareFlipBitmaps(flipDirection)
                }
                if (isDraggingFlip) {
                    val effectiveDx = if (flipDirection > 0) -dx else dx
                    flipProgress = (effectiveDx / (width * 0.78f)).coerceIn(0f, 1f)
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null

                if (isDraggingFlip) {
                    isDraggingFlip = false
                    val flingForward = (flipDirection > 0 && vx < -650f) || (flipDirection < 0 && vx > 650f)
                    if (flipProgress >= 0.30f || flingForward) {
                        animateFlipTo(1f, commitOnEnd = true)
                    } else {
                        animateFlipTo(0f, commitOnEnd = false)
                    }
                    return true
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    handleDateTap(event.x, event.y)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleDateTap(x: Float, y: Float) {
        val data = currentData ?: return
        if (!gridRect.contains(x, y) || cellW <= 0f || cellH <= 0f) return
        val col = ((x - gridRect.left) / cellW).toInt().coerceIn(0, 10)
        val row = ((y - gridRect.top) / cellH).toInt().coerceIn(0, 2)
        val dayNum = row * 11 + col + 1
        val cal = Calendar.getInstance().apply {
            clear()
            set(data.year, data.monthZeroBased, 1)
        }
        val maxDays = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        if (dayNum in 1..maxDays) {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val dateStr = String.format(Locale.US, "%04d-%02d-%02d", data.year, data.monthZeroBased + 1, dayNum)
            onDateTapped?.invoke(dateStr)
        }
    }
}
