package com.titipong.pdfwriter.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.OverScroller
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Page list with two-finger pinch zoom, one-finger pan/scroll when zoomed, and double-tap zoom.
 *
 * Works in two modes:
 *  - vertical: continuous vertical scrolling (the list scrolls Y, zoom pans X)
 *  - horizontal paging: one spread per screen, swipe left/right (the list scrolls X, zoom pans Y);
 *    pages snap into place when not zoomed.
 *
 * Children receive touch events mapped back to unzoomed coordinates, so drawing keeps working.
 * Gestures only react to fingers: the S Pen never zooms or pans, and a palm resting while writing
 * (finger + stylus) doesn't count as a pinch.
 */
class ZoomRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : RecyclerView(context, attrs) {

    var scale = 1f
        private set
    private var tx = 0f
    private var ty = 0f
    val panX: Float get() = tx
    val panY: Float get() = ty
    private val inverse = Matrix()

    /**
     * True while one finger draws ("Draw with Finger" with a tool selected): then only two fingers
     * scroll / zoom, and one finger neither pans nor double-tap zooms.
     */
    var fingerDrawing: () -> Boolean = { false }

    /** A confirmed single finger tap (not part of a double tap), anywhere on the list. */
    var onSingleTap: (() -> Unit)? = null

    /** Called when a zoom gesture finishes, with the final scale. */
    var onZoomSettled: ((Float) -> Unit)? = null

    /** Called when zoomed pan/scroll changes (to reposition floating bars and refresh sharp tiles). */
    var onPanChanged: (() -> Unit)? = null

    var horizontalPaging = false
        private set
    private val snapHelper = PagerSnapHelper()
    private var snapAttached = false

    // Padding from XML (used in vertical mode); horizontal paging uses none.
    private val xmlPadding = intArrayOf(paddingLeft, paddingTop, paddingRight, paddingBottom)
    private val base = xmlPadding.copyOf()

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val minFlingVel = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
    private val maxFlingVel = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()

    private enum class PanAxis { UNDECIDED, LOCKED_SCROLL, FREE }

    private var blocking = false
    private var cancelSent = false
    private var panDownX = 0f
    private var panDownY = 0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var panAxis = PanAxis.UNDECIDED
    private var zoomDragging = false
    private var childDisallowed = false
    private var velocityTracker: VelocityTracker? = null
    private var scrollRemX = 0f
    private var scrollRemY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val flingScroller = OverScroller(context)
    private var flingRunning = false
    private var flingLastX = 0
    private var flingLastY = 0
    private var flingAllowCrossPan = false
    private val contentBounds = RectF()

    private val flingRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!flingRunning) return
            if (!flingScroller.computeScrollOffset()) {
                flingRunning = false
                onPanChanged?.invoke()
                return
            }
            val cx = flingScroller.currX
            val cy = flingScroller.currY
            val dx = (cx - flingLastX).toFloat()
            val dy = (cy - flingLastY).toFloat()
            flingLastX = cx
            flingLastY = cy
            if (dx != 0f || dy != 0f) {
                val moved = scrollContentBy(dx, dy, allowCrossPan = flingAllowCrossPan)
                if (!moved && !flingAllowCrossPan) {
                    flingScroller.forceFinished(true)
                }
            }
            if (flingScroller.isFinished) {
                flingRunning = false
                onPanChanged?.invoke()
            } else {
                postOnAnimation(this)
            }
        }
    }

    private fun stopZoomFling() {
        if (!flingRunning) return
        flingRunning = false
        flingScroller.forceFinished(true)
        removeCallbacks(flingRunnable)
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            stopZoomFling()
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            // Pan with the moving focus, then zoom around it.
            val dfx = detector.focusX - lastFocusX
            val dfy = detector.focusY - lastFocusY
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            if (horizontalPaging) {
                ty += dfy
                scrollAxisX(-dfx / scale)
            } else {
                tx += dfx
                scrollAxisY(-dfy / scale)
            }
            zoomTo(scale * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            onZoomSettled?.invoke(scale)
        }
    }).apply { isQuickScaleEnabled = false }

    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            stopZoomFling()
            val target = if (scale > 1.05f) 1f else maxOf(2f, fitWidthScale()).coerceAtMost(effectiveMaxScale())
            zoomTo(target, e.x, e.y)
            onZoomSettled?.invoke(scale)
            return true
        }
    })

    /** Switches between vertical scrolling and horizontal paging (resets zoom). */
    fun setPagingMode(horizontal: Boolean) {
        stopZoomFling()
        horizontalPaging = horizontal
        scale = 1f
        tx = 0f
        ty = 0f
        scrollRemX = 0f
        scrollRemY = 0f
        if (horizontal) base.fill(0) else xmlPadding.copyInto(base)
        setPadding(base[0], base[1], base[2], base[3])
        updateSnap()
        updateMatrix()
        invalidate()
    }

    /** Unzoomed list coordinates -> where they appear on screen (relative to this view). */
    fun toScreen(x: Float, y: Float): android.graphics.PointF =
        android.graphics.PointF(tx + x * scale, ty + y * scale)

    fun resetZoom() {
        stopZoomFling()
        zoomTo(1f, 0f, 0f)
        onZoomSettled?.invoke(scale)
    }

    /** Scale needed so the current page fills the viewport width (1f for already full-width pages). */
    fun fitWidthScale(): Float {
        if (width <= 0) return 1f
        val centerY = height / 2f
        val centerX = width / 2f
        var bestDist = Float.MAX_VALUE
        var bestW = 0f
        for (i in 0 until childCount) {
            val sv = getChildAt(i) as? SpreadView ?: continue
            if (sv.count <= 0) continue
            val p0 = sv.pages[0]
            val pLast = sv.pages[sv.count - 1]
            val cw = (pLast.right - p0.left).toFloat()
            if (cw <= 0f) continue
            val dist = if (horizontalPaging) {
                abs(tx + (sv.left + sv.width / 2f) * scale - centerX)
            } else {
                abs(ty + (sv.top + sv.height / 2f) * scale - centerY)
            }
            if (dist < bestDist) {
                bestDist = dist
                bestW = cw
            }
        }
        return if (bestW > 0f) (width / bestW).coerceAtLeast(1f) else 1f
    }

    /** Allows tall narrow pages to zoom well past full screen width (up to 5x screen width). */
    fun effectiveMaxScale(): Float =
        maxOf(MAX_SCALE, fitWidthScale() * 5f).coerceAtMost(ABS_MAX_SCALE)

    /** Union of visible page bounds in unzoomed RecyclerView coordinates. */
    private fun visibleContentBounds(out: RectF): Boolean {
        var found = false
        var minL = Float.MAX_VALUE
        var minT = Float.MAX_VALUE
        var maxR = -Float.MAX_VALUE
        var maxB = -Float.MAX_VALUE
        for (i in 0 until childCount) {
            val sv = getChildAt(i) as? SpreadView ?: continue
            if (sv.count <= 0) continue
            val p0 = sv.pages[0]
            val pLast = sv.pages[sv.count - 1]
            if (p0.width <= 0 || p0.height <= 0) continue
            val l = (sv.left + p0.left).toFloat()
            val r = (sv.left + pLast.right).toFloat()
            val t = (sv.top + p0.top).toFloat()
            val b = (sv.top + p0.bottom).toFloat()
            if (l < minL) minL = l
            if (t < minT) minT = t
            if (r > maxR) maxR = r
            if (b > maxB) maxB = b
            found = true
        }
        if (found) out.set(minL, minT, maxR, maxB)
        return found
    }

    private fun updateSnap() {
        val want = horizontalPaging && scale <= 1.01f
        if (want && !snapAttached) {
            try {
                snapHelper.attachToRecyclerView(this)
                snapAttached = true
            } catch (e: IllegalStateException) {
                // Another fling listener is set; paging just won't snap.
            }
        } else if (!want && snapAttached) {
            snapHelper.attachToRecyclerView(null)
            snapAttached = false
        }
    }

    private fun scrollAxisX(deltaUnzoomed: Float): Boolean {
        scrollRemX += deltaUnzoomed
        val step = scrollRemX.toInt()
        scrollRemX -= step
        if (step == 0) return true
        val can = canScrollHorizontally(if (step > 0) 1 else -1)
        scrollBy(step, 0)
        return can
    }

    private fun scrollAxisY(deltaUnzoomed: Float): Boolean {
        scrollRemY += deltaUnzoomed
        val step = scrollRemY.toInt()
        scrollRemY -= step
        if (step == 0) return true
        val can = canScrollVertically(if (step > 0) 1 else -1)
        scrollBy(0, step)
        return can
    }

    private fun scrollContentBy(dxScreen: Float, dyScreen: Float, allowCrossPan: Boolean): Boolean {
        val moved = if (horizontalPaging) {
            if (allowCrossPan) ty += dyScreen
            scrollAxisX(-dxScreen / scale)
        } else {
            if (allowCrossPan) tx += dxScreen
            scrollAxisY(-dyScreen / scale)
        }
        clampPan()
        updateMatrix()
        invalidate()
        onPanChanged?.invoke()
        return moved
    }

    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val s = target.coerceIn(MIN_SCALE, effectiveMaxScale())
        if (s != scale) {
            if (horizontalPaging) {
                val contentY = (fy - ty) / scale
                ty = fy - contentY * s
                val dx = fx / scale - fx / s
                scale = s
                updateExtraPadding()
                scrollAxisX(dx)
            } else {
                val contentX = (fx - tx) / scale
                tx = fx - contentX * s
                val dy = fy / scale - fy / s
                scale = s
                updateExtraPadding()
                scrollAxisY(dy)
            }
            updateSnap()
        }
        clampPan()
        updateMatrix()
        invalidate()
        onPanChanged?.invoke()
    }

    /** Extra padding at the end of the scroll axis so the last page is fully reachable when zoomed. */
    private fun updateExtraPadding() {
        if (horizontalPaging) {
            val extra = if (width > 0) (width - width / scale).roundToInt() else 0
            setPadding(base[0], base[1], base[2] + extra, base[3])
        } else {
            val extra = if (height > 0) (height - height / scale).roundToInt() else 0
            setPadding(base[0], base[1], base[2], base[3] + extra)
        }
    }

    private fun clampPan() {
        val hasBounds = visibleContentBounds(contentBounds)
        if (horizontalPaging) {
            tx = 0f
            val cTop = if (hasBounds) contentBounds.top else 0f
            val cBottom = if (hasBounds) contentBounds.bottom else height.toFloat()
            val scaledH = (cBottom - cTop) * scale
            ty = if (scaledH <= height) {
                height / 2f - (cTop + cBottom) / 2f * scale
            } else {
                ty.coerceIn(height - cBottom * scale, -cTop * scale)
            }
        } else {
            ty = 0f
            val cLeft = if (hasBounds) contentBounds.left else 0f
            val cRight = if (hasBounds) contentBounds.right else width.toFloat()
            val scaledW = (cRight - cLeft) * scale
            tx = if (scaledW <= width) {
                // Keep narrow pages centered horizontally so vertical swipes never drift into gray margins.
                width / 2f - (cLeft + cRight) / 2f * scale
            } else {
                tx.coerceIn(width - cRight * scale, -cLeft * scale)
            }
        }
    }

    private fun updateMatrix() {
        inverse.reset()
        inverse.setTranslate(-tx, -ty)
        inverse.postScale(1f / scale, 1f / scale)
    }

    override fun onScrolled(dx: Int, dy: Int) {
        super.onScrolled(dx, dy)
        if (scale > 1f) {
            val prevX = tx
            val prevY = ty
            clampPan()
            if (tx != prevX || ty != prevY) {
                updateMatrix()
                invalidate()
            }
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(scale, scale)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    private var panFocusX = Float.NaN
    private var panFocusY = Float.NaN

    /**
     * Two fingers moving together scroll the pages, even when held too close together for the
     * pinch detector to start (it then handles both zoom and movement itself).
     */
    private fun twoFingerPan(ev: MotionEvent) {
        val action = ev.actionMasked
        val skip = if (action == MotionEvent.ACTION_POINTER_UP) ev.actionIndex else -1
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until ev.pointerCount) {
            if (i == skip) continue
            sx += ev.getX(i)
            sy += ev.getY(i)
            n++
        }
        if (n < 2 || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            panFocusX = Float.NaN
            return
        }
        val fx = sx / n
        val fy = sy / n
        if (action == MotionEvent.ACTION_MOVE && !panFocusX.isNaN() && !scaleDetector.isInProgress) {
            val dx = fx - panFocusX
            val dy = fy - panFocusY
            scrollContentBy(dx, dy, allowCrossPan = true)
        }
        // Pointer added/removed: restart from the new focus so the page doesn't jump.
        panFocusX = fx
        panFocusY = fy
    }

    private fun allFingers(ev: MotionEvent): Boolean {
        for (i in 0 until ev.pointerCount) {
            if (ev.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) return false
        }
        return true
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept) childDisallowed = true
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun sendCancelToChildren(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        cancel.transform(inverse)
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val fingers = allFingers(ev)
        val drawing = fingers && fingerDrawing()
        if (fingers) {
            scaleDetector.onTouchEvent(ev)
            if (!drawing) tapDetector.onTouchEvent(ev)
        }
        val action = ev.actionMasked

        // A second finger starts a pinch: cancel whatever the children/list were doing.
        if (fingers && action == MotionEvent.ACTION_POINTER_DOWN && ev.pointerCount >= 2) {
            stopZoomFling()
            zoomDragging = false
            panAxis = PanAxis.UNDECIDED
            releaseVelocityTracker()
            blocking = true
        }

        if (blocking) {
            twoFingerPan(ev)
            if (!cancelSent) {
                sendCancelToChildren(ev)
                cancelSent = true
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                blocking = false
                cancelSent = false
            }
            return true
        }

        // One-finger screen-space scrolling, axis-locking, and flinging while zoomed.
        if (fingers && !drawing && ev.pointerCount == 1 && scale > 1f) {
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    stopZoomFling()
                    childDisallowed = false
                    zoomDragging = false
                    panAxis = PanAxis.UNDECIDED
                    panDownX = ev.x
                    panDownY = ev.y
                    lastPanX = ev.x
                    lastPanY = ev.y
                    scrollRemX = 0f
                    scrollRemY = 0f
                    releaseVelocityTracker()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!childDisallowed) {
                        velocityTracker?.addMovement(ev)
                        if (!zoomDragging) {
                            val totalDx = abs(ev.x - panDownX)
                            val totalDy = abs(ev.y - panDownY)
                            if (hypot(totalDx, totalDy) >= touchSlop) {
                                zoomDragging = true
                                // Lock the cross-axis on predominantly vertical (or horizontal in paging mode) swipes
                                // so scrolling up/down stays straight without drifting sideways.
                                panAxis = if (horizontalPaging) {
                                    if (totalDx >= totalDy * AXIS_LOCK_RATIO) PanAxis.LOCKED_SCROLL else PanAxis.FREE
                                } else {
                                    if (totalDy >= totalDx * AXIS_LOCK_RATIO) PanAxis.LOCKED_SCROLL else PanAxis.FREE
                                }
                                sendCancelToChildren(ev)
                                lastPanX = ev.x
                                lastPanY = ev.y
                                return true
                            }
                        } else {
                            val dx = ev.x - lastPanX
                            val dy = ev.y - lastPanY
                            lastPanX = ev.x
                            lastPanY = ev.y
                            scrollContentBy(dx, dy, allowCrossPan = panAxis == PanAxis.FREE)
                            return true
                        }
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = zoomDragging
                    val axis = panAxis
                    zoomDragging = false
                    panAxis = PanAxis.UNDECIDED
                    childDisallowed = false
                    val vt = velocityTracker
                    velocityTracker = null
                    if (wasDragging) {
                        if (action == MotionEvent.ACTION_UP && vt != null) {
                            vt.addMovement(ev)
                            vt.computeCurrentVelocity(1000, maxFlingVel)
                            val vx = if (!horizontalPaging && axis == PanAxis.LOCKED_SCROLL) 0f else vt.xVelocity
                            val vy = if (horizontalPaging && axis == PanAxis.LOCKED_SCROLL) 0f else vt.yVelocity
                            if (abs(vx) >= minFlingVel || abs(vy) >= minFlingVel) {
                                flingLastX = 0
                                flingLastY = 0
                                flingAllowCrossPan = (axis == PanAxis.FREE)
                                flingScroller.fling(
                                    0, 0, vx.roundToInt(), vy.roundToInt(),
                                    -1_000_000, 1_000_000, -1_000_000, 1_000_000
                                )
                                flingRunning = true
                                postOnAnimation(flingRunnable)
                            } else {
                                onPanChanged?.invoke()
                            }
                        } else {
                            onPanChanged?.invoke()
                        }
                        vt?.recycle()
                        return true
                    }
                    vt?.recycle()
                }
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            zoomDragging = false
            panAxis = PanAxis.UNDECIDED
            childDisallowed = false
            releaseVelocityTracker()
        }

        val mapped = MotionEvent.obtain(ev)
        mapped.transform(inverse)
        val handled = super.dispatchTouchEvent(mapped)
        mapped.recycle()
        return handled
    }

    override fun onDetachedFromWindow() {
        stopZoomFling()
        releaseVelocityTracker()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (scale != 1f) {
            updateExtraPadding()
            clampPan()
            updateMatrix()
        }
    }

    companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 8f
        const val ABS_MAX_SCALE = 60f
        /** Ratio of scroll-axis delta to cross-axis delta (~34 deg cone) that locks straight scrolling. */
        private const val AXIS_LOCK_RATIO = 1.5f
    }
}
