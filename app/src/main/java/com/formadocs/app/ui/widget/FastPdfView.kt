package com.formadocs.app.ui.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.util.AttributeSet
import android.util.LruCache
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.formadocs.app.R
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.concurrent.Executors

/**
 * Lightweight native PDF viewer backed by Android's built-in [PdfRenderer] (PDFium). Renders only
 * the pages currently near the viewport so large (50-500 MB) PDFs open almost instantly without
 * HTML conversion. Supports pinch-to-zoom, double-tap zoom, and panning while zoomed in.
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
    private var initialPageIndex: Int = 0

    var onPageChanged: ((Int) -> Unit)? = null

    private var zoomScale: Float = 1f
    private var panX: Float = 0f
    private var lastTouchX: Float = 0f
    private var isPanning: Boolean = false

    private val scaleDetector =
        ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val nextScale = (zoomScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    applyZoom(nextScale)
                    return true
                }
            },
        )

    private val gestureDetector =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val target = if (zoomScale > 1.1f) MIN_ZOOM else DOUBLE_TAP_ZOOM
                    applyZoom(target)
                    return true
                }
            },
        )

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
        pageIndicator.setPadding(dp(14), dp(7), dp(14), dp(7))
        pageIndicator.visibility = View.GONE
        pageIndicator.isClickable = true
        pageIndicator.isFocusable = true
        pageIndicator.setOnClickListener { showJumpToPageDialog() }
        val indicatorParams =
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(20)
            }
        addView(pageIndicator, indicatorParams)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        gestureDetector.onTouchEvent(ev)

        if (zoomScale > 1f && !scaleDetector.isInProgress) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = ev.x
                    isPanning = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPanning && ev.pointerCount == 1) {
                        val dx = ev.x - lastTouchX
                        lastTouchX = ev.x
                        panX = clampPanX(panX + dx)
                        recyclerView.translationX = panX
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> isPanning = false
            }
        }

        // While pinching, don't let RecyclerView scroll erratically
        if (scaleDetector.isInProgress) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applyZoom(scale: Float) {
        zoomScale = scale
        recyclerView.pivotX = width / 2f
        recyclerView.pivotY = height / 2f
        recyclerView.scaleX = zoomScale
        recyclerView.scaleY = zoomScale
        panX = if (zoomScale <= 1f) 0f else clampPanX(panX)
        recyclerView.translationX = panX
    }

    private fun clampPanX(x: Float): Float {
        val maxOffset = ((width * (zoomScale - 1f)) / 2f).coerceAtLeast(0f)
        return x.coerceIn(-maxOffset, maxOffset)
    }

    fun open(pdfPath: String, startPageIndex: Int = 0) {
        initialPageIndex = startPageIndex.coerceAtLeast(0)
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
                    if (initialPageIndex in 1 until count) {
                        layoutManager.scrollToPositionWithOffset(initialPageIndex, 0)
                    }
                    updatePageIndicator()
                }
            } catch (_: Throwable) {
                // Handled upstream before opening FastPdfView
            }
        }
    }

    fun currentPageIndex(): Int = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)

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

    private fun showJumpToPageDialog() {
        if (pageCount <= 1) return

        val current = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0) + 1
        val input =
            EditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = context.getString(R.string.pdf_jump_to_page_hint, pageCount)
                setText(current.toString())
                setSelection(text.length)
            }

        val container =
            FrameLayout(context).apply {
                val padH = dp(24)
                val padTop = dp(12)
                setPadding(padH, padTop, padH, 0)
                addView(input)
            }

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.pdf_jump_to_page_title)
            .setView(container)
            .setPositiveButton(R.string.pdf_jump_to_page_go) { _, _ ->
                val targetPage = input.text?.toString()?.trim()?.toIntOrNull() ?: return@setPositiveButton
                val index = (targetPage - 1).coerceIn(0, pageCount - 1)
                layoutManager.scrollToPositionWithOffset(index, 0)
                pageIndicator.text = "${index + 1} / $pageCount"
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updatePageIndicator() {
        if (pageCount <= 0) {
            pageIndicator.visibility = View.GONE
            return
        }
        val pos = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        pageIndicator.text = "${pos + 1} / $pageCount"
        pageIndicator.visibility = View.VISIBLE
        onPageChanged?.invoke(pos)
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

    private companion object {
        const val MIN_ZOOM = 1f
        const val DOUBLE_TAP_ZOOM = 2.2f
        const val MAX_ZOOM = 4f
    }
}
