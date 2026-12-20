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
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/**
 * V11.23 Pure Physical Surat Pink Bi-Fold Hajri Card:
 * - 100% transparent background — ONLY the real matte pink cardstock booklet floats on screen.
 * - Zero mid-page shadow, zero fake glossy lighting, exact cover dimensions across all 4 pages.
 * - Slow, weighty cardstock 3D bi-fold physics (0.0 Front Cover -> 1.0 Inside 1-15|16-31 -> 2.0 Back Cover).
 * - Never flips on single touch/tap — ONLY deliberate horizontal drag/swipe opens or closes the card.
 * - Full Pinch-to-Zoom (1.0x..2.6x), Double-Tap zoom toggle (1.0x <-> 1.9x), and smooth pan when zoomed.
 * - Tap anywhere outside the visible card footprint -> smooth vanish callback to close cleanly.
 */
class PhysicalHajriCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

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
        val revealedDateStr: String? = null,
        val dailyRate: Int = 0,
        val upadAmount: Int = 0,
        val expensesAmount: Int = 0
    )

    private var currentData: CardPageData? = null
    private var previewDataProvider: ((year: Int, monthZeroBased: Int) -> CardPageData)? = null
    private var onDateTapped: ((dateStr: String) -> Unit)? = null
    private var onMonthFlipped: ((deltaMonths: Int) -> Unit)? = null
    var onSecretTitleFiveTap: (() -> Unit)? = null
    var onOutsideCardTapped: (() -> Unit)? = null
    var onSelectedDateSecondTap: ((dateStr: String) -> Unit)? = null
    var onMonthHeaderTap: (() -> Unit)? = null
    var onBackCoverDoubleTap: (() -> Unit)? = null
    var onBackCoverLongPress: (() -> Unit)? = null
    private val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var longPressTriggered = false
    private val backCoverLongPressRunnable = Runnable {
        if (bookProgress > 1.75f && !isDraggingFlip && !isPanning && !isScaling) {
            longPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onBackCoverLongPress?.invoke()
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    // Continuous physical booklet state: 0f = Front Cover, 1f = Open Inside Spread, 2f = Back Cover
    private var bookProgress = 0f
    private var flipAnimator: ValueAnimator? = null

    // Pinch-to-Zoom & Pan state
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var zoomAnimator: ValueAnimator? = null
    private var isScaling = false
    private var isPanning = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastTapUpMs = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isScaling = true
            isDraggingFlip = false
            zoomAnimator?.cancel()
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val prev = zoomScale
            zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1f, 2.6f)
            if (zoomScale <= 1.02f) {
                panX = 0f
                panY = 0f
            } else if (prev != zoomScale) {
                clampPan()
            }
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isScaling = false
            if (zoomScale < 1.04f) {
                animateZoomTo(1f)
            }
        }
    })

    // Drag-to-flip state
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var startProgress = 0f
    private var isDraggingFlip = false
    private var velocityTracker: VelocityTracker? = null

    // Secret 5-tap counter on card header
    private var secretTapCount = 0
    private var lastSecretTapMs = 0L

    // Exact cover dimensions for ALL 4 pages
    private var pageW = 0f
    private var pageH = 0f
    private var pageTop = 0f
    private var leftTableRect = RectF()
    private var rightTableRect = RectF()
    private var visibleCardBounds = RectF()
    private var rowHeight = 0f

    // Cached offscreen bitmaps for crisp 3D hinge folding
    private var bmpFront: Bitmap? = null
    private var bmpInsideLeft: Bitmap? = null
    private var bmpInsideRight: Bitmap? = null
    private var bmpBack: Bitmap? = null
    private var bitmapsDirty = true
    private var cachedPageW = 0
    private var cachedPageH = 0

    private val camera3d = Camera()
    private val matrix3d = Matrix()

    // Pure Matte Surat Pink Cardstock Palette (Zero fake lighting, zero mid-page shadow)
    private val pinkMatte = Color.parseColor("#DA85D5")
    private val pinkEdge = Color.parseColor("#D57ED0")
    private val inkBlack = Color.parseColor("#18111E")
    private val inkSoft = Color.parseColor("#3A2942")
    private val inkGreen = Color.parseColor("#0B4F2C")
    private val inkBlue = Color.parseColor("#1D3FA6")
    private val inkAmber = Color.parseColor("#7C2D12")
    private val inkRed = Color.parseColor("#991B1B")

    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = inkBlack
        strokeWidth = dp(1.5f)
    }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = inkBlack
        strokeWidth = dp(0.85f)
    }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 24, 17, 30)
        strokeWidth = dp(0.6f)
    }
    private val grainDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(11, 68, 22, 66)
    }
    private val grainLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(11, 255, 240, 255)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pathBuf = Path()

    private val grainPoints = FloatArray(180) { idx ->
        val seed = (idx * 7919 + 104729) % 10000
        seed / 10000f
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        setLayerType(LAYER_TYPE_HARDWARE, null)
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
        bitmapsDirty = true
        invalidate()
    }

    fun triggerAnimatedFlip(deltaMonths: Int) {
        onMonthFlipped?.invoke(deltaMonths)
    }

    fun renderExportSheetBitmap(): Bitmap? {
        val data = currentData ?: return null
        val pw = (dp(220f)).toInt().coerceAtLeast(420)
        val ph = (pw * 1.58f).toInt()
        val pad = 28
        val totalW = pw * 2 + pad * 2
        val totalH = ph * 2 + pad * 3
        val sheet = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val c = Canvas(sheet)
        c.drawColor(Color.parseColor("#FAF0F9"))

        val leftBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, pw.toFloat(), ph.toFloat(), isRightHalf = false)
        }
        val rightBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, pw.toFloat(), ph.toFloat(), isRightHalf = true)
        }
        val backBmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderBackCoverPage(Canvas(it), data, pw.toFloat(), ph.toFloat())
        }
        c.drawBitmap(leftBmp, pad.toFloat(), pad.toFloat(), null)
        c.drawBitmap(rightBmp, (pad + pw).toFloat(), pad.toFloat(), null)
        c.drawBitmap(backBmp, ((totalW - pw) / 2f), (pad * 2 + ph).toFloat(), null)
        leftBmp.recycle()
        rightBmp.recycle()
        backBmp.recycle()
        return sheet
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        longPressHandler.removeCallbacks(backCoverLongPressRunnable)
        flipAnimator?.cancel()
        zoomAnimator?.cancel()
        recyclePages()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(dp(280f).toInt())
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        val pw = (w - dp(28f)) / 2f
        val ph = (pw * 1.58f).coerceAtMost(dp(340f))
        val desiredH = (ph + dp(136f)).toInt()
        val finalH = if (hMode == MeasureSpec.EXACTLY) hSize else desiredH
        setMeasuredDimension(w, finalH)
    }

    private fun computePageMetrics(w: Float, h: Float) {
        pageW = (w - dp(28f)) / 2f
        pageH = (pageW * 1.58f).coerceAtMost(h - dp(116f))
        pageTop = (h - pageH) / 2f
    }

    private fun clampPan() {
        val maxPanX = (width * (zoomScale - 1f)) * 0.55f
        val maxPanY = (height * (zoomScale - 1f)) * 0.55f
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    private fun recyclePages() {
        bmpFront?.recycle(); bmpFront = null
        bmpInsideLeft?.recycle(); bmpInsideLeft = null
        bmpInsideRight?.recycle(); bmpInsideRight = null
        bmpBack?.recycle(); bmpBack = null
    }

    private fun ensurePageBitmaps() {
        val data = currentData ?: return
        val pw = pageW.toInt().coerceAtLeast(1)
        val ph = pageH.toInt().coerceAtLeast(1)
        if (!bitmapsDirty && cachedPageW == pw && cachedPageH == ph && bmpFront != null) return

        recyclePages()
        cachedPageW = pw
        cachedPageH = ph

        bmpFront = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderFrontCoverPage(Canvas(it), data, pw.toFloat(), ph.toFloat())
        }
        bmpInsideLeft = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, pw.toFloat(), ph.toFloat(), isRightHalf = false)
        }
        bmpInsideRight = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, pw.toFloat(), ph.toFloat(), isRightHalf = true)
        }
        bmpBack = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888).also {
            renderBackCoverPage(Canvas(it), data, pw.toFloat(), ph.toFloat())
        }
        bitmapsDirty = false
    }

    private fun drawMattePinkPaper(canvas: Canvas, w: Float, h: Float) {
        paperPaint.shader = LinearGradient(0f, 0f, w, h, pinkMatte, pinkEdge, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paperPaint)
        paperPaint.shader = null

        for (i in 0 until grainPoints.size step 2) {
            val gx = grainPoints[i] * w
            val gy = grainPoints[i + 1] * h
            canvas.drawCircle(gx, gy, dp(0.55f), if (i % 4 == 0) grainLightPaint else grainDarkPaint)
        }
        val rimOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#8C3A88")
            strokeWidth = dp(1.3f)
        }
        canvas.drawRect(dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f), rimOuter)
    }

    private fun renderFrontCoverPage(canvas: Canvas, data: CardPageData, w: Float, h: Float) {
        drawMattePinkPaper(canvas, w, h)

        val insetTop = dp(12f)
        val insetBot = dp(12f)
        val insetRight = dp(9f)
        val r = dp(12f)

        pathBuf.reset()
        pathBuf.moveTo(0f, insetTop)
        pathBuf.lineTo(w - insetRight - r, insetTop)
        pathBuf.quadTo(w - insetRight, insetTop, w - insetRight, insetTop + r)
        pathBuf.lineTo(w - insetRight, h - insetBot - r)
        pathBuf.quadTo(w - insetRight, h - insetBot, w - insetRight - r, h - insetBot)
        pathBuf.lineTo(0f, h - insetBot)
        framePaint.strokeWidth = dp(1.5f)
        canvas.drawPath(pathBuf, framePaint)

        val contentL = dp(9f)
        val contentR = w - insetRight - dp(8f)
        val cx = (contentL + contentR) / 2f

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = dp(16.5f)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = inkBlack
        val titleY = insetTop + dp(24f)
        canvas.drawText("હાજરી કાર્ડ", cx, titleY, textPaint)

        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, data.year)
            set(Calendar.MONTH, data.monthZeroBased)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val monthLabel = SimpleDateFormat("MMM yyyy", Locale.US).format(cal.time)

        val y1 = titleY + dp(24f)
        val y2 = y1 + dp(24f)
        val y3 = y2 + dp(24f)
        val y4 = y3 + dp(24f)

        rulePaint.strokeWidth = dp(1.0f)
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = dp(9.5f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

        val lbl1 = "કારીગરનું નામ"
        canvas.drawText(lbl1, contentL, y1, textPaint)
        canvas.drawLine(contentL + textPaint.measureText(lbl1) + dp(4f), y1 + dp(2f), contentR, y1 + dp(2f), rulePaint)

        textPaint.textSize = dp(11.5f)
        canvas.drawText(data.workerName.take(20), contentL + dp(4f), y2 - dp(3f), textPaint)
        canvas.drawLine(contentL, y2 + dp(2f), contentR, y2 + dp(2f), rulePaint)

        textPaint.textSize = dp(9.5f)
        val lbl2 = "ઠેકાણું"
        canvas.drawText(lbl2, contentL, y3, textPaint)
        val l2End = contentL + textPaint.measureText(lbl2) + dp(4f)
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        canvas.drawText(data.workerSubtitle.take(18), l2End + dp(3f), y3 - dp(1f), textPaint)
        canvas.drawLine(l2End, y3 + dp(2f), contentR, y3 + dp(2f), rulePaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val lbl3 = "માસ"
        canvas.drawText(lbl3, contentL, y4, textPaint)
        val l3End = contentL + textPaint.measureText(lbl3) + dp(4f)
        canvas.drawText(monthLabel, l3End + dp(4f), y4 - dp(1f), textPaint)
        canvas.drawLine(l3End, y4 + dp(2f), contentR, y4 + dp(2f), rulePaint)

        val boxTop = y4 + dp(11f)
        val boxBot = h - insetBot - dp(8f)
        val boxRect = RectF(contentL, boxTop, contentR, boxBot)
        framePaint.strokeWidth = dp(1.1f)
        canvas.drawRoundRect(boxRect, dp(11f), dp(11f), framePaint)

        textPaint.textSize = dp(9.2f)
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("સંસ્થાનું નામ :-", boxRect.left + dp(7f), boxRect.top + dp(15f), textPaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = dp(11.5f)
        canvas.drawText(data.companyName.take(18), boxRect.centerX() - dp(4f), boxRect.centerY() + dp(9f), textPaint)

        canvas.save()
        canvas.rotate(-90f, boxRect.right - dp(6.5f), boxRect.centerY() + dp(6f))
        textPaint.textSize = dp(6.6f)
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textPaint.color = inkSoft
        canvas.drawText("AUTO HAJRI • SURAT.", boxRect.right - dp(6.5f), boxRect.centerY() + dp(6f), textPaint)
        canvas.restore()
    }

    private fun renderInsideHalfPage(canvas: Canvas, data: CardPageData, w: Float, h: Float, isRightHalf: Boolean) {
        drawMattePinkPaper(canvas, w, h)

        val padY = dp(8f)
        val padOuter = dp(7f)
        val r = dp(10f)

        pathBuf.reset()
        if (!isRightHalf) {
            pathBuf.moveTo(w, padY)
            pathBuf.lineTo(padOuter + r, padY)
            pathBuf.quadTo(padOuter, padY, padOuter, padY + r)
            pathBuf.lineTo(padOuter, h - padY - r)
            pathBuf.quadTo(padOuter, h - padY, padOuter + r, h - padY)
            pathBuf.lineTo(w, h - padY)
        } else {
            pathBuf.moveTo(0f, padY)
            pathBuf.lineTo(w - padOuter - r, padY)
            pathBuf.quadTo(w - padOuter, padY, w - padOuter, padY + r)
            pathBuf.lineTo(w - padOuter, h - padY - r)
            pathBuf.quadTo(w - padOuter, h - padY, w - padOuter - r, h - padY)
            pathBuf.lineTo(0f, h - padY)
        }
        framePaint.strokeWidth = dp(1.35f)
        canvas.drawPath(pathBuf, framePaint)

        val tLeft = if (!isRightHalf) padOuter else 0f
        val tRight = if (!isRightHalf) w else w - padOuter
        val tw = tRight - tLeft
        val headerH = dp(17f)
        val colHeaderH = dp(14f)
        val headerBot = padY + headerH
        val colBot = headerBot + colHeaderH
        val tableBot = h - padY

        rulePaint.strokeWidth = dp(0.9f)
        canvas.drawLine(tLeft, headerBot, tRight, headerBot, rulePaint)
        canvas.drawLine(tLeft, colBot, tRight, colBot, rulePaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = dp(8.2f)
        textPaint.color = inkBlack
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, data.year)
            set(Calendar.MONTH, data.monthZeroBased)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        if (!isRightHalf) {
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("કારીગરનું નામ: ${data.workerName.take(12)}", tLeft + dp(5f), padY + dp(12f), textPaint)
        } else {
            val shortM = SimpleDateFormat("MMM", Locale.US).format(cal.time)
            val yy = (data.year % 100).toString().padStart(2, '0')
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("માસ  $shortM  ૨૦$yy", (tLeft + tRight) / 2f, padY + dp(12f), textPaint)
        }

        val colFracs = floatArrayOf(0f, 0.19f, 0.41f, 0.61f, 0.81f, 1.0f)
        val colLabels = arrayOf("તા.", "હાજર", "ઓ.ટા.", "ઉપાડ", "સહી")
        textPaint.textSize = dp(7.4f)
        textPaint.textAlign = Paint.Align.CENTER
        for (c in 0 until 5) {
            val cx = tLeft + tw * (colFracs[c] + colFracs[c + 1]) / 2f
            canvas.drawText(colLabels[c], cx, headerBot + dp(10.2f), textPaint)
            if (c > 0) {
                val vx = tLeft + tw * colFracs[c]
                canvas.drawLine(vx, headerBot, vx, tableBot, rulePaint)
            }
        }

        val rowsPerHalf = 17
        val rH = (tableBot - colBot) / rowsPerHalf
        val stats = computeMonthStats(data)
        val totalUnits = stats[0]
        val ppCount = stats[2].toInt()
        val verifiedCount = data.recordsMap.values.count {
            it.status == "PRESENT" || (it.status == "DOUBLE" || it.status == "DOUBLE_DUTY") || it.status == "SHIFT_CHANGE"
        }

        val startDay = if (!isRightHalf) 1 else 16
        for (rIdx in 0 until rowsPerHalf) {
            val ryTop = colBot + rIdx * rH
            val ryBot = ryTop + rH
            val ryText = ryTop + rH * 0.74f
            if (rIdx > 0) {
                rulePaint.strokeWidth = dp(0.7f)
                canvas.drawLine(tLeft, ryTop, tRight, ryTop, rulePaint)
            }

            if (isRightHalf && rIdx == 16) {
                val totalBg = Paint().apply { color = Color.argb(24, 48, 12, 52) }
                canvas.drawRect(tLeft, ryTop, tRight, ryBot, totalBg)
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = dp(6.8f)
                textPaint.color = inkBlack
                textPaint.textAlign = Paint.Align.CENTER
                canvas.drawText("ટોટલ", tLeft + tw * 0.095f, ryText, textPaint)

                val unitText = if (totalUnits % 1.0 == 0.0) "${totalUnits.toInt()}P" else String.format(Locale.US, "%.1fP", totalUnits)
                textPaint.color = inkGreen
                canvas.drawText(unitText, tLeft + tw * 0.30f, ryText, textPaint)
                if (ppCount > 0) {
                    textPaint.color = inkBlue
                    canvas.drawText("${ppCount}PP", tLeft + tw * 0.51f, ryText, textPaint)
                }
                if (data.upadAmount > 0) {
                    textPaint.color = inkBlack
                    canvas.drawText("${data.upadAmount}", tLeft + tw * 0.71f, ryText, textPaint)
                }
                textPaint.color = inkGreen
                canvas.drawText("${verifiedCount}✓", tLeft + tw * 0.905f, ryText, textPaint)
                continue
            }

            if (!isRightHalf && rIdx >= 15) continue

            val dayNum = startDay + rIdx
            if (dayNum > maxDay) continue

            val dateStr = String.format(Locale.US, "%04d-%02d-%02d", data.year, data.monthZeroBased + 1, dayNum)
            val rec = data.recordsMap[dateStr]
            val isToday = dateStr == data.todayStr
            val isSelected = dateStr == data.selectedDateStr

            if (isToday) {
                val hi = Paint().apply { color = Color.argb(38, 255, 255, 255) }
                canvas.drawRect(tLeft, ryTop, tRight, ryBot, hi)
            }
            if (isSelected) {
                val sel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = inkBlue
                    strokeWidth = dp(1.1f)
                }
                canvas.drawRect(tLeft + dp(0.8f), ryTop + dp(0.5f), tRight - dp(0.8f), ryBot - dp(0.5f), sel)
            }

            textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textPaint.textSize = dp(7.6f)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = if (isToday) inkBlue else inkBlack
            canvas.drawText(dayNum.toString(), tLeft + tw * 0.095f, ryText, textPaint)

            val (stTxt, stCol) = when (rec?.status) {
                "PRESENT" -> "P" to inkGreen
                "DOUBLE", "DOUBLE_DUTY" -> "PP" to inkBlue
                "SHIFT_CHANGE" -> "P⇄" to inkAmber
                "ABSENT" -> "A" to inkRed
                else -> (if (dateStr < data.todayStr) "·" else "") to inkSoft
            }
            if (stTxt.isNotEmpty()) {
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = dp(7.8f)
                textPaint.color = stCol
                canvas.drawText(stTxt, tLeft + tw * 0.30f, ryText, textPaint)
            }

            if ((rec?.status == "DOUBLE" || rec?.status == "DOUBLE_DUTY")) {
                textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textPaint.textSize = dp(6.8f)
                textPaint.color = inkBlue
                canvas.drawText("12H", tLeft + tw * 0.51f, ryText, textPaint)
            }

            if (rec?.status == "PRESENT" || (rec?.status == "DOUBLE" || rec?.status == "DOUBLE_DUTY") || rec?.status == "SHIFT_CHANGE") {
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = dp(7.6f)
                textPaint.color = inkGreen
                canvas.drawText("✓", tLeft + tw * 0.905f, ryText, textPaint)
            }
        }

        // Clean razor-thin spine hairline only (ZERO mid-page shadow!)
        if (!isRightHalf) {
            canvas.drawLine(w - dp(0.3f), padY, w - dp(0.3f), h - padY, hairlinePaint)
        }
    }

    private fun renderBackCoverPage(canvas: Canvas, data: CardPageData, w: Float, h: Float) {
        drawMattePinkPaper(canvas, w, h)

        val insetTop = dp(12f)
        val insetBot = dp(12f)
        val insetLeft = dp(9f)
        val r = dp(12f)

        pathBuf.reset()
        pathBuf.moveTo(w, insetTop)
        pathBuf.lineTo(insetLeft + r, insetTop)
        pathBuf.quadTo(insetLeft, insetTop, insetLeft, insetTop + r)
        pathBuf.lineTo(insetLeft, h - insetBot - r)
        pathBuf.quadTo(insetLeft, h - insetBot, insetLeft + r, h - insetBot)
        pathBuf.lineTo(w, h - insetBot)
        framePaint.strokeWidth = dp(1.5f)
        canvas.drawPath(pathBuf, framePaint)

        val contentL = insetLeft + dp(8f)
        val contentR = w - dp(9f)

        val stats = computeMonthStats(data)
        val totalUnits = stats[0]
        val pCount = stats[1].toInt()
        val ppCount = stats[2].toInt()
        val scCount = stats[3].toInt()
        val absCount = stats[4].toInt()
        val grossPay = if (data.dailyRate > 0) (totalUnits * data.dailyRate).toInt() else 0
        val afterExp = if (grossPay > 0) (grossPay - data.expensesAmount).coerceAtLeast(0) else 0
        val netPay = if (grossPay > 0) (afterExp - data.upadAmount).coerceAtLeast(0) else 0
        val unitStr = if (totalUnits % 1.0 == 0.0) "${totalUnits.toInt()} P" else String.format(Locale.US, "%.1f P", totalUnits)

        val rows = listOf(
            "કુલ દિવસ" to unitStr,
            "રોજનો દર" to (if (data.dailyRate > 0) "₹${data.dailyRate}" else "—"),
            "ઉપાડ" to (if (data.upadAmount > 0) "₹${data.upadAmount}" else "—"),
            "કુલ પગાર" to (if (grossPay > 0) "₹$grossPay" else "Auto"),
            "ખર્ચી બાદ" to (if (grossPay > 0) "₹$afterExp" else "—"),
            "બાકી રકમ" to (if (grossPay > 0) "₹$netPay" else unitStr)
        )

        var y = insetTop + dp(21f)
        val stepY = dp(22f)
        rulePaint.strokeWidth = dp(0.95f)

        rows.forEachIndexed { idx, (label, value) ->
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = dp(9.3f)
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = inkBlack
            canvas.drawText(label, contentL, y, textPaint)

            val lblEnd = contentL + textPaint.measureText(label) + dp(5f)
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = if (idx == 0 || idx == 5) inkGreen else inkBlack
            canvas.drawText(value, contentR - dp(2f), y - dp(1.5f), textPaint)
            canvas.drawLine(lblEnd, y + dp(2f), contentR, y + dp(2f), rulePaint)
            y += stepY
        }

        val boxTop = y - dp(2f)
        val boxBot = h - insetBot - dp(9f)
        val boxRect = RectF(contentL, boxTop, contentR, boxBot)
        framePaint.strokeWidth = dp(1.1f)
        canvas.drawRoundRect(boxRect, dp(12f), dp(12f), framePaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textPaint.textSize = dp(8.5f)
        textPaint.color = inkGreen
        canvas.drawText("AUTO HAJRI • VERIFIED", boxRect.centerX(), boxRect.centerY() - dp(4f), textPaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = dp(8.2f)
        textPaint.color = inkSoft
        canvas.drawText("P:$pCount  PP:$ppCount  P⇄:$scCount  A:$absCount", boxRect.centerX(), boxRect.centerY() + dp(10f), textPaint)
    }

    private fun computeMonthStats(data: CardPageData): DoubleArray {
        var totalUnits = 0.0
        var pCount = 0.0
        var ppCount = 0.0
        var scCount = 0.0
        var absCount = 0.0
        data.recordsMap.values.forEach { rec ->
            when (rec.status) {
                "PRESENT" -> { pCount += 1.0; totalUnits += 1.0 }
                "DOUBLE", "DOUBLE_DUTY" -> { ppCount += 1.0; totalUnits += 2.0 }
                "SHIFT_CHANGE" -> { scCount += 1.0; totalUnits += 1.0 }
                "ABSENT" -> absCount += 1.0
            }
        }
        return doubleArrayOf(totalUnits, pCount, ppCount, scCount, absCount)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (currentData == null) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        computePageMetrics(w, h)
        ensurePageBitmaps()

        val front = bmpFront ?: return
        val inLeft = bmpInsideLeft ?: return
        val inRight = bmpInsideRight ?: return
        val back = bmpBack ?: return

        val p = bookProgress.coerceIn(0f, 2f)
        val cx = w / 2f
        val top = pageTop
        val midY = top + pageH / 2f

        val spineX = when {
            p <= 1f -> (cx - pageW / 2f) + (pageW / 2f) * p
            else -> cx + (pageW / 2f) * (p - 1f)
        }

        // Track exact visible card bounds (in unzoomed local coords) for accurate outside-tap vanish
        val visL = when {
            p <= 0.5f -> spineX
            else -> spineX - pageW
        }
        val visR = when {
            p < 1.5f -> spineX + pageW
            else -> spineX
        }
        visibleCardBounds.set(visL, top, visR, top + pageH)

        // Update hit-test rects for date rows
        val colTop = top + dp(8f) + dp(17f) + dp(14f)
        val tableBot = top + pageH - dp(8f)
        leftTableRect.set(spineX - pageW + dp(7f), colTop, spineX, tableBot)
        rightTableRect.set(spineX, colTop, spineX + pageW - dp(7f), tableBot)
        rowHeight = (tableBot - colTop) / 17f

        // Apply Pinch-to-Zoom & Pan transform cleanly around view center
        canvas.save()
        canvas.translate(panX, panY)
        canvas.scale(zoomScale, zoomScale, cx, midY)

        // Distinct 2-layer physical elevation shadow so pink card pops cleanly from background
        shadowPaint.color = Color.argb(95, 10, 4, 14)
        shadowPaint.setShadowLayer(dp(22f), 0f, dp(10f), Color.argb(135, 8, 4, 12))
        canvas.drawRect(visL + dp(1.5f), top + dp(2f), visR - dp(1.5f), top + pageH, shadowPaint)
        shadowPaint.setShadowLayer(dp(7f), 0f, dp(3f), Color.argb(120, 12, 4, 16))
        canvas.drawRect(visL + dp(1f), top + dp(1f), visR - dp(1f), top + pageH, shadowPaint)
        shadowPaint.clearShadowLayer()

        if (p <= 1f) {
            // PHASE 1: Front Cover (0.0) unfolding open into Inside Spread (1.0)
            canvas.drawBitmap(inRight, spineX, top, null)

            // Subtle natural shadow only while cover is mid-turn (0 at rest!)
            val foldSin = sin(p * Math.PI).toFloat()
            if (foldSin > 0.02f) {
                val underAlpha = (foldSin * 42f).toInt().coerceIn(0, 48)
                canvas.drawRect(spineX, top, spineX + pageW, top + pageH, Paint().apply { color = Color.argb(underAlpha, 22, 6, 24) })
            }

            canvas.save()
            camera3d.save()
            camera3d.setLocation(0f, 0f, -28f)
            if (p <= 0.5f) {
                val angleDeg = -p * 180f
                camera3d.rotateY(angleDeg)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                canvas.drawBitmap(front, spineX, top, null)

                val shadeAlpha = (sin(Math.toRadians(abs(angleDeg).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX, top, spineX + pageW, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            } else {
                val backAngle = (1f - p) * 180f
                camera3d.rotateY(backAngle)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                canvas.drawBitmap(inLeft, spineX - pageW, top, null)

                val shadeAlpha = (sin(Math.toRadians(abs(backAngle).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            }
            canvas.restore()
        } else {
            // PHASE 2: Inside Spread (1.0) folding shut into Back Cover (2.0)
            val q = p - 1f
            canvas.drawBitmap(inLeft, spineX - pageW, top, null)

            val foldSin = sin(q * Math.PI).toFloat()
            if (foldSin > 0.02f) {
                val underAlpha = (foldSin * 42f).toInt().coerceIn(0, 48)
                canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(underAlpha, 22, 6, 24) })
            }

            canvas.save()
            camera3d.save()
            camera3d.setLocation(0f, 0f, -28f)
            if (q <= 0.5f) {
                val angleDeg = -q * 180f
                camera3d.rotateY(angleDeg)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                canvas.drawBitmap(inRight, spineX, top, null)

                val shadeAlpha = (sin(Math.toRadians(abs(angleDeg).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX, top, spineX + pageW, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            } else {
                val backAngle = (1f - q) * 180f
                camera3d.rotateY(backAngle)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                canvas.drawBitmap(back, spineX - pageW, top, null)

                val shadeAlpha = (sin(Math.toRadians(abs(backAngle).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            }
            canvas.restore()
        }

        canvas.restore()
    }

    private fun animateBookTo(target: Float) {
        flipAnimator?.cancel()
        val start = bookProgress
        val dist = abs(target - start)
        // Slow, weighty cardstock flip (~760ms - 920ms)
        val duration = (dist * 880f).toLong().coerceIn(340L, 920L)
        flipAnimator = ValueAnimator.ofFloat(start, target).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator(2.1f)
            addUpdateListener {
                bookProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    bookProgress = target
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                }
            })
            start()
        }
    }

    private fun animateZoomTo(targetScale: Float) {
        zoomAnimator?.cancel()
        val startScale = zoomScale
        val startPanX = panX
        val startPanY = panY
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                val f = it.animatedValue as Float
                zoomScale = startScale + (targetScale - startScale) * f
                if (targetScale <= 1.01f) {
                    panX = startPanX * (1f - f)
                    panY = startPanY * (1f - f)
                } else {
                    clampPan()
                }
                invalidate()
            }
            start()
        }
    }

    private fun screenToCardCoords(sx: Float, sy: Float): Pair<Float, Float> {
        val cx = width / 2f
        val midY = pageTop + pageH / 2f
        val lx = (sx - panX - cx) / zoomScale + cx
        val ly = (sy - panY - midY) / zoomScale + midY
        return lx to ly
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (currentData == null) return super.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)
        if (isScaling || event.pointerCount > 1) {
            isDraggingFlip = false
            isPanning = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                startProgress = bookProgress
                isDraggingFlip = false
                isPanning = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = event.x - downX
                val dy = event.y - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    longPressHandler.removeCallbacks(backCoverLongPressRunnable)
                }

                // When zoomed in, 1-finger drag pans smoothly instead of flipping
                if (zoomScale > 1.04f) {
                    if (!isPanning && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isPanning = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (isPanning) {
                        panX += (event.x - lastTouchX)
                        panY += (event.y - lastTouchY)
                        clampPan()
                        lastTouchX = event.x
                        lastTouchY = event.y
                        invalidate()
                        return true
                    }
                } else {
                    if (!isDraggingFlip && abs(dx) > touchSlop * 1.4f && abs(dx) > abs(dy) * 1.25f) {
                        val (lx, ly) = screenToCardCoords(downX, downY)
                        if (visibleCardBounds.contains(lx, ly)) {
                            isDraggingFlip = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            flipAnimator?.cancel()
                        }
                    }
                    if (isDraggingFlip) {
                        // Calm, weighty drag sensitivity (1.65x page width)
                        val span = (pageW * 1.65f).coerceAtLeast(1f)
                        bookProgress = (startProgress - dx / span).coerceIn(0f, 2f)
                        invalidate()
                        return true
                    }
                }
                lastTouchX = event.x
                lastTouchY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                parent?.requestDisallowInterceptTouchEvent(false)

                if (isDraggingFlip) {
                    isDraggingFlip = false
                    val target = when {
                        vx < -720f -> (kotlin.math.floor(startProgress + 0.05f) + 1f).coerceAtMost(2f)
                        vx > 720f -> (kotlin.math.ceil(startProgress - 0.05f) - 1f).coerceAtLeast(0f)
                        else -> kotlin.math.round(bookProgress).coerceIn(0f, 2f)
                    }
                    animateBookTo(target)
                    return true
                }
                if (isPanning) {
                    isPanning = false
                    return true
                }
                longPressHandler.removeCallbacks(backCoverLongPressRunnable)
                if (longPressTriggered) {
                    longPressTriggered = false
                    return true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    handleSingleOrDoubleTap(event.x, event.y)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleSingleOrDoubleTap(sx: Float, sy: Float) {
        val (lx, ly) = screenToCardCoords(sx, sy)

        // 1. Tapped OUTSIDE the visible card -> vanish!
        if (!visibleCardBounds.contains(lx, ly)) {
            onOutsideCardTapped?.invoke()
            return
        }

        // 2. Check secret 5-tap on top title region of card
        if (ly >= pageTop && ly <= pageTop + dp(44f)) {
            val now = System.currentTimeMillis()
            if (now - lastSecretTapMs > 1800L) secretTapCount = 0
            lastSecretTapMs = now
            secretTapCount++
            if (secretTapCount >= 5) {
                secretTapCount = 0
                onSecretTitleFiveTap?.invoke()
                return
            }
        }

        // 3. Inside Spread Date Row 2-Tap Interaction:
        //    1st tap selects the row; 2nd tap on the SAME selected row opens the Selfie Proof Window!
        val data = currentData
        if (data != null && bookProgress in 0.85f..1.15f && rowHeight > 0f) {
            val cal = Calendar.getInstance().apply {
                set(Calendar.YEAR, data.year)
                set(Calendar.MONTH, data.monthZeroBased)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            val dayNum = when {
                leftTableRect.contains(lx, ly) -> {
                    val r = ((ly - leftTableRect.top) / rowHeight).toInt()
                    if (r in 0..14) 1 + r else -1
                }
                rightTableRect.contains(lx, ly) -> {
                    val r = ((ly - rightTableRect.top) / rowHeight).toInt()
                    if (r in 0..15) 16 + r else -1
                }
                else -> -1
            }
            if (dayNum in 1..maxDay) {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                val dateStr = String.format(Locale.US, "%04d-%02d-%02d", data.year, data.monthZeroBased + 1, dayNum)
                if (dateStr == data.selectedDateStr) {
                    onSelectedDateSecondTap?.invoke(dateStr)
                } else {
                    onDateTapped?.invoke(dateStr)
                }
                return
            }
        }

        // 3b. Tap top-right Month Header ("માસ ...") on Inside Spread -> Open Month Picker!
        if (bookProgress in 0.85f..1.15f && lx > width / 2f && ly >= pageTop && ly <= pageTop + dp(28f)) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onMonthHeaderTap?.invoke()
            return
        }

        // 4. Double-tap on Back Cover -> Edit Hisab (Rate/Upad/Expenses); on Front Cover -> Zoom toggle. Single tap NEVER flips!
        val now = System.currentTimeMillis()
        if (now - lastTapUpMs < 300L && abs(sx - lastTapUpX) < dp(34f) && abs(sy - lastTapUpY) < dp(34f)) {
            lastTapUpMs = 0L
            if (bookProgress > 1.75f && onBackCoverDoubleTap != null) {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onBackCoverDoubleTap?.invoke()
            } else {
                animateZoomTo(if (zoomScale > 1.25f) 1f else 1.9f)
            }
            return
        }
        lastTapUpMs = now
        lastTapUpX = sx
        lastTapUpY = sy
    }
}
