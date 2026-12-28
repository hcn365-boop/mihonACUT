package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.annotation.AttrRes
import androidx.annotation.CallSuper
import androidx.annotation.StyleRes
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.os.postDelayed
import androidx.core.view.isVisible
import coil3.BitmapImage
import coil3.asDrawable
import coil3.dispose
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import coil3.size.ViewSizeResolver
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_IN_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.EASE_OUT_QUAD
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE
import com.github.chrisbanes.photoview.PhotoView
import eu.kanade.tachiyomi.data.coil.cropBorders
import eu.kanade.tachiyomi.data.coil.customDecoder
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonSubsamplingImageView
import eu.kanade.tachiyomi.util.system.animatorDurationScale
import eu.kanade.tachiyomi.util.view.isVisibleOnScreen
import okio.BufferedSource

/**
 * A wrapper view for showing page image.
 *
 * Animated image will be drawn by [PhotoView] while [SubsamplingScaleImageView] will take non-animated image.
 *
 * @param isWebtoon if true, [WebtoonSubsamplingImageView] will be used instead of [SubsamplingScaleImageView]
 * and [AppCompatImageView] will be used instead of [PhotoView]
 */
open class ReaderPageImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    @AttrRes defStyleAttrs: Int = 0,
    @StyleRes defStyleRes: Int = 0,
    private val isWebtoon: Boolean = false,
) : FrameLayout(context, attrs, defStyleAttrs, defStyleRes) {

    private var pageView: View? = null

    private var config: Config? = null

    /** The decoding of a page of a webtoon that has not finished; a newer image makes it useless. */
    private var loadRequest: Disposable? = null

    /** The decoding of an animated page that has not finished; a newer image makes it useless. */
    private var animRequest: Disposable? = null

    /** Monotonic token to ignore late callbacks from recycled or superseded requests. */
    private var requestGeneration: Long = 0

    /** The zoom and place of the image that is being replaced, applied when the new image is ready. */
    private var pendingRestore: ViewState? = null

    /**
     * Viewers whose stream is still being read on a background thread of the library (from setImage to
     * onReady or the error). Recycling or resetting such a viewer frees the memory that thread reads, and the
     * app dies with a native crash (SIGSEGV in DirectByteBuffer.get). Such a viewer is retired instead.
     */
    private val readingStream = HashSet<SubsamplingScaleImageView>()

    private val mainHandler = Handler(Looper.getMainLooper())

    private class ViewState(val width: Float, val scale: Float, val center: PointF)

    var onImageLoaded: (() -> Unit)? = null
    var onImageLoadError: ((Throwable?) -> Unit)? = null
    var onScaleChanged: ((newScale: Float) -> Unit)? = null
    var onViewClicked: (() -> Unit)? = null

    /**
     * For automatic background. Will be set as background color when [onImageLoaded] is called.
     */
    var pageBackground: Drawable? = null

    @CallSuper
    open fun onImageLoaded() {
        onImageLoaded?.invoke()
        background = pageBackground
    }

    @CallSuper
    open fun onImageLoadError(error: Throwable?) {
        onImageLoadError?.invoke(error)
    }

    @CallSuper
    open fun onScaleChanged(newScale: Float) {
        onScaleChanged?.invoke(newScale)
    }

    @CallSuper
    open fun onViewClicked() {
        onViewClicked?.invoke()
    }

    open fun onPageSelected(forward: Boolean) {
        with(pageView as? SubsamplingScaleImageView) {
            if (this == null) return
            val view: SubsamplingScaleImageView = this
            if (isReady) {
                landscapeZoom(forward)
            } else {
                val gen = requestGeneration
                setOnImageEventListener(
                    object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onReady() {
                            readingStream.remove(view)
                            if (gen != requestGeneration) return
                            setupZoom(config)
                            landscapeZoom(forward)
                            this@ReaderPageImageView.onImageLoaded()
                        }

                        override fun onImageLoadError(e: Exception) {
                            readingStream.remove(view)
                            if (gen != requestGeneration) return
                            onImageLoadError(e)
                        }
                    },
                )
            }
        }
    }

    private fun SubsamplingScaleImageView.landscapeZoom(forward: Boolean) {
        if (
            config != null &&
            config!!.landscapeZoom &&
            config!!.minimumScaleType == SCALE_TYPE_CENTER_INSIDE &&
            sWidth > sHeight &&
            scale == minScale
        ) {
            handler?.postDelayed(500) {
                val point = when (config!!.zoomStartPosition) {
                    ZoomStartPosition.LEFT -> if (forward) PointF(0F, 0F) else PointF(sWidth.toFloat(), 0F)
                    ZoomStartPosition.RIGHT -> if (forward) PointF(sWidth.toFloat(), 0F) else PointF(0F, 0F)
                    ZoomStartPosition.CENTER -> center
                }

                val targetScale = height.toFloat() / sHeight.toFloat()
                animateScaleAndCenter(targetScale, point)!!
                    .withDuration(500)
                    .withEasing(EASE_IN_OUT_QUAD)
                    .withInterruptible(true)
                    .start()
            }
        }
    }

    fun setImage(drawable: Drawable, config: Config) {
        this.config = config
        if (drawable is Animatable) {
            prepareAnimatedImageView()
            setAnimatedImage(drawable, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(drawable, config)
        }
    }

    fun setImage(bitmap: Bitmap, config: Config) {
        this.config = config
        prepareNonAnimatedImageView()
        setNonAnimatedImage(bitmap, config)
    }

    fun setImage(source: BufferedSource, isAnimated: Boolean, config: Config) {
        this.config = config
        if (isAnimated) {
            prepareAnimatedImageView()
            setAnimatedImage(source, config)
        } else {
            prepareNonAnimatedImageView()
            setNonAnimatedImage(source, config)
        }
    }

    /**
     * Replaces the image on screen by another version of the same page (the original by the processed one).
     * If the reader had zoomed in, the zoom and the place are kept, scaled to the size of the new image.
     */
    fun replaceImage(bitmap: Bitmap, config: Config) = replaceNonAnimated(bitmap, config)

    fun replaceImage(source: BufferedSource, config: Config) = replaceNonAnimated(source, config)

    private fun replaceNonAnimated(data: Any, config: Config) {
        this.config = config
        val current = pageView as? SubsamplingScaleImageView
        val center = current?.center
        pendingRestore = if (current != null && current.isReady && center != null && current.sWidth > 0 &&
            current.scale > current.minScale * ZOOMED_FACTOR
        ) {
            ViewState(current.sWidth.toFloat(), current.scale, center)
        } else {
            null
        }
        prepareNonAnimatedImageView()
        setNonAnimatedImage(data, config)
    }

    fun recycle() {
        requestGeneration++
        loadRequest?.dispose()
        loadRequest = null
        animRequest?.dispose()
        animRequest = null
        pendingRestore = null
        pageView?.let {
            when (it) {
                is SubsamplingScaleImageView -> {
                    if (it in readingStream) {
                        // Its stream is still being read: it goes away, and is recycled when that is done.
                        retire(it)
                        removeView(it)
                        pageView = null
                    } else {
                        it.setOnImageEventListener(null)
                        it.recycle()
                    }
                }
                is AppCompatImageView -> it.dispose()
            }
            it.isVisible = false
        }
    }

    /**
     * Keeps [view] (already taken off the screen) until the library has read its stream, then recycles it. A
     * limit makes sure it does not wait for ever.
     */
    private fun retire(view: SubsamplingScaleImageView) {
        var released = false
        val release = Runnable {
            if (!released) {
                released = true
                readingStream.remove(view)
                view.setOnImageEventListener(null)
                view.recycle()
            }
        }
        view.setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    mainHandler.post(release)
                }

                override fun onImageLoadError(e: Exception) {
                    mainHandler.post(release)
                }
            },
        )
        mainHandler.postDelayed(release, RETIRE_TIMEOUT_MS)
    }

    /**
     * Check if the image can be panned to the left
     */
    fun canPanLeft(): Boolean = canPan { it.left }

    /**
     * Check if the image can be panned to the right
     */
    fun canPanRight(): Boolean = canPan { it.right }

    /**
     * Check whether the image can be panned.
     * @param fn a function that returns the direction to check for
     */
    private fun canPan(fn: (RectF) -> Float): Boolean {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            RectF().let {
                view.getPanRemaining(it)
                return fn(it) > 1
            }
        }
        return false
    }

    /**
     * Pans the image to the left by a screen's width worth.
     */
    fun panLeft() {
        pan { center, view -> center.also { it.x -= view.width / view.scale } }
    }

    /**
     * Pans the image to the right by a screen's width worth.
     */
    fun panRight() {
        pan { center, view -> center.also { it.x += view.width / view.scale } }
    }

    /**
     * Pans the image.
     * @param fn a function that computes the new center of the image
     */
    private fun pan(fn: (PointF, SubsamplingScaleImageView) -> PointF) {
        (pageView as? SubsamplingScaleImageView)?.let { view ->
            val target = fn(view.center ?: return, view)
            view.animateCenter(target)!!
                .withEasing(EASE_OUT_QUAD)
                .withDuration(250)
                .withInterruptible(true)
                .start()
        }
    }

    private fun prepareNonAnimatedImageView() {
        // A request still running for an older image must not show its result after this one.
        requestGeneration++
        loadRequest?.dispose()
        loadRequest = null
        animRequest?.dispose()
        animRequest = null
        val existing = pageView as? SubsamplingScaleImageView
        if (existing != null) {
            // A viewer that is still reading its stream must not be reset: it is replaced by a new one.
            if (existing !in readingStream) return
            retire(existing)
        }
        removeView(pageView)

        pageView = if (isWebtoon) {
            WebtoonSubsamplingImageView(context)
        } else {
            SubsamplingScaleImageView(context)
        }.apply {
            setDoubleTapZoomStyle(SubsamplingScaleImageView.ZOOM_FOCUS_CENTER)
            setPanLimit(SubsamplingScaleImageView.PAN_LIMIT_INSIDE)
            setMinimumTileDpi(180)
            setOnStateChangedListener(
                object : SubsamplingScaleImageView.OnStateChangedListener {
                    override fun onScaleChanged(newScale: Float, origin: Int) {
                        this@ReaderPageImageView.onScaleChanged(newScale)
                    }

                    override fun onCenterChanged(newCenter: PointF?, origin: Int) {
                        // Not used
                    }
                },
            )
            setOnClickListener { this@ReaderPageImageView.onViewClicked() }
        }
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
    }

    private fun SubsamplingScaleImageView.setupZoom(config: Config?) {
        // 5x zoom
        maxScale = scale * MAX_ZOOM_SCALE
        setDoubleTapZoomScale(scale * 2)

        when (config?.zoomStartPosition) {
            ZoomStartPosition.LEFT -> setScaleAndCenter(scale, PointF(0F, 0F))
            ZoomStartPosition.RIGHT -> setScaleAndCenter(scale, PointF(sWidth.toFloat(), 0F))
            ZoomStartPosition.CENTER -> setScaleAndCenter(scale, center)
            null -> {}
        }
    }

    /** Puts back the zoom and place saved by [replaceNonAnimated]. @return true if it did */
    private fun SubsamplingScaleImageView.restorePendingState(): Boolean {
        val saved = pendingRestore ?: return false
        pendingRestore = null
        if (sWidth <= 0 || saved.width <= 0f) return false
        val ratio = sWidth / saved.width
        setScaleAndCenter(saved.scale / ratio, PointF(saved.center.x * ratio, saved.center.y * ratio))
        return true
    }

    private fun setNonAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? SubsamplingScaleImageView)?.apply {
        val view = this
        val currentGen = ++requestGeneration
        setDoubleTapZoomDuration(config.zoomDuration.getSystemScaledDuration())
        setMinimumScaleType(config.minimumScaleType)
        setMinimumDpi(1) // Just so that very small image will be fit for initial load
        setCropBorders(config.cropBorders)
        setOnImageEventListener(
            object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                override fun onReady() {
                    readingStream.remove(view)
                    if (currentGen != requestGeneration) return
                    setupZoom(config)
                    val restored = restorePendingState()
                    if (!restored && isVisibleOnScreen()) landscapeZoom(true)
                    this@ReaderPageImageView.onImageLoaded()
                }

                override fun onImageLoadError(e: Exception) {
                    readingStream.remove(view)
                    if (currentGen != requestGeneration) return
                    this@ReaderPageImageView.onImageLoadError(e)
                }
            },
        )

        when (data) {
            is Bitmap -> {
                if (data.isRecycled) {
                    onImageLoadError(IllegalStateException("Recycled bitmap"))
                    return@apply
                }
                setImage(ImageSource.bitmap(data))
                isVisible = true
            }
            is BitmapDrawable -> {
                val bmp = data.bitmap
                if (bmp == null || bmp.isRecycled) {
                    onImageLoadError(IllegalStateException("Recycled bitmap drawable"))
                    return@apply
                }
                setImage(ImageSource.bitmap(bmp))
                isVisible = true
            }
            is BufferedSource -> {
                if (!isWebtoon) {
                    readingStream.add(view)
                    setImage(ImageSource.inputStream(data.inputStream()))
                    isVisible = true
                    return@apply
                }

                ImageRequest.Builder(context)
                    .data(data)
                    .memoryCachePolicy(CachePolicy.DISABLED)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .target(
                        onSuccess = { result ->
                            if (currentGen != requestGeneration) return@target
                            val bmp = (result as? BitmapImage)?.bitmap
                            if (bmp == null || bmp.isRecycled) {
                                onImageLoadError(IllegalStateException("Recycled or non-bitmap Coil result"))
                                return@target
                            }
                            setImage(ImageSource.bitmap(bmp))
                            isVisible = true
                        },
                    )
                    .listener(
                        onError = { _, result ->
                            if (currentGen != requestGeneration) return@listener
                            onImageLoadError(result.throwable)
                        },
                    )
                    .size(ViewSizeResolver(this@ReaderPageImageView))
                    .precision(Precision.INEXACT)
                    .cropBorders(config.cropBorders)
                    .customDecoder(true)
                    .crossfade(false)
                    .build()
                    .let { loadRequest = context.imageLoader.enqueue(it) }
            }
            else -> {
                throw IllegalArgumentException("Not implemented for class ${data::class.simpleName}")
            }
        }
    }

    private fun prepareAnimatedImageView() {
        requestGeneration++
        loadRequest?.dispose()
        loadRequest = null
        animRequest?.dispose()
        animRequest = null
        if (pageView is AppCompatImageView) return
        removeView(pageView)

        pageView = if (isWebtoon) {
            AppCompatImageView(context)
        } else {
            PhotoView(context)
        }.apply {
            adjustViewBounds = true

            if (this is PhotoView) {
                setScaleLevels(1F, 2F, MAX_ZOOM_SCALE)
                // Force 2 scale levels on double tap
                setOnDoubleTapListener(
                    object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDoubleTap(e: MotionEvent): Boolean {
                            if (scale > 1F) {
                                setScale(1F, e.x, e.y, true)
                            } else {
                                setScale(2F, e.x, e.y, true)
                            }
                            return true
                        }

                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                            this@ReaderPageImageView.onViewClicked()
                            return super.onSingleTapConfirmed(e)
                        }
                    },
                )
                setOnScaleChangeListener { _, _, _ ->
                    this@ReaderPageImageView.onScaleChanged(scale)
                }
            }
        }
        addView(pageView, MATCH_PARENT, MATCH_PARENT)
    }

    private fun setAnimatedImage(
        data: Any,
        config: Config,
    ) = (pageView as? AppCompatImageView)?.apply {
        animRequest?.dispose()
        val currentGen = ++requestGeneration
        if (this is PhotoView) {
            setZoomTransitionDuration(config.zoomDuration.getSystemScaledDuration())
        }

        val request = ImageRequest.Builder(context)
            .data(data)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .target(
                onSuccess = { result ->
                    if (currentGen != requestGeneration) return@target
                    val drawable = result.asDrawable(context.resources)
                    setImageDrawable(drawable)
                    (drawable as? Animatable)?.start()
                    isVisible = true
                    this@ReaderPageImageView.onImageLoaded()
                },
            )
            .listener(
                onError = { _, result ->
                    if (currentGen != requestGeneration) return@listener
                    onImageLoadError(result.throwable)
                },
            )
            .crossfade(false)
            .build()
        animRequest = context.imageLoader.enqueue(request)
    }

    private fun Int.getSystemScaledDuration(): Int {
        return (this * context.animatorDurationScale).toInt().coerceAtLeast(1)
    }

    /**
     * All of the config except [zoomDuration] will only be used for non-animated image.
     */
    data class Config(
        val zoomDuration: Int,
        val minimumScaleType: Int = SCALE_TYPE_CENTER_INSIDE,
        val cropBorders: Boolean = false,
        val zoomStartPosition: ZoomStartPosition = ZoomStartPosition.CENTER,
        val landscapeZoom: Boolean = false,
    )

    enum class ZoomStartPosition {
        LEFT,
        CENTER,
        RIGHT,
    }
}

private const val MAX_ZOOM_SCALE = 5F

/** The image counts as zoomed in when its scale is this much bigger than the smallest one. */
private const val ZOOMED_FACTOR = 1.05F

/** A viewer that was taken off the screen while reading its stream is recycled after this long at the latest. */
private const val RETIRE_TIMEOUT_MS = 15_000L
