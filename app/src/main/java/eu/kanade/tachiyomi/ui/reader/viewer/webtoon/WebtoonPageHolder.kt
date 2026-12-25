package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.res.Resources
import android.graphics.Bitmap
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefetcher
import eu.kanade.tachiyomi.ui.reader.colorize.PageColorizer
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import java.io.InputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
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
 * Holder of the webtoon reader for a single page of a chapter.
 *
 * @param frame the root view for this holder.
 * @param viewer the webtoon viewer.
 * @constructor creates a new webtoon holder.
 */
class WebtoonPageHolder(
    private val frame: ReaderPageImageView,
    viewer: WebtoonViewer,
) : WebtoonBaseHolder(frame, viewer) {

    /**
     * Loading progress bar to indicate the current progress.
     */
    private val progressIndicator = createProgressIndicator()

    /**
     * Progress bar container. Needed to keep a minimum height size of the holder, otherwise the
     * adapter would create more views to fill the screen, which is not wanted.
     */
    private lateinit var progressContainer: ViewGroup

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    /**
     * Getter to retrieve the height of the recycler view.
     */
    private val parentHeight
        get() = viewer.recycler.height

    /**
     * Page of a chapter.
     */
    private var page: ReaderPage? = null

    private val scope = MainScope()

    /**
     * Job for loading the page.
     */
    private var loadJob: Job? = null

    /** Monotonic token to ignore stale async work after bind/recycle. */
    private var bindGeneration: Long = 0

    init {
        refreshLayoutParams()

        frame.onImageLoaded = { onImageDecoded() }
        frame.onImageLoadError = { error -> setError(error) }
        frame.onScaleChanged = { viewer.activity.hideMenu() }
    }

    /**
     * Binds the given [page] with this view holder, subscribing to its state.
     */
    fun bind(page: ReaderPage) {
        bindGeneration++
        previewReady?.cancel()
        previewReady = null
        this.page = page
        loadJob?.cancel()
        loadJob = scope.launch { loadPageAndProcessStatus() }
        refreshLayoutParams()
    }

    private fun refreshLayoutParams() {
        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (!viewer.isContinuous) {
                bottomMargin = 15.dpToPx
            }

            val margin = Resources.getSystem().displayMetrics.widthPixels * (viewer.config.sidePadding / 100f)
            marginEnd = margin.toInt()
            marginStart = margin.toInt()
        }
    }

    /**
     * Called when the view is recycled and added to the view pool.
     */
    override fun recycle() {
        bindGeneration++
        previewReady?.cancel()
        previewReady = null
        loadJob?.cancel()
        loadJob = null

        hideProcessingIndicator()
        removeErrorLayout()
        frame.recycle()
        progressIndicator.setProgress(0)
        progressContainer.isVisible = true
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if there is no page or the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val page = page ?: return
        val loader = page.chapter.pageLoader ?: return
        val expectedGen = bindGeneration
        supervisorScope {
            launchIO {
                if (expectedGen == bindGeneration) loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                if (expectedGen != bindGeneration) return@collectLatest
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            if (expectedGen != bindGeneration) return@collectLatest
                            progressIndicator.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage(expectedGen)
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading
     */
    private fun setDownloading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    private sealed interface PreparedImage {
        class DirectBitmap(val bitmap: Bitmap) : PreparedImage
        class Source(
            val source: BufferedSource,
            val isAnimated: Boolean,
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
        if (!AiConfig.processingIndicator) return

        val indicator = processingIndicator ?: ReaderProgressIndicator(context).also { created ->
            val margin = (PROCESSING_INDICATOR_MARGIN_DP * context.resources.displayMetrics.density).toInt()
            created.layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                setMargins(margin, margin, margin, margin)
            }
            created.scaleX = PROCESSING_INDICATOR_SCALE
            created.scaleY = PROCESSING_INDICATOR_SCALE
            created.setProgress(0)
            frame.addView(created)
            processingIndicator = created
        }
        indicator.show()
        indicator.bringToFront()
    }

    private fun hideProcessingIndicator() {
        processingIndicator?.hide()
    }

    private fun imageConfig() = ReaderPageImageView.Config(
        zoomDuration = viewer.config.doubleTapAnimDuration,
        minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
        cropBorders = viewer.config.imageCropBorders,
    )

    /** The original page is shown first only when it is what the viewer would show (no split, no rotation). */
    private fun canShowPreview(): Boolean =
        AiConfig.anyEnabled && !viewer.config.dualPageRotateToFit && !viewer.config.dualPageSplit

    /**
     * Shows the original page while the processed one is made.
     * @return false if nothing was shown (an animated image)
     */
    private suspend fun showPreview(streamFn: () -> InputStream, expectedGen: Long): Boolean {
        val source = withIOContext { streamFn().use { Buffer().readFrom(it) } }
        if (expectedGen != bindGeneration) return false
        if (ImageUtil.isAnimatedAndSupported(source)) return false
        val deferred = CompletableDeferred<Unit>()
        previewReady = deferred
        withUIContext {
            if (expectedGen != bindGeneration) return@withUIContext
            frame.setImage(source, false, imageConfig())
            if (AiConfig.processingIndicator) showProcessingIndicator()
        }
        return expectedGen == bindGeneration
    }

    private suspend fun setImage(expectedGen: Long) {
        progressIndicator.setProgress(0)

        val currentPage = page ?: return
        val streamFn = currentPage.stream ?: return

        try {
            var previewShown = false
            val prepared = coroutineScope {
                val processing = async { prepareImage(streamFn) }
                if (canShowPreview()) {
                    // A page that is ready at once (already in the cache) needs no preview.
                    val early = withTimeoutOrNull(PREVIEW_DELAY_MS) { processing.await() }
                    if (early == null && expectedGen == bindGeneration) {
                        previewShown = showPreview(streamFn, expectedGen)
                    }
                }
                processing.await()
            }

            if (expectedGen != bindGeneration) return

            // The new image goes in after the preview is on screen, so the two never overlap.
            if (previewShown) {
                val deferred = previewReady
                if (deferred != null) {
                    withTimeoutOrNull(PREVIEW_READY_TIMEOUT_MS) { deferred.await() }
                }
            }
            if (expectedGen != bindGeneration) return

            withUIContext {
                if (expectedGen != bindGeneration) return@withUIContext
                AiPrefetcher.onPageShown(context, currentPage)
                val pageImageConfig = imageConfig()
                when (prepared) {
                    is PreparedImage.DirectBitmap -> {
                        if (prepared.bitmap.isRecycled) return@withUIContext
                        if (previewShown) {
                            frame.replaceImage(prepared.bitmap, pageImageConfig)
                        } else {
                            frame.setImage(prepared.bitmap, pageImageConfig)
                        }
                    }
                    is PreparedImage.Source -> {
                        if (previewShown && !prepared.isAnimated) {
                            // Nothing to replace when the page was not changed.
                            if (!prepared.unchanged) frame.replaceImage(prepared.source, pageImageConfig)
                        } else {
                            frame.setImage(prepared.source, prepared.isAnimated, pageImageConfig)
                        }
                    }
                }
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            if (expectedGen != bindGeneration) return
            logcat(LogPriority.ERROR, e)
            withUIContext {
                if (expectedGen == bindGeneration) setError(e)
            }
        } finally {
            if (expectedGen == bindGeneration) hideProcessingIndicator()
        }
    }

    /** Makes the page that will be shown (processed if the AI features are on). */
    private suspend fun prepareImage(streamFn: () -> InputStream): PreparedImage = withIOContext {
        val canUseDirectBitmap = AiConfig.anyEnabled &&
            !viewer.config.dualPageRotateToFit &&
            !viewer.config.dualPageSplit &&
            !viewer.config.imageCropBorders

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
                return@withIOContext PreparedImage.DirectBitmap(bmp)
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

        val finalSource = process(baseSource)
        val isAnimated = ImageUtil.isAnimatedAndSupported(finalSource)
        val unchanged = colorizerResult is PageColorizer.DisplayResult.Source &&
            colorizerResult.source === originalSource &&
            finalSource === baseSource
        PreparedImage.Source(finalSource, isAnimated, unchanged)
    }

    private fun process(imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (viewer.config.dualPageSplit) {
            val isDoublePage = ImageUtil.isWideImage(imageSource)
            if (isDoublePage) {
                val upperSide = if (viewer.config.dualPageInvert) ImageUtil.Side.LEFT else ImageUtil.Side.RIGHT
                return ImageUtil.splitAndMerge(imageSource, upperSide)
            }
        }

        return imageSource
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

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressContainer.isVisible = false
        initErrorLayout(error)
    }

    /**
     * Called when the image is decoded and going to be displayed.
     */
    private fun onImageDecoded() {
        progressContainer.isVisible = false
        removeErrorLayout()
        previewReady?.complete(Unit)
    }

    /**
     * Creates a new progress bar.
     */
    private fun createProgressIndicator(): ReaderProgressIndicator {
        progressContainer = FrameLayout(context)
        frame.addView(progressContainer, MATCH_PARENT, parentHeight)

        val progress = ReaderProgressIndicator(context).apply {
            updateLayoutParams<FrameLayout.LayoutParams> {
                updateMargins(top = parentHeight / 4)
            }
        }
        progressContainer.addView(progress)
        return progress
    }

    /**
     * Initializes a button to retry pages.
     */
    private fun initErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), frame, true)
            errorLayout?.root?.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, (parentHeight * 0.8).toInt())
            errorLayout?.actionRetry?.setOnClickListener {
                page?.let { it.chapter.pageLoader?.retryPage(it) }
            }
        }

        val imageUrl = page?.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let {
            frame.removeView(it.root)
            errorLayout = null
        }
    }
}

/**
 * The original page appears only if the processed one is not ready after this many milliseconds.
 * 0: it appears at once whenever the AI features are on. A value such as 250 avoids a flash of the original
 * on a page that was already processed (in the cache).
 */
private const val PREVIEW_DELAY_MS = 0L

/** The longest wait for the original page to be on screen before the processed one replaces it. */
private const val PREVIEW_READY_TIMEOUT_MS = 3000L

/** The size of the small spinner shown while the processed page is made, compared to the normal one. */
private const val PROCESSING_INDICATOR_SCALE = 0.6f

/** The distance of that spinner from the corner of the page. */
private const val PROCESSING_INDICATOR_MARGIN_DP = 12
