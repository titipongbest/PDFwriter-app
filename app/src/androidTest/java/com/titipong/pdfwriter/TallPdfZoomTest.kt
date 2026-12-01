package com.titipong.pdfwriter

import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.titipong.pdfwriter.pdf.PdfDocumentRenderer
import com.titipong.pdfwriter.ui.ZoomRecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class TallPdfZoomTest {

    @Test
    fun safeWidthCapsTallPagesWithoutLimitingStandardA4() {
        // Normal A4 (aspect ~1.414): still gets full MAX_WIDTH (2800).
        assertEquals(PdfDocumentRenderer.MAX_WIDTH, PdfDocumentRenderer.safeWidth(2800, 1.4142f))
        // Very tall narrow page (aspect = 12): height stays <= MAX_HEIGHT (4096).
        val w12 = PdfDocumentRenderer.safeWidth(2800, 12f)
        assertTrue("Expected safe height <= MAX_HEIGHT, got ${w12 * 12f}", w12 * 12f <= PdfDocumentRenderer.MAX_HEIGHT + 12f)
        assertTrue("Expected positive width, got $w12", w12 >= 64)
    }

    @Test
    fun tallNarrowPdfZoomsToFillWidthAndScrollsStraightVertically() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val dir = File(ctx.cacheDir, "tall_test").apply { mkdirs() }
        val file = File(dir, "tall_narrow.pdf")

        // Create a 1-page very tall narrow PDF (aspect = 10: 200pt wide x 2000pt tall).
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 2000, 1).create())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 14f }
        for (y in 40 until 1980 step 40) {
            page.canvas.drawText("Line at y=$y", 16f, y.toFloat(), paint)
        }
        pdf.finishPage(page)
        file.outputStream().use { pdf.writeTo(it) }
        pdf.close()

        val intent = Intent(Intent.ACTION_VIEW, Uri.fromFile(file))
            .setClass(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        ActivityScenario.launch<MainActivity>(intent).use { sc ->
            var ready = false
            repeat(50) {
                if (!ready) {
                    sc.onActivity { a ->
                        val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                        ready = rv.adapter != null && rv.childCount > 0 && rv.fitWidthScale() > 2f
                    }
                    if (!ready) Thread.sleep(150)
                }
            }
            assertTrue("Tall PDF did not finish laying out", ready)

            var fitScale = 1f
            var maxScale = 1f
            sc.onActivity { a ->
                val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                fitScale = rv.fitWidthScale()
                maxScale = rv.effectiveMaxScale()
            }
            assertTrue("Expected fitWidthScale > 5f for 10:1 tall page, got $fitScale", fitScale > 5f)
            assertTrue("Expected effectiveMaxScale >= fitWidthScale * 2f, got $maxScale vs $fitScale", maxScale >= fitScale * 2f)

            // Double-tap center of recycler to zoom to fill screen width.
            sc.onActivity { a ->
                val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                val x = rv.width / 2f
                val y = rv.height / 2f
                val t0 = SystemClock.uptimeMillis()
                fun finger(action: Int, down: Long, event: Long) {
                    val props = arrayOf(MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    })
                    val coords = arrayOf(MotionEvent.PointerCoords().apply {
                        this.x = x
                        this.y = y
                    })
                    val ev = MotionEvent.obtain(down, event, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
                    rv.dispatchTouchEvent(ev)
                    ev.recycle()
                }
                finger(MotionEvent.ACTION_DOWN, t0, t0)
                finger(MotionEvent.ACTION_UP, t0, t0 + 20)
                finger(MotionEvent.ACTION_DOWN, t0 + 60, t0 + 60)
                finger(MotionEvent.ACTION_UP, t0 + 60, t0 + 80)
            }
            Thread.sleep(200)

            var scaleAfterTap = 1f
            var panXBefore = 0f
            var scrollBefore = 0
            sc.onActivity { a ->
                val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                scaleAfterTap = rv.scale
                panXBefore = rv.panX
                scrollBefore = rv.computeVerticalScrollOffset()
            }
            assertTrue("Expected double-tap to zoom to fit width ($fitScale), got $scaleAfterTap", scaleAfterTap >= fitScale * 0.95f)

            // Swipe up with slight horizontal thumb slant (dx = 25px, dy = -320px): should scroll straight up/down.
            sc.onActivity { a ->
                val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                val sx = rv.width / 2f
                val sy = rv.height * 0.7f
                val t0 = SystemClock.uptimeMillis()
                fun finger(action: Int, event: Long, px: Float, py: Float) {
                    val props = arrayOf(MotionEvent.PointerProperties().apply {
                        id = 0
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    })
                    val coords = arrayOf(MotionEvent.PointerCoords().apply {
                        x = px
                        y = py
                    })
                    val ev = MotionEvent.obtain(t0, event, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
                    rv.dispatchTouchEvent(ev)
                    ev.recycle()
                }
                finger(MotionEvent.ACTION_DOWN, t0, sx, sy)
                for (step in 1..8) {
                    finger(MotionEvent.ACTION_MOVE, t0 + step * 16L, sx + 25f * step / 8f, sy - 320f * step / 8f)
                }
                finger(MotionEvent.ACTION_UP, t0 + 144L, sx + 25f, sy - 320f)
            }
            Thread.sleep(250)

            var panXAfter = 0f
            var scrollAfter = 0
            sc.onActivity { a ->
                val rv = a.findViewById<ZoomRecyclerView>(R.id.recycler)
                panXAfter = rv.panX
                scrollAfter = rv.computeVerticalScrollOffset()
            }
            assertTrue("Expected vertical scroll offset to increase ($scrollBefore -> $scrollAfter)", scrollAfter > scrollBefore)
            assertTrue("Expected straight vertical scroll (panX $panXBefore -> $panXAfter)", abs(panXAfter - panXBefore) < 1f)
        }
    }
}
