package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.core.view.isVisible
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefetcher
import eu.kanade.tachiyomi.ui.reader.colorize.PageColorizer
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.widget.ViewPagerAdapter
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * View of the ViewPager that contains a page of a chapter.
 */
@SuppressLint("ViewConstructor")
class PagerPageHolder(
    readerThemedContext: Context,
    val viewer: PagerViewer,
    val page: ReaderPage,
) : ReaderPageImageView(readerThemedContext), ViewPagerAdapter.PositionableView {

    /**
     * Item that identifies this view. Needed by the adapter to not recreate views.
     */
    override val item
        get() = page

    /**
     * Loading progress bar to indicate the current progress.
     */
    private var progressIndicator: ReaderProgressIndicator? = null

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    private val scope = MainScope()

    /**
     * Job for loading the page and processing changes to the page's status.
     */
    private var loadJob: Job? = null

    init {
        loadJob = scope.launch { loadPageAndProcessStatus() }
    }

    /**
     * Called when this view is detached from the window. Unsubscribes any active subscription.
     */
    @SuppressLint("ClickableViewAccessibility")
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        loadJob?.cancel()
        loadJob = null
    }

    private fun initProgressIndicator() {
        if (progressIndicator == null) {
            progressIndicator = ReaderProgressIndicator(context)
            addView(progressIndicator)
        }
    }

    /**
     * Loads the page and processes changes to the page's status.
     */
    private suspend fun loadPageAndProcessStatus() {
        val loader = page.chapter.pageLoader ?: return

        supervisorScope {
            launchIO {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator?.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage()
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading.
     */
    private fun setDownloading() {
        initProgressIndicator()
        progressIndicator?.show()
        removeErrorLayout()
    }

    private sealed interface PreparedImage {
        class DirectBitmap(val bitmap: Bitmap, val background: Drawable?) : PreparedImage
        class Source(
            val source: BufferedSource,
            val isAnimated: Boolean,
            val background: Drawable?,
            /** Nothing was processed: this is the original page, which may already be on screen. */
            val unchanged: Boolean = false,
        ) : PreparedImage
    }

    /** Completed when the original page, shown while the processed one is being made, is on screen. */
    @Volatile
    private var previewReady: CompletableDeferred<Unit>? = null

    /** A small spinner in the corner: shown while the original page is on screen and the processed one is made. */
    private var processingIndicator: ReaderProgressIndicator? = null

    private fun showProcessingIndicator() {
        val indicator = processingIndicator ?: ReaderProgressIndicator(context).also { created ->
            val margin = (PROCESSING_INDICATOR_MARGIN_DP * resources.displayMetrics.density).toInt()
            created.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END)
                .apply { setMargins(margin, margin, margin, margin) }
            created.scaleX = PROCESSING_INDICATOR_SCALE
            created.scaleY = PROCESSING_INDICATOR_SCALE
            created.setProgress(0)
            addView(created)
            processingIndicator = created
        }
        indicator.show()
        indicator.bringToFront()
    }

    private fun hideProcessingIndicator() {
        processingIndicator?.hide()
    }

    private fun imageConfig() = Config(
        zoomDuration = viewer.config.doubleTapAnimDuration,
        minimumScaleType = viewer.config.imageScaleType,
        cropBorders = viewer.config.imageCropBorders,
        zoomStartPosition = viewer.config.imageZoomType,
        landscapeZoom = viewer.config.landscapeZoom,
    )

    /** The original page is shown first only when it is what the viewer would show (no split, no rotation). */
    private fun canShowPreview(): Boolean =
        AiConfig.anyEnabled && !viewer.config.dualPageRotateToFit && !viewer.config.dualPageSplit

    /**
     * Shows the original page while the processed one is made.
     * @return false if nothing was shown (an animated image)
     */
    private suspend fun showPreview(streamFn: () -> InputStream): Boolean {
        val source = withIOContext { streamFn().use { Buffer().readFrom(it) } }
        if (ImageUtil.isAnimatedAndSupported(source)) return false
        previewReady = CompletableDeferred()
        withUIContext {
            setImage(source, false, imageConfig())
            showProcessingIndicator()
        }
        return true
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator?.setProgress(0)

        val streamFn = page.stream ?: return

        try {
            var previewShown = false
            val prepared = coroutineScope {
                val processing = async { prepareImage(streamFn) }
                if (canShowPreview()) {
                    // A page that is ready at once (already in the cache) needs no preview.
                    val early = withTimeoutOrNull(PREVIEW_DELAY_MS) { processing.await() }
                    if (early == null) previewShown = showPreview(streamFn)
                }
                processing.await()
            }

            AiPrefetcher.onPageShown(context, page)
            // The new image goes in after the preview is on screen, so the two never overlap.
            if (previewShown) withTimeoutOrNull(PREVIEW_READY_TIMEOUT_MS) { previewReady?.await() }
            withUIContext {
                val pageImageConfig = imageConfig()
                when (prepared) {
                    is PreparedImage.DirectBitmap -> {
                        if (previewShown) replaceImage(prepared.bitmap, pageImageConfig) else setImage(prepared.bitmap, pageImageConfig)
                        if (prepared.background != null) {
                            pageBackground = prepared.background
                        }
                    }
                    is PreparedImage.Source -> {
                        if (previewShown && !prepared.isAnimated) {
                            // Nothing to replace when the page was not changed.
                            if (!prepared.unchanged) replaceImage(prepared.source, pageImageConfig)
                        } else {
                            setImage(prepared.source, prepared.isAnimated, pageImageConfig)
                        }
                        if (!prepared.isAnimated) {
                            pageBackground = prepared.background
                        }
                    }
                }
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withUIContext {
                setError(e)
            }
        } finally {
            hideProcessingIndicator()
        }
    }

    /** Makes the page that will be shown (processed if the AI features are on). */
    private suspend fun prepareImage(streamFn: () -> InputStream): PreparedImage = withIOContext {
        val canUseDirectBitmap = AiConfig.anyEnabled &&
            !viewer.config.dualPageRotateToFit &&
            !viewer.config.dualPageSplit

        var originalSource: BufferedSource? = null
        val colorizerResult: PageColorizer.DisplayResult? = if (AiConfig.anyEnabled) {
            streamFn().use { stream ->
                val original = Buffer().readFrom(stream)
                originalSource = original
                PageColorizer.processForDisplay(context, original, canUseDirectBitmap)
            }
        } else {
            null
        }

        if (canUseDirectBitmap && colorizerResult is PageColorizer.DisplayResult.DirectBitmap) {
            val bmp = colorizerResult.bitmap
            if (!bmp.isRecycled) {
                return@withIOContext PreparedImage.DirectBitmap(bmp, background = null)
            }
        }

        val baseSource: BufferedSource = when (colorizerResult) {
            is PageColorizer.DisplayResult.Source -> colorizerResult.source
            is PageColorizer.DisplayResult.DirectBitmap -> {
                streamFn().use { stream ->
                    Buffer().readFrom(stream)
                }
            }
            null -> {
                streamFn().use { stream ->
                    Buffer().readFrom(stream)
                }
            }
        }

        val finalSource = process(page, baseSource)
        val isAnimated = ImageUtil.isAnimatedAndSupported(finalSource)
        val background = if (!isAnimated && viewer.config.automaticBackground) {
            ImageUtil.chooseBackground(context, finalSource.peek().inputStream())
        } else {
            null
        }
        val unchanged = colorizerResult is PageColorizer.DisplayResult.Source &&
            colorizerResult.source === originalSource &&
            finalSource === baseSource
        PreparedImage.Source(finalSource, isAnimated, background, unchanged)
    }

    private fun process(page: ReaderPage, imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (!viewer.config.dualPageSplit) {
            return imageSource
        }

        if (page is InsertPage) {
            return splitInHalf(imageSource)
        }

        val isDoublePage = ImageUtil.isWideImage(imageSource)
        if (!isDoublePage) {
            return imageSource
        }

        onPageSplit(page)

        return splitInHalf(imageSource)
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    private fun splitInHalf(imageSource: BufferedSource): BufferedSource {
        var side = when {
            viewer is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.RIGHT
            viewer !is L2RPagerViewer && page is InsertPage -> ImageUtil.Side.LEFT
            viewer is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.LEFT
            viewer !is L2RPagerViewer && page !is InsertPage -> ImageUtil.Side.RIGHT
            else -> error("We should choose a side!")
        }

        if (viewer.config.dualPageInvert) {
            side = when (side) {
                ImageUtil.Side.RIGHT -> ImageUtil.Side.LEFT
                ImageUtil.Side.LEFT -> ImageUtil.Side.RIGHT
            }
        }

        return ImageUtil.splitInHalf(imageSource, side)
    }

    private fun onPageSplit(page: ReaderPage) {
        val newPage = InsertPage(page)
        viewer.onPageSplit(page, newPage)
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressIndicator?.hide()
        showErrorLayout(error)
    }

    override fun onImageLoaded() {
        super.onImageLoaded()
        progressIndicator?.hide()
        previewReady?.complete(Unit)
    }

    /**
     * Called when an image fails to decode.
     */
    override fun onImageLoadError(error: Throwable?) {
        super.onImageLoadError(error)
        setError(error)
    }

    /**
     * Called when an image is zoomed in/out.
     */
    override fun onScaleChanged(newScale: Float) {
        super.onScaleChanged(newScale)
        viewer.activity.hideMenu()
    }

    private fun showErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), this, true)
            errorLayout?.actionRetry?.viewer = viewer
            errorLayout?.actionRetry?.setOnClickListener {
                page.chapter.pageLoader?.retryPage(page)
            }
        }

        val imageUrl = page.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.viewer = viewer
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        errorLayout?.root?.isVisible = true
        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.root?.isVisible = false
        errorLayout = null
    }
}

/**
 * The original page appears only if the processed one is not ready after this many milliseconds.
 * 0: it appears at once whenever the AI features are on. A value such as 250 avoids a flash of the original
 * on a page that was already processed (in the cache).
 */
private const val PREVIEW_DELAY_MS = 0L

/** The longest wait for the original page to be on screen before the processed one replaces it. */
private const val PREVIEW_READY_TIMEOUT_MS = 1500L

/** The size of the small spinner shown while the processed page is made, compared to the normal one. */
private const val PROCESSING_INDICATOR_SCALE = 0.6f

/** The distance of that spinner from the corner of the page. */
private const val PROCESSING_INDICATOR_MARGIN_DP = 12
