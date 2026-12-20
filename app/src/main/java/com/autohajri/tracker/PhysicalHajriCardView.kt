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
import android.os.Handler
import android.os.Looper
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
import kotlin.math.min
import kotlin.math.sin

/**
 * V11.26 All-Device Full-Screen Proportional Surat Pink Bi-Fold Hajri Card:
 * - Adapts proportionally to EVERY Android screen size (320dp budget phones -> 412dp tall phones -> tablets).
 * - Exact 1 : 1.58 cover aspect ratio across ALL 4 pages (Front Cover, Inside 1-15, Inside 16-31, Back Cover).
 * - Closed Front/Back Cover fills ~86% screen width (capped at 78% height); Open Spread smoothly fits 94% screen width.
 * - Razor-sharp high-res page bitmaps with proportional typography (zero clipping, zero fake lighting, zero mid-shadow).
 * - Standout Royal Blue 'P' (#0B3D91) & '✓' on matte pink cardstock.
 * - Future dates (> today) are 100% non-interactive; 1st tap selects Today/Past row, 2nd tap opens Selfie Window.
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
        val expensesAmount: Int = 0,
        val activeLoomDates: Set<String> = emptySet(),
        val pendingSelfieDates: Set<String> = emptySet()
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

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val aspectRatio = 1.58f

    // Continuous physical booklet state: 0f = Front Cover, 1f = Open Inside Spread, 2f = Back Cover
    private var bookProgress = 0f
    private var flipAnimator: ValueAnimator? = null

    // Pinch-to-Zoom & Pan state
    private var zoomScale = 1f
    private var panX = 0f
    private var panY = 0f
    private var currentFitScale = 1f
    private var zoomAnimator: ValueAnimator? = null
    private var isScaling = false
    private var isPanning = false
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastTapUpMs = 0L
    private var lastTapUpX = 0f
    private var lastTapUpY = 0f

    private val longPressHandler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private val backCoverLongPressRunnable = Runnable {
        if (bookProgress > 1.75f && !isDraggingFlip && !isPanning && !isScaling) {
            longPressTriggered = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onBackCoverLongPress?.invoke()
        }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isScaling = true
            isDraggingFlip = false
            longPressHandler.removeCallbacks(backCoverLongPressRunnable)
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

    // Exact proportional page geometry
    private var pageW = 0f
    private var pageH = 0f
    private var pageTop = 0f
    private var closedScale = 1f
    private var leftTableRect = RectF()
    private var rightTableRect = RectF()
    private var visibleCardBounds = RectF()
    private var rowHeight = 0f

    // High-res cached offscreen bitmaps (rendered at closed full-screen size for razor-sharp text!)
    private var bmpFront: Bitmap? = null
    private var bmpInsideLeft: Bitmap? = null
    private var bmpInsideRight: Bitmap? = null
    private var bmpBack: Bitmap? = null
    private var bitmapsDirty = true
    private var cachedBmpW = 0
    private var cachedBmpH = 0
    private val drawDstRect = RectF()

    private val camera3d = Camera()
    private val matrix3d = Matrix()

    // Pure Matte Surat Pink Cardstock Palette + Standout Royal Blue 'P'
    private val pinkMatte = Color.parseColor("#DA85D5")
    private val pinkEdge = Color.parseColor("#D57ED0")
    private val inkBlack = Color.parseColor("#18111E")
    private val inkSoft = Color.parseColor("#3A2942")
    private val inkBlueP = Color.parseColor("#0B3D91")      // Standout Royal Blue for P & ✓
    private val inkIndigoPP = Color.parseColor("#4C1D95")   // Deep Indigo for PP
    private val inkAmber = Color.parseColor("#7C2D12")      // Amber-Brown for P⇄
    private val inkRed = Color.parseColor("#991B1B")        // Crimson for A

    private val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = inkBlack
    }
    private val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = inkBlack
    }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, 24, 17, 30)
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
        val pw = 520
        val ph = (pw * aspectRatio).toInt()
        val pad = 32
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
        c.drawBitmap(leftBmp, pad.toFloat(), pad.toFloat(), bmpPaint)
        c.drawBitmap(rightBmp, (pad + pw).toFloat(), pad.toFloat(), bmpPaint)
        c.drawBitmap(backBmp, ((totalW - pw) / 2f), (pad * 2 + ph).toFloat(), bmpPaint)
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
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(dp(260f).toInt())
        val hMode = MeasureSpec.getMode(heightMeasureSpec)
        val hSize = MeasureSpec.getSize(heightMeasureSpec)
        if (hMode == MeasureSpec.EXACTLY && hSize > 0) {
            setMeasuredDimension(w, hSize)
        } else {
            val openPW = (w * 0.94f) / 2f
            val openPH = openPW * aspectRatio
            val closedTargetH = (w * 0.86f) * aspectRatio
            val desiredH = (maxOf(openPH * 1.45f, closedTargetH * 1.16f)).toInt()
                .coerceAtMost((resources.displayMetrics.heightPixels * 0.92f).toInt())
            setMeasuredDimension(w, desiredH)
        }
    }

    private fun computePageMetrics(w: Float, h: Float) {
        // 100% proportional across ALL device screen sizes (budget 320dp -> tall 412dp -> tablets/landscape)
        val maxOpenW = (w * 0.94f) / 2f
        val maxOpenH = (h * 0.80f) / aspectRatio
        pageW = min(maxOpenW, maxOpenH).coerceAtLeast(60f)
        pageH = pageW * aspectRatio
        pageTop = (h - pageH) / 2f

        val maxClosedW = min(w * 0.86f, (h * 0.78f) / aspectRatio)
        closedScale = (maxClosedW / pageW).coerceIn(1f, 1.92f)
    }

    private fun clampPan() {
        val effScale = currentFitScale * zoomScale
        val maxPanX = (width * (effScale - 0.85f).coerceAtLeast(0.15f)) * 0.55f
        val maxPanY = (height * (effScale - 0.85f).coerceAtLeast(0.15f)) * 0.55f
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
        // Render offscreen bitmaps at closed full-screen resolution so text is always crisp!
        val bw = (pageW * closedScale).toInt().coerceIn(280, 1080)
        val bh = (bw * aspectRatio).toInt().coerceAtLeast(1)
        if (!bitmapsDirty && cachedBmpW == bw && cachedBmpH == bh && bmpFront != null) return

        recyclePages()
        cachedBmpW = bw
        cachedBmpH = bh

        bmpFront = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
            renderFrontCoverPage(Canvas(it), data, bw.toFloat(), bh.toFloat())
        }
        bmpInsideLeft = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, bw.toFloat(), bh.toFloat(), isRightHalf = false)
        }
        bmpInsideRight = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
            renderInsideHalfPage(Canvas(it), data, bw.toFloat(), bh.toFloat(), isRightHalf = true)
        }
        bmpBack = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also {
            renderBackCoverPage(Canvas(it), data, bw.toFloat(), bh.toFloat())
        }
        bitmapsDirty = false
    }

    private fun drawMattePinkPaper(canvas: Canvas, w: Float, h: Float) {
        val u = w / 185f
        paperPaint.shader = LinearGradient(0f, 0f, w, h, pinkMatte, pinkEdge, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, paperPaint)
        paperPaint.shader = null

        for (i in 0 until grainPoints.size step 2) {
            val gx = grainPoints[i] * w
            val gy = grainPoints[i + 1] * h
            canvas.drawCircle(gx, gy, 0.55f * u, if (i % 4 == 0) grainLightPaint else grainDarkPaint)
        }
        val rimOuter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#8C3A88")
            strokeWidth = 1.25f * u
        }
        canvas.drawRect(0.6f * u, 0.6f * u, w - 0.6f * u, h - 0.6f * u, rimOuter)
    }

    private fun renderFrontCoverPage(canvas: Canvas, data: CardPageData, w: Float, h: Float) {
        val u = w / 185f
        drawMattePinkPaper(canvas, w, h)

        val insetTop = 12f * u
        val insetBot = 12f * u
        val insetRight = 9f * u
        val r = 12f * u

        pathBuf.reset()
        pathBuf.moveTo(0f, insetTop)
        pathBuf.lineTo(w - insetRight - r, insetTop)
        pathBuf.quadTo(w - insetRight, insetTop, w - insetRight, insetTop + r)
        pathBuf.lineTo(w - insetRight, h - insetBot - r)
        pathBuf.quadTo(w - insetRight, h - insetBot, w - insetRight - r, h - insetBot)
        pathBuf.lineTo(0f, h - insetBot)
        framePaint.strokeWidth = 1.5f * u
        canvas.drawPath(pathBuf, framePaint)

        val contentL = 9f * u
        val contentR = w - insetRight - 8f * u
        val cx = (contentL + contentR) / 2f

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = 16.5f * u
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = inkBlack
        val titleY = insetTop + 24f * u
        canvas.drawText("હાજરી કાર્ડ", cx, titleY, textPaint)

        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, data.year)
            set(Calendar.MONTH, data.monthZeroBased)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val monthLabel = SimpleDateFormat("MMM yyyy", Locale.US).format(cal.time)

        val y1 = titleY + 24f * u
        val y2 = y1 + 24f * u
        val y3 = y2 + 24f * u
        val y4 = y3 + 24f * u

        rulePaint.strokeWidth = 1.0f * u
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 9.5f * u
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

        val lbl1 = "કારીગરનું નામ"
        canvas.drawText(lbl1, contentL, y1, textPaint)
        canvas.drawLine(contentL + textPaint.measureText(lbl1) + 4f * u, y1 + 2f * u, contentR, y1 + 2f * u, rulePaint)

        textPaint.textSize = 11.5f * u
        canvas.drawText(data.workerName.take(20), contentL + 4f * u, y2 - 3f * u, textPaint)
        canvas.drawLine(contentL, y2 + 2f * u, contentR, y2 + 2f * u, rulePaint)

        textPaint.textSize = 9.5f * u
        val lbl2 = "ઠેકાણું"
        canvas.drawText(lbl2, contentL, y3, textPaint)
        val l2End = contentL + textPaint.measureText(lbl2) + 4f * u
        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        canvas.drawText(data.workerSubtitle.take(18), l2End + 3f * u, y3 - 1f * u, textPaint)
        canvas.drawLine(l2End, y3 + 2f * u, contentR, y3 + 2f * u, rulePaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        val lbl3 = "માસ"
        canvas.drawText(lbl3, contentL, y4, textPaint)
        val l3End = contentL + textPaint.measureText(lbl3) + 4f * u
        canvas.drawText(monthLabel, l3End + 4f * u, y4 - 1f * u, textPaint)
        canvas.drawLine(l3End, y4 + 2f * u, contentR, y4 + 2f * u, rulePaint)

        val boxTop = y4 + 11f * u
        val boxBot = h - insetBot - 8f * u
        val boxRect = RectF(contentL, boxTop, contentR, boxBot)
        framePaint.strokeWidth = 1.1f * u
        canvas.drawRoundRect(boxRect, 11f * u, 11f * u, framePaint)

        textPaint.textSize = 9.2f * u
        textPaint.textAlign = Paint.Align.LEFT
        canvas.drawText("સંસ્થાનું નામ :-", boxRect.left + 7f * u, boxRect.top + 15f * u, textPaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 11.5f * u
        canvas.drawText(data.companyName.take(18), boxRect.centerX() - 4f * u, boxRect.centerY() + 9f * u, textPaint)

        canvas.save()
        canvas.rotate(-90f, boxRect.right - 6.5f * u, boxRect.centerY() + 6f * u)
        textPaint.textSize = 6.6f * u
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textPaint.color = inkSoft
        canvas.drawText("AUTO HAJRI • SURAT.", boxRect.right - 6.5f * u, boxRect.centerY() + 6f * u, textPaint)
        canvas.restore()
    }

    private fun renderInsideHalfPage(canvas: Canvas, data: CardPageData, w: Float, h: Float, isRightHalf: Boolean) {
        val u = w / 185f
        drawMattePinkPaper(canvas, w, h)

        val padY = 8f * u
        val padOuter = 7f * u
        val r = 10f * u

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
        framePaint.strokeWidth = 1.35f * u
        canvas.drawPath(pathBuf, framePaint)

        val tLeft = if (!isRightHalf) padOuter else 0f
        val tRight = if (!isRightHalf) w else w - padOuter
        val tw = tRight - tLeft
        val headerH = 17f * u
        val colHeaderH = 14f * u
        val headerBot = padY + headerH
        val colBot = headerBot + colHeaderH
        val tableBot = h - padY

        rulePaint.strokeWidth = 0.9f * u
        canvas.drawLine(tLeft, headerBot, tRight, headerBot, rulePaint)
        canvas.drawLine(tLeft, colBot, tRight, colBot, rulePaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = 8.2f * u
        textPaint.color = inkBlack
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, data.year)
            set(Calendar.MONTH, data.monthZeroBased)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val maxDay = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        if (!isRightHalf) {
            textPaint.textAlign = Paint.Align.LEFT
            val fullHeader = "કારીગરનું નામ: ${data.workerName.take(28)}"
            val maxHeaderW = (tRight - tLeft) - 10f * u
            val origSize = textPaint.textSize
            var fitSize = origSize
            while (fitSize > 5.4f * u && textPaint.measureText(fullHeader) > maxHeaderW) {
                fitSize -= 0.35f * u
                textPaint.textSize = fitSize
            }
            canvas.drawText(fullHeader, tLeft + 5f * u, padY + 12f * u, textPaint)
            textPaint.textSize = origSize
        } else {
            val shortM = SimpleDateFormat("MMM", Locale.US).format(cal.time)
            val yy = (data.year % 100).toString().padStart(2, '0')
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("માસ  $shortM  ૨૦$yy", (tLeft + tRight) / 2f, padY + 12f * u, textPaint)
        }

        val colFracs = floatArrayOf(0f, 0.19f, 0.41f, 0.61f, 0.81f, 1.0f)
        val colLabels = arrayOf("તા.", "હાજર", "ઓ.ટા.", "ઉપાડ", "સહી")
        textPaint.textSize = 7.4f * u
        textPaint.textAlign = Paint.Align.CENTER
        for (c in 0 until 5) {
            val cx = tLeft + tw * (colFracs[c] + colFracs[c + 1]) / 2f
            canvas.drawText(colLabels[c], cx, headerBot + 10.2f * u, textPaint)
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
            it.status == "PRESENT" || it.status == "DOUBLE" || it.status == "DOUBLE_DUTY" || it.status == "SHIFT_CHANGE"
        }

        val startDay = if (!isRightHalf) 1 else 16
        for (rIdx in 0 until rowsPerHalf) {
            val ryTop = colBot + rIdx * rH
            val ryBot = ryTop + rH
            val ryText = ryTop + rH * 0.74f
            if (rIdx > 0) {
                rulePaint.strokeWidth = 0.7f * u
                canvas.drawLine(tLeft, ryTop, tRight, ryTop, rulePaint)
            }

            if (isRightHalf && rIdx == 16) {
                val totalBg = Paint().apply { color = Color.argb(24, 48, 12, 52) }
                canvas.drawRect(tLeft, ryTop, tRight, ryBot, totalBg)
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 6.8f * u
                textPaint.color = inkBlack
                textPaint.textAlign = Paint.Align.CENTER
                canvas.drawText("ટોટલ", tLeft + tw * 0.095f, ryText, textPaint)

                val unitText = if (totalUnits % 1.0 == 0.0) "${totalUnits.toInt()}P" else String.format(Locale.US, "%.1fP", totalUnits)
                textPaint.color = inkBlueP
                canvas.drawText(unitText, tLeft + tw * 0.30f, ryText, textPaint)
                if (ppCount > 0) {
                    textPaint.color = inkIndigoPP
                    canvas.drawText("${ppCount}PP", tLeft + tw * 0.51f, ryText, textPaint)
                }
                if (data.upadAmount > 0) {
                    textPaint.color = inkBlack
                    canvas.drawText("${data.upadAmount}", tLeft + tw * 0.71f, ryText, textPaint)
                }
                textPaint.color = inkBlueP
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
                val hi = Paint().apply { color = Color.argb(40, 255, 255, 255) }
                canvas.drawRect(tLeft, ryTop, tRight, ryBot, hi)
            }
            if (isSelected) {
                val sel = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = inkBlueP
                    strokeWidth = 1.3f * u
                }
                canvas.drawRect(tLeft + 0.8f * u, ryTop + 0.5f * u, tRight - 0.8f * u, ryBot - 0.5f * u, sel)
            }

            textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textPaint.textSize = 7.6f * u
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = if (isToday) inkBlueP else inkBlack
            canvas.drawText(dayNum.toString(), tLeft + tw * 0.095f, ryText, textPaint)

            // Standout Royal Blue 'P' (#0B3D91)!
            val (stTxt, stCol) = when (rec?.status) {
                "PRESENT" -> "P" to inkBlueP
                "DOUBLE", "DOUBLE_DUTY" -> "PP" to inkIndigoPP
                "SHIFT_CHANGE" -> "P⇄" to inkAmber
                "ABSENT" -> "A" to inkRed
                else -> (if (dateStr < data.todayStr) "·" else "") to inkSoft
            }
            if (stTxt.isNotEmpty()) {
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 8.4f * u
                textPaint.color = stCol
                canvas.drawText(stTxt, tLeft + tw * 0.30f, ryText, textPaint)
            }

            if (rec?.status == "DOUBLE" || rec?.status == "DOUBLE_DUTY") {
                textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textPaint.textSize = 6.8f * u
                textPaint.color = inkIndigoPP
                canvas.drawText("12H", tLeft + tw * 0.51f, ryText, textPaint)
            }

            val isLoomActive = (dateStr == data.todayStr) && (dateStr in data.activeLoomDates)
            if (!isLoomActive && (rec?.status == "PRESENT" || rec?.status == "DOUBLE" || rec?.status == "DOUBLE_DUTY" || rec?.status == "SHIFT_CHANGE")) {
                textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textPaint.textSize = 8.0f * u
                textPaint.color = inkBlueP
                canvas.drawText("✓", tLeft + tw * 0.905f, ryText, textPaint)
            }
        }

        if (!isRightHalf) {
            hairlinePaint.strokeWidth = 0.6f * u
            canvas.drawLine(w - 0.3f * u, padY, w - 0.3f * u, h - padY, hairlinePaint)
        }
    }

    private fun renderBackCoverPage(canvas: Canvas, data: CardPageData, w: Float, h: Float) {
        val u = w / 185f
        drawMattePinkPaper(canvas, w, h)

        val insetTop = 12f * u
        val insetBot = 12f * u
        val insetLeft = 9f * u
        val r = 12f * u

        pathBuf.reset()
        pathBuf.moveTo(w, insetTop)
        pathBuf.lineTo(insetLeft + r, insetTop)
        pathBuf.quadTo(insetLeft, insetTop, insetLeft, insetTop + r)
        pathBuf.lineTo(insetLeft, h - insetBot - r)
        pathBuf.quadTo(insetLeft, h - insetBot, insetLeft + r, h - insetBot)
        pathBuf.lineTo(w, h - insetBot)
        framePaint.strokeWidth = 1.5f * u
        canvas.drawPath(pathBuf, framePaint)

        val contentL = insetLeft + 8f * u
        val contentR = w - 9f * u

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

        var y = insetTop + 21f * u
        val stepY = 22f * u
        rulePaint.strokeWidth = 0.95f * u

        rows.forEachIndexed { idx, (label, value) ->
            textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textPaint.textSize = 9.3f * u
            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = inkBlack
            canvas.drawText(label, contentL, y, textPaint)

            val lblEnd = contentL + textPaint.measureText(label) + 5f * u
            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = if (idx == 0 || idx == 5) inkBlueP else inkBlack
            canvas.drawText(value, contentR - 2f * u, y - 1.5f * u, textPaint)
            canvas.drawLine(lblEnd, y + 2f * u, contentR, y + 2f * u, rulePaint)
            y += stepY
        }

        val boxTop = y - 2f * u
        val boxBot = h - insetBot - 9f * u
        val boxRect = RectF(contentL, boxTop, contentR, boxBot)
        framePaint.strokeWidth = 1.1f * u
        canvas.drawRoundRect(boxRect, 12f * u, 12f * u, framePaint)

        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textPaint.textSize = 8.5f * u
        textPaint.color = inkBlueP
        canvas.drawText("AUTO HAJRI • VERIFIED", boxRect.centerX(), boxRect.centerY() - 4f * u, textPaint)

        textPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textPaint.textSize = 8.2f * u
        textPaint.color = inkSoft
        canvas.drawText("P:$pCount  PP:$ppCount  P⇄:$scCount  A:$absCount", boxRect.centerX(), boxRect.centerY() + 10f * u, textPaint)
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

    private fun drawScaledPage(canvas: Canvas, bmp: Bitmap, left: Float, top: Float) {
        drawDstRect.set(left, top, left + pageW, top + pageH)
        canvas.drawBitmap(bmp, null, drawDstRect, bmpPaint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = currentData ?: return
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

        // Smooth Auto-Fit Full-Screen scale: Closed Cover fills 86% width, Open Spread smoothly fits 94% width!
        val openAmount = 1f - abs(p - 1f) // 0 at closed (0 or 2), 1 at open (1)
        currentFitScale = closedScale + (1f - closedScale) * openAmount
        val totalScale = currentFitScale * zoomScale

        val spineX = when {
            p <= 1f -> (cx - pageW / 2f) + (pageW / 2f) * p
            else -> cx + (pageW / 2f) * (p - 1f)
        }

        val visL = if (p <= 0.5f) spineX else spineX - pageW
        val visR = if (p < 1.5f) spineX + pageW else spineX
        visibleCardBounds.set(visL, top, visR, top + pageH)

        // Proportional table hit-test bounds matching renderInsideHalfPage
        val u = pageW / 185f
        val colTop = top + (8f + 17f + 14f) * u
        val tableBot = top + pageH - 8f * u
        leftTableRect.set(spineX - pageW + 7f * u, colTop, spineX, tableBot)
        rightTableRect.set(spineX, colTop, spineX + pageW - 7f * u, tableBot)
        rowHeight = (tableBot - colTop) / 17f

        canvas.save()
        canvas.translate(panX, panY)
        canvas.scale(totalScale, totalScale, cx, midY)

        // Distinct 2-layer physical elevation shadow
        shadowPaint.color = Color.argb(95, 10, 4, 14)
        shadowPaint.setShadowLayer(dp(18f), 0f, dp(8f), Color.argb(135, 8, 4, 12))
        canvas.drawRect(visL + dp(1.5f), top + dp(2f), visR - dp(1.5f), top + pageH, shadowPaint)
        shadowPaint.setShadowLayer(dp(6f), 0f, dp(2.5f), Color.argb(120, 12, 4, 16))
        canvas.drawRect(visL + dp(1f), top + dp(1f), visR - dp(1f), top + pageH, shadowPaint)
        shadowPaint.clearShadowLayer()

        if (p <= 1f) {
            drawScaledPage(canvas, inRight, spineX, top)

            val foldSin = sin(p * Math.PI).toFloat()
            if (foldSin > 0.02f) {
                val underAlpha = (foldSin * 42f).toInt().coerceIn(0, 48)
                canvas.drawRect(spineX, top, spineX + pageW, top + pageH, Paint().apply { color = Color.argb(underAlpha, 22, 6, 24) })
            }

            canvas.save()
            camera3d.save()
            camera3d.setLocation(0f, 0f, -34f)
            if (p <= 0.5f) {
                val angleDeg = -p * 180f
                camera3d.rotateY(angleDeg)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                drawScaledPage(canvas, front, spineX, top)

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
                drawScaledPage(canvas, inLeft, spineX - pageW, top)

                val shadeAlpha = (sin(Math.toRadians(abs(backAngle).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            }
            canvas.restore()
        } else {
            val q = p - 1f
            drawScaledPage(canvas, inLeft, spineX - pageW, top)

            val foldSin = sin(q * Math.PI).toFloat()
            if (foldSin > 0.02f) {
                val underAlpha = (foldSin * 42f).toInt().coerceIn(0, 48)
                canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(underAlpha, 22, 6, 24) })
            }

            canvas.save()
            camera3d.save()
            camera3d.setLocation(0f, 0f, -34f)
            if (q <= 0.5f) {
                val angleDeg = -q * 180f
                camera3d.rotateY(angleDeg)
                camera3d.getMatrix(matrix3d)
                camera3d.restore()
                matrix3d.preTranslate(-spineX, -midY)
                matrix3d.postTranslate(spineX, midY)
                canvas.concat(matrix3d)
                drawScaledPage(canvas, inRight, spineX, top)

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
                drawScaledPage(canvas, back, spineX - pageW, top)

                val shadeAlpha = (sin(Math.toRadians(abs(backAngle).toDouble())) * 52.0).toInt().coerceIn(0, 58)
                if (shadeAlpha > 1) {
                    canvas.drawRect(spineX - pageW, top, spineX, top + pageH, Paint().apply { color = Color.argb(shadeAlpha, 24, 6, 26) })
                }
            }
            canvas.restore()
        }

        // V11.28 Live Loom-Operator Animation in active Selfie-1 row when inside spread is open
        if (abs(bookProgress - 1f) < 0.08f && data.activeLoomDates.isNotEmpty()) {
            if (drawActiveLoomAnimations(canvas, data, spineX, top)) {
                postInvalidateOnAnimation()
            }
        }

        canvas.restore()
    }

    private val loomStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#0B3D91")
    }
    private val loomThinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(145, 11, 61, 145)
    }
    private val loomFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0B3D91")
    }
    private val loomClothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(58, 11, 61, 145)
    }
    private val loomAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#B91C1C")
    }
    private val loomWeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(190, 185, 28, 28)
    }
    private val pendingBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FEF3C7")
    }
    private val pendingBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#D97706")
    }
    private val pendingBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#B45309")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val workingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B3D91")
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    private fun drawActiveLoomAnimations(canvas: Canvas, data: CardPageData, spineX: Float, top: Float): Boolean {
        val prefix = String.format(Locale.US, "%04d-%02d-", data.year, data.monthZeroBased + 1)
        val u = pageW / 185f
        val padY = 8f * u
        val padOuter = 7f * u
        val colBot = padY + 17f * u + 14f * u
        val tableBot = pageH - padY
        val rH = (tableBot - colBot) / 17f

        val nowMs = android.os.SystemClock.uptimeMillis()
        val t = (nowMs % 1050L) / 1050f
        val phase = sin(t * Math.PI * 2.0).toFloat() // -1..+1 smooth shuttle oscillation
        val armPhase = sin(t * Math.PI * 2.0 + 0.55).toFloat()
        val bobY = sin(t * Math.PI * 4.0).toFloat() * 0.025f
        val dotCount = ((nowMs / 360L) % 5L).toInt() // 0..4 sequential dots: "", ".", "..", "...", "...."
        val workingLabel = "working" + ".".repeat(dotCount)

        var drewAny = false
        for (dStr in data.activeLoomDates) {
            // Strictly Current Date (Today) while On Duty (Selfie 1 done, Selfie 2 pending)
            if (dStr != data.todayStr || !dStr.startsWith(prefix)) continue
            val day = dStr.substring(prefix.length).toIntOrNull() ?: continue
            if (day !in 1..31) continue

            val isRight = day >= 16
            val rIdx = if (!isRight) day - 1 else day - 16
            val pageLeft = if (!isRight) spineX - pageW else spineX
            val tLeft = pageLeft + (if (!isRight) padOuter else 0f)
            val tRight = pageLeft + (if (!isRight) pageW else pageW - padOuter)
            val tw = tRight - tLeft

            val cellT = top + colBot + rIdx * rH
            val cellB = cellT + rH
            val ch = cellB - cellT

            // -----------------------------------------------------------------
            // A. Cell right after 'P' (ઓ.ટા. col 0.41..0.61): "working...."
            // -----------------------------------------------------------------
            val workCellL = tLeft + tw * 0.41f
            val workCellR = tLeft + tw * 0.61f
            val workMaxW = (workCellR - workCellL) - 3.2f * u
            var wSize = 6.2f * u
            workingTextPaint.textSize = wSize
            while (wSize > 4.0f * u && workingTextPaint.measureText("working....") > workMaxW) {
                wSize -= 0.25f * u
                workingTextPaint.textSize = wSize
            }
            val fullW = workingTextPaint.measureText("working....")
            val textStartX = workCellL + ((workCellR - workCellL) - fullW) * 0.5f
            val textBaselineY = cellT + ch * 0.72f
            canvas.drawText(workingLabel, textStartX, textBaselineY, workingTextPaint)

            // V11.34: Compact amber "!" dot badge when worker is working without Selfie 1
            if (dStr in data.pendingSelfieDates) {
                val badgeR = (ch * 0.16f).coerceAtLeast(2.2f)
                val bx = workCellR - badgeR - 1.5f * u
                val by = cellT + badgeR + 1.2f * u
                pendingBadgeStrokePaint.strokeWidth = (0.55f * u).coerceAtLeast(0.75f)
                canvas.drawCircle(bx, by, badgeR, pendingBadgeBgPaint)
                canvas.drawCircle(bx, by, badgeR, pendingBadgeStrokePaint)
                pendingBadgeTextPaint.textSize = (badgeR * 1.45f).coerceAtLeast(3.5f)
                val exclW = pendingBadgeTextPaint.measureText("!")
                canvas.drawText("!", bx - exclW * 0.5f, by + badgeR * 0.52f, pendingBadgeTextPaint)
            }

            // -----------------------------------------------------------------
            // B. 'સહી' cell (0.81..1.0): Detailed Power Loom + Worker (same size)
            // -----------------------------------------------------------------
            val cellL = tLeft + tw * 0.81f
            val cellR = tRight
            val cw = cellR - cellL

            val strokeW = (0.85f * u).coerceAtLeast(1.0f)
            val thinW = (0.48f * u).coerceAtLeast(0.65f)
            loomStrokePaint.strokeWidth = strokeW
            loomThinPaint.strokeWidth = thinW
            loomWeftPaint.strokeWidth = (0.65f * u).coerceAtLeast(0.8f)

            // 1. Detailed Worker (left 36% of cell)
            val wx = cellL + cw * 0.22f
            val headR = (ch * 0.135f).coerceAtLeast(1.3f)
            val headY = cellT + ch * (0.24f + bobY)
            // Head
            canvas.drawCircle(wx, headY, headR, loomFillPaint)
            // Subtle work cap visor facing loom
            canvas.drawLine(wx + headR * 0.2f, headY - headR * 0.75f, wx + headR * 1.45f, headY - headR * 0.55f, loomStrokePaint)

            // Shirt / Torso (clean filled miniature torso)
            val neckY = headY + headR + ch * 0.02f
            val hipY = cellT + ch * (0.65f + bobY * 0.5f)
            val torsoHalf = (cw * 0.055f).coerceAtLeast(1.2f)
            canvas.drawRoundRect(
                wx - torsoHalf,
                neckY,
                wx + torsoHalf,
                hipY,
                torsoHalf * 0.6f,
                torsoHalf * 0.6f,
                loomFillPaint
            )

            // Standing legs + feet in natural stance
            val footY = cellB - ch * 0.09f
            canvas.drawLine(wx - torsoHalf * 0.45f, hipY, wx - cw * 0.075f, footY, loomStrokePaint)
            canvas.drawLine(wx + torsoHalf * 0.45f, hipY, wx + cw * 0.065f, footY, loomStrokePaint)
            canvas.drawLine(wx - cw * 0.075f, footY, wx - cw * 0.045f, footY, loomStrokePaint)
            canvas.drawLine(wx + cw * 0.065f, footY, wx + cw * 0.10f, footY, loomStrokePaint)

            // Detailed Loom geometry (right 54% of cell)
            val loomL = cellL + cw * 0.42f
            val loomR = cellR - cw * 0.06f
            val loomT = cellT + ch * 0.14f
            val loomB = cellB - ch * 0.09f
            val loomW = loomR - loomL

            // Worker bent arm (shoulder -> elbow -> hand gripping loom beater lever)
            val shoulderX = wx + torsoHalf * 0.8f
            val shoulderY = neckY + ch * 0.08f
            val handX = loomL + loomW * 0.12f + armPhase * loomW * 0.06f
            val handY = cellT + ch * 0.46f - armPhase * ch * 0.05f
            val elbowX = (shoulderX + handX) * 0.5f - cw * 0.02f
            val elbowY = shoulderY + ch * 0.14f
            canvas.drawLine(shoulderX, shoulderY, elbowX, elbowY, loomStrokePaint)
            canvas.drawLine(elbowX, elbowY, handX, handY, loomStrokePaint)

            // 2. Detailed Power Loom Frame
            // Side uprights & base feet
            canvas.drawLine(loomL, loomT, loomL, loomB, loomStrokePaint)
            canvas.drawLine(loomR, loomT, loomR, loomB, loomStrokePaint)
            // Double top crown beam (classic power loom arch)
            canvas.drawLine(loomL - cw * 0.02f, loomT, loomR + cw * 0.02f, loomT, loomStrokePaint)
            canvas.drawLine(loomL, loomT + ch * 0.09f, loomR, loomT + ch * 0.09f, loomThinPaint)

            // Woven cloth band + bottom cloth roller
            val rollerY = loomB - ch * 0.14f
            canvas.drawRect(loomL + strokeW * 0.6f, rollerY - ch * 0.11f, loomR - strokeW * 0.6f, rollerY, loomClothPaint)
            canvas.drawLine(loomL, rollerY, loomR, rollerY, loomStrokePaint)
            // Tiny roller axle circles on sides
            canvas.drawCircle(loomL, rollerY, (ch * 0.055f).coerceAtLeast(0.9f), loomFillPaint)
            canvas.drawCircle(loomR, rollerY, (ch * 0.055f).coerceAtLeast(0.9f), loomFillPaint)

            // Fine vertical warp threads (4 taut threads from top beam to cloth roller)
            for (wi in 1..4) {
                val tx = loomL + loomW * (wi / 5f)
                canvas.drawLine(tx, loomT + ch * 0.09f, tx, rollerY - ch * 0.11f, loomThinPaint)
            }

            // Moving heddle/reed frame (pulsing vertically with loom beat)
            val heddleY = cellT + ch * 0.36f + phase * ch * 0.065f
            canvas.drawLine(loomL + strokeW * 0.5f, heddleY, loomR - strokeW * 0.5f, heddleY, loomStrokePaint)

            // Gliding red shuttle (elongated capsule) + trailing weft thread
            val shuttleCx = (loomL + loomR) * 0.5f + phase * (loomW * 0.31f)
            val shuttleY = cellT + ch * 0.55f
            val shuttleRx = (loomW * 0.11f).coerceAtLeast(1.8f)
            val shuttleRy = (ch * 0.075f).coerceAtLeast(1.1f)
            val trailFromX = if (phase >= 0f) loomL + strokeW else loomR - strokeW
            canvas.drawLine(trailFromX, shuttleY, shuttleCx, shuttleY, loomWeftPaint)
            canvas.drawOval(
                shuttleCx - shuttleRx,
                shuttleY - shuttleRy,
                shuttleCx + shuttleRx,
                shuttleY + shuttleRy,
                loomAccentPaint
            )

            drewAny = true
        }
        return drewAny
    }

    private fun animateBookTo(target: Float) {
        flipAnimator?.cancel()
        val start = bookProgress
        val dist = abs(target - start)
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
        val totalScale = (currentFitScale * zoomScale).coerceAtLeast(0.1f)
        val lx = (sx - panX - cx) / totalScale + cx
        val ly = (sy - panY - midY) / totalScale + midY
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
                longPressTriggered = false
                longPressHandler.removeCallbacks(backCoverLongPressRunnable)
                if (bookProgress > 1.75f) {
                    val (lx, ly) = screenToCardCoords(event.x, event.y)
                    if (visibleCardBounds.contains(lx, ly)) {
                        longPressHandler.postDelayed(backCoverLongPressRunnable, 550L)
                    }
                }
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
                        val span = (width * 0.72f).coerceAtLeast(1f)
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
                longPressHandler.removeCallbacks(backCoverLongPressRunnable)

                if (longPressTriggered) {
                    longPressTriggered = false
                    return true
                }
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

        val u = pageW / 185f

        // 2. Check secret 5-tap on top title region of card
        if (ly >= pageTop && ly <= pageTop + 42f * u) {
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
        //    - Future dates (> today): 100% IGNORED (never select, never prompt!)
        //    - Today / Past dates: 1st tap selects row; 2nd tap on SAME row opens Selfie Window!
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
                val dateStr = String.format(Locale.US, "%04d-%02d-%02d", data.year, data.monthZeroBased + 1, dayNum)
                // NEVER select or prompt upcoming/future dates!
                if (dateStr > data.todayStr) return

                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (dateStr == data.selectedDateStr) {
                    onSelectedDateSecondTap?.invoke(dateStr)
                } else {
                    onDateTapped?.invoke(dateStr)
                }
                return
            }
        }

        // 3b. Tap top-right Month Header ("માસ ...") on Inside Spread -> Open Month Picker!
        if (bookProgress in 0.85f..1.15f && lx > width / 2f && ly >= pageTop && ly <= pageTop + 26f * u) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onMonthHeaderTap?.invoke()
            return
        }

        // 4. Double-tap on Back Cover -> Edit Hisab; on Front Cover -> Zoom toggle. Single tap NEVER flips!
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
