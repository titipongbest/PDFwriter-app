package com.titipong.pdfwriter.ui

import android.graphics.RectF
import android.view.ViewGroup
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.RecyclerView
import com.titipong.pdfwriter.pdf.PdfDocumentRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class PageLayout { SINGLE, DOUBLE, COVER }

/** Display settings for the reader list. */
class ViewConfig(
    val layout: PageLayout,
    val vertical: Boolean,
    val rotation: Int,
    val crops: Map<Int, RectF>?,
    val look: PdfPageView.Look
)

/** Reader list: each item is a spread of one or two pages. */
class PageAdapter(
    private val doc: PdfDocumentRenderer,
    private val host: PdfPageView.Host,
    private val scope: CoroutineScope,
    private val config: ViewConfig
) : RecyclerView.Adapter<PageAdapter.Holder>() {

    class Holder(val spread: SpreadView) : RecyclerView.ViewHolder(spread) {
        val jobs = arrayOfNulls<Job>(2)
    }

    /** Pages shown by each item. */
    private val spreads: List<IntArray> = buildSpreads(doc.pageCount, config.layout)
    private val positionOfPage = IntArray(doc.pageCount).also { arr ->
        spreads.forEachIndexed { pos, s -> s.forEach { arr[it] = pos } }
    }

    /** Pages render at (page width on screen x renderScale) so zoomed pages stay sharp. */
    var renderScale = 1f

    /** Renders the next pages ahead of time, so turning the page shows them at once. */
    private var prefetchJob: Job? = null
    private var tileJob: Job? = null

    init {
        // A page whose real size differs from the estimate gets laid out again.
        doc.onAspectChanged = { page -> notifyPage(page, ASPECT_PAYLOAD) }
    }

    private fun prefetchAfter(page: Int, width: Int) {
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            kotlinx.coroutines.delay(120)
            for (q in intArrayOf(page + 1, page + 2, page - 1)) {
                if (q !in 0 until doc.pageCount) continue
                if (kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { doc.isReady(q, width) }) continue
                try {
                    doc.render(q, width, urgent = false)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                }
            }
        }
    }

    fun positionOf(page: Int): Int = if (page in positionOfPage.indices) positionOfPage[page] else 0
    /** The page view showing [page], if it's on screen. */
    fun pageViewFor(rv: RecyclerView, page: Int): PdfPageView? {
        if (page !in positionOfPage.indices) return null
        val pos = positionOfPage[page]
        val holder = rv.findViewHolderForAdapterPosition(pos) as? Holder ?: return null
        val i = spreads[pos].indexOf(page)
        return if (i >= 0) holder.spread.pages[i] else null
    }

    fun firstPageAt(position: Int): Int = spreads.getOrNull(position)?.firstOrNull() ?: -1
    fun notifyPage(page: Int, payload: Any) {
        if (page in positionOfPage.indices) notifyItemChanged(positionOfPage[page], payload)
    }

    override fun getItemCount(): Int = spreads.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = SpreadView(parent.context)
        val gap = (2 * parent.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        view.layoutParams = if (config.vertical) {
            RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = gap }
        } else {
            RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        view.fitViewport = !config.vertical
        view.pages.forEach { it.host = host }
        val holder = Holder(view)
        // Self-healing: a page still blank when drawn (render failed / was lost) asks to be rendered again.
        view.pages.forEachIndexed { slot, pv ->
            pv.onNeedBitmap = {
                val page = pv.pageIndex
                if (page >= 0 && holder.jobs[slot]?.isActive != true) {
                    com.titipong.pdfwriter.Perf.log("heal p=$page shown=${pv.bitmap?.width ?: 0}")
                    render(holder, slot, page)
                }
            }
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        val s = spreads[position]
        if (payloads.contains(ASPECT_PAYLOAD)) {
            s.forEachIndexed { i, page -> holder.spread.pages[i].pageAspect = doc.aspects[page] }
            if (payloads.all { it == ASPECT_PAYLOAD }) return
        }
        if (payloads.contains(RERENDER_PAYLOAD)) {
            s.forEachIndexed { i, page ->
                holder.spread.pages[i].invalidateInk()
                render(holder, i, page)
            }
            return
        }
        if (payloads.contains(SEARCH_PAYLOAD)) {
            s.forEachIndexed { i, page ->
                holder.spread.pages[i].hits = host.searchHits(page)
                holder.spread.pages[i].activeHits = host.activeSearchHit(page)
            }
            if (payloads.all { it == SEARCH_PAYLOAD }) return
        }
        if (payloads.contains(INK_PAYLOAD)) {
            s.forEachIndexed { i, page ->
                holder.spread.pages[i].bookmarked = host.isBookmarked(page)
                holder.spread.pages[i].invalidateInk()
            }
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val s = spreads[position]
        holder.spread.count = s.size
        s.forEachIndexed { i, page ->
            val v = holder.spread.pages[i]
            v.pageIndex = page
            v.pageAspect = doc.aspects[page]
            v.viewRotation = config.rotation
            v.crop = config.crops?.get(page)
            v.look = config.look
            v.annotations = host.annotationsFor(page)
            v.bookmarked = host.isBookmarked(page)
            v.hits = host.searchHits(page)
            v.activeHits = host.activeSearchHit(page)
            // Show what's already loaded right away (no blank page), then sharpen.
            v.bitmap = doc.peek(page)
            com.titipong.pdfwriter.Perf.log("bind p=$page shown=${v.bitmap?.width ?: 0}")
            render(holder, i, page)
        }
    }

    /** Waits for layout (so the on-screen size is known), keeps the old bitmap until the new one is ready. */
    private fun render(holder: Holder, slot: Int, page: Int) {
        val v = holder.spread.pages[slot]
        holder.jobs[slot]?.cancel()
        // Start now when the size is already known (waiting for a layout that may never come left
        // pages blurry); otherwise once laid out.
        val go: (android.view.View) -> Unit = go@{
            if (v.pageIndex != page) return@go
            holder.jobs[slot]?.cancel()
            holder.jobs[slot] = scope.launch {
                val t0 = com.titipong.pdfwriter.Perf.now()
                val base = v.renderWidth().coerceAtLeast(v.width)
                val target = (base * renderScale).toInt()
                val aspect = doc.aspects[page]
                val safeBase = PdfDocumentRenderer.safeWidth(base, aspect)
                val safeTarget = PdfDocumentRenderer.safeWidth(target, aspect)
                com.titipong.pdfwriter.Perf.log("start p=$page base=$base target=$target shown=${v.bitmap?.width ?: 0}")
                // First show a sharp image already made (memory / disk) if the one on screen is only
                // a small preview, then render a sharper one if zoomed in.
                val shown = v.bitmap
                if (shown == null || shown.width < safeBase * 0.9f) {
                    val quick = try { doc.quick(page, base) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { null }
                    com.titipong.pdfwriter.Perf.log("quick p=$page ${if (quick != null) "hit w=${quick.width}" else "miss"} ${com.titipong.pdfwriter.Perf.now() - t0}ms")
                    if (quick != null && v.pageIndex == page) {
                        v.bitmap = quick
                        if (quick.width >= safeTarget * 0.9f) {
                            prefetchAfter(page, target)
                            return@launch
                        }
                    }
                } else if (shown.width >= safeTarget * 0.9f) {
                    prefetchAfter(page, target)
                    return@launch
                }
                // Not saved yet: render it, unless the page is only flying past (fast scrolling).
                kotlinx.coroutines.delay(60)
                // Retry failed renders (e.g. memory pressure), at a lower resolution after the first tries.
                var bmp: android.graphics.Bitmap? = null
                var attempt = 0
                while (bmp == null && attempt < RENDER_ATTEMPTS && v.pageIndex == page) {
                    val factor = if (attempt < 2) 1f else Math.pow(0.7, (attempt - 1).toDouble()).toFloat()
                    bmp = try {
                        doc.render(page, (target * factor).toInt())
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        null
                    }
                    if (bmp == null) {
                        attempt++
                        kotlinx.coroutines.delay(300L * attempt)
                    }
                }
                if (bmp != null && v.pageIndex == page) {
                    v.bitmap = bmp
                    com.titipong.pdfwriter.Perf.log("sharp p=$page w=${bmp.width} total=${com.titipong.pdfwriter.Perf.now() - t0}ms")
                    prefetchAfter(page, target)
                }
            }
        }
        if (v.width > 0) go(v) else v.doOnLayout(go)
    }

    /**
     * Renders crisp high-resolution viewport tiles for visible pages whenever zoomed resolution
     * exceeds the whole-page bitmap cap (especially tall narrow pages zoomed to fill the screen).
     */
    fun updateTiles(rv: ZoomRecyclerView) {
        tileJob?.cancel()
        tileJob = scope.launch {
            kotlinx.coroutines.delay(80)
            for (i in 0 until rv.childCount) {
                val holder = rv.getChildViewHolder(rv.getChildAt(i)) as? Holder ?: continue
                for (slot in 0 until holder.spread.count) {
                    val pv = holder.spread.pages[slot]
                    val page = pv.pageIndex
                    if (page !in 0 until doc.pageCount || pv.width <= 0) continue
                    val aspect = doc.aspects[page]
                    val base = pv.renderWidth().coerceAtLeast(pv.width)
                    val desiredFull = (base * rv.scale).toInt().coerceAtMost(MAX_TILE_FULL_WIDTH)
                    val safeCap = PdfDocumentRenderer.safeWidth(desiredFull, aspect)
                    if (desiredFull <= safeCap * 1.15f) {
                        pv.setTile(null, null, 0)
                        continue
                    }
                    val vis = pv.visiblePageRegion(rv) ?: continue
                    if (pv.coversRegion(vis, desiredFull)) continue
                    val padX = vis.width() * 0.35f
                    val padY = vis.height() * 0.5f
                    val padded = RectF(
                        (vis.left - padX).coerceAtLeast(0f),
                        (vis.top - padY).coerceAtLeast(0f),
                        (vis.right + padX).coerceAtMost(1f),
                        (vis.bottom + padY).coerceAtMost(aspect)
                    )
                    val bmp = try {
                        doc.renderRegion(page, padded, desiredFull)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        null
                    }
                    if (bmp != null && pv.pageIndex == page) {
                        pv.setTile(bmp, padded, desiredFull)
                    }
                }
            }
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        prefetchJob?.cancel()
        tileJob?.cancel()
    }

    override fun onViewRecycled(holder: Holder) {
        com.titipong.pdfwriter.Perf.log("recycle p=${holder.spread.pages[0].pageIndex}")
        holder.jobs.forEachIndexed { i, job ->
            job?.cancel()
            holder.jobs[i] = null
        }
        holder.spread.pages.forEach { it.release() }
    }

    companion object {
        const val INK_PAYLOAD = "ink"
        const val RERENDER_PAYLOAD = "rerender"
        const val SEARCH_PAYLOAD = "search"
        const val ASPECT_PAYLOAD = "aspect"
        private const val RENDER_ATTEMPTS = 5
        private const val MAX_TILE_FULL_WIDTH = 12000

        fun buildSpreads(count: Int, layout: PageLayout): List<IntArray> {
            val out = ArrayList<IntArray>()
            var i = 0
            if (layout == PageLayout.COVER && count > 0) {
                out.add(intArrayOf(0))
                i = 1
            }
            while (i < count) {
                if (layout != PageLayout.SINGLE && i + 1 < count) {
                    out.add(intArrayOf(i, i + 1))
                    i += 2
                } else {
                    out.add(intArrayOf(i))
                    i += 1
                }
            }
            return out
        }
    }
}
