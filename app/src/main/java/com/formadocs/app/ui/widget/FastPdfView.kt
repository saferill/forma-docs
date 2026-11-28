package com.formadocs.app.ui.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.AttributeSet
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.formadocs.app.R
import java.io.File
import java.util.concurrent.Executors

/**
 * Lightweight native PDF viewer backed by Android's built-in [PdfRenderer] (PDFium). Renders only
 * the pages currently near the viewport so large (50-500 MB) PDFs open almost instantly without
 * HTML conversion.
 */
class FastPdfView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderExecutor = Executors.newSingleThreadExecutor()

    private val recyclerView = RecyclerView(context)
    private val layoutManager = LinearLayoutManager(context)
    private val pageIndicator = TextView(context)

    private var fileDescriptor: ParcelFileDescriptor? = null
    private var pdfRenderer: PdfRenderer? = null
    private var pageCount: Int = 0
    private var destroyed: Boolean = false

    private val bitmapCache =
        object : LruCache<Int, Bitmap>(24 * 1024) {
            override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount / 1024
        }

    private val adapter = PdfPageAdapter()

    init {
        setBackgroundColor(ContextCompat.getColor(context, R.color.md_surface_variant))

        recyclerView.layoutManager = layoutManager
        recyclerView.adapter = adapter
        recyclerView.clipToPadding = false
        val pad = dp(8)
        recyclerView.setPadding(pad, pad, pad, dp(88))
        recyclerView.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    updatePageIndicator()
                }
            }
        )
        addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        pageIndicator.setBackgroundResource(R.drawable.bg_document_action_label)
        pageIndicator.setTextColor(ContextCompat.getColor(context, R.color.md_on_surface))
        pageIndicator.textSize = 12f
        pageIndicator.setPadding(dp(12), dp(6), dp(12), dp(6))
        pageIndicator.visibility = View.GONE
        val indicatorParams =
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(20)
            }
        addView(pageIndicator, indicatorParams)
    }

    fun open(pdfPath: String) {
        renderExecutor.execute {
            if (destroyed) return@execute
            try {
                val pfd = ParcelFileDescriptor.open(File(pdfPath), ParcelFileDescriptor.MODE_READ_ONLY)
                val renderer = PdfRenderer(pfd)
                fileDescriptor = pfd
                pdfRenderer = renderer
                val count = renderer.pageCount
                mainHandler.post {
                    if (destroyed) return@post
                    pageCount = count
                    adapter.notifyDataSetChanged()
                    updatePageIndicator()
                }
            } catch (_: Throwable) {
                // Handled upstream before opening FastPdfView
            }
        }
    }

    fun destroy() {
        destroyed = true
        bitmapCache.evictAll()
        renderExecutor.execute {
            try {
                pdfRenderer?.close()
            } catch (_: Throwable) {}
            try {
                fileDescriptor?.close()
            } catch (_: Throwable) {}
            pdfRenderer = null
            fileDescriptor = null
        }
        renderExecutor.shutdown()
    }

    private fun updatePageIndicator() {
        if (pageCount <= 0) {
            pageIndicator.visibility = View.GONE
            return
        }
        val pos = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        pageIndicator.text = "${pos + 1} / $pageCount"
        pageIndicator.visibility = View.VISIBLE
    }

    private fun targetRenderWidth(): Int {
        val displayWidth = resources.displayMetrics.widthPixels.coerceAtLeast(720)
        return displayWidth.coerceAtMost(1600)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inner class PdfPageAdapter : RecyclerView.Adapter<PdfPageViewHolder>() {

        override fun getItemCount(): Int = pageCount

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PdfPageViewHolder {
            val imageView =
                ImageView(parent.context).apply {
                    layoutParams =
                        RecyclerView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                            .apply { bottomMargin = dp(10) }
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.WHITE)
                    minimumHeight = dp(240)
                }
            return PdfPageViewHolder(imageView)
        }

        override fun onBindViewHolder(holder: PdfPageViewHolder, position: Int) {
            holder.boundPage = position
            val cached = bitmapCache.get(position)
            if (cached != null && !cached.isRecycled) {
                holder.imageView.setImageBitmap(cached)
                return
            }

            holder.imageView.setImageDrawable(null)
            val width = targetRenderWidth()

            renderExecutor.execute {
                if (destroyed || holder.boundPage != position) return@execute
                val renderer = pdfRenderer ?: return@execute
                try {
                    val bitmap =
                        renderer.openPage(position).use { page ->
                            val height =
                                ((width.toLong() * page.height) / page.width.coerceAtLeast(1))
                                    .toInt()
                                    .coerceAtLeast(1)
                                    .coerceAtMost(4096)
                            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
                                Canvas(bmp).drawColor(Color.WHITE)
                                page.render(
                                    bmp,
                                    null,
                                    null,
                                    PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY,
                                )
                            }
                        }
                    bitmapCache.put(position, bitmap)
                    mainHandler.post {
                        if (!destroyed && holder.boundPage == position) {
                            holder.imageView.setImageBitmap(bitmap)
                        }
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private class PdfPageViewHolder(val imageView: ImageView) : RecyclerView.ViewHolder(imageView) {
        @Volatile var boundPage: Int = -1
    }
}
