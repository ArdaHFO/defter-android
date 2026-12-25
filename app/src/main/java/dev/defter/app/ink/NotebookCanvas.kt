package dev.defter.app.ink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.VelocityTracker
import android.widget.OverScroller
import dev.defter.app.localization.tr
import dev.defter.app.model.*
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sin

/** Native document-coordinate editor. Only completed gestures become persistent edits. */
class NotebookCanvas(context: Context) : View(context) {
    private val renderPixelBudget = if ((context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true) 1_000_000.0 else 4_000_000.0
    private val frameCache = PageFrameCache(renderPixelBudget, onReady = { postInvalidateOnAnimation() },
        onError = { onEditingError?.invoke(tr("Çizim işlemi tamamlanamadı.")) })
    private val liveStrokeRaster = LiveStrokeRaster(renderPixelBudget)
    internal var renderedFrames = 0L; private set
    internal val pendingPageRenders get() = frameCache.pendingJobs
    internal val completedPageRenders get() = frameCache.backgroundRenders
    var document: PageDocument? = null
        set(value) {
            if (field === value) return
            val changedPage = field?.id != value?.id
            // Immutable element snapshots: deep equality can traverse an old notebook's
            // entire ink history on Main, including duplicated pages with matching IDs.
            val changedContent = field?.elements !== value?.elements
            field = value
            if (changedPage) {
                if (!continuous || (pointerId >= 0 && mode != Mode.PAN && !multiTouch)) cancelGesture()
                select(null)
                if (!continuous) resetViewport()
            } else {
                if (changedContent && pointerId >= 0) {
                    // An undo or another editor update must not be overwritten by staged input.
                    cancelGesture()
                }
                if (selection.isNotEmpty()) {
                    val existingIds = value?.elements?.mapTo(hashSetOf()) { it.id }.orEmpty()
                    selectMany(selection.filterTo(linkedSetOf()) { it in existingIds })
                }
            }
            invalidate()
        }

    var config: DrawingConfig = DrawingConfig()
        set(value) {
            val changed = field != value
            if (!changed) return
            if (changed) cancelGesture()
            field = value
            // Equivalent AndroidView updates must not clear a finger long-press selection.
            if (changed && value.tool != DrawingTool.SELECT && value.tool != DrawingTool.LASSO) select(null)
            invalidate()
        }

    var assets: Map<String, Bitmap> = emptyMap()
        set(value) { if (field === value) return; field = value; invalidate() }

    var isReadOnly: Boolean = false
        set(value) {
            if (field == value) return
            val wasContinuous = continuous
            if (field != value) cancelGesture()
            field = value
            if (value) select(null)
            if (wasContinuous != continuous) resetViewport()
            invalidate()
        }

    var onDocumentChanged: ((PageDocument) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onSelectionChanged: ((String?) -> Unit)? = null
    var onSelectionIdsChanged: ((Set<String>) -> Unit)? = null
    var onEditingError: ((String) -> Unit)? = null
    var onTemporaryEraserChanged: ((Boolean) -> Unit)? = null
    var eyedropperActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            clearEyedropper()
            if (value) cancelGesture()
            invalidate()
        }
    var onColorPicked: ((Int) -> Unit)? = null
    var onEraserStrokeFinished: (() -> Unit)? = null
    var onUndoRequested: (() -> Unit)? = null
    var onRedoRequested: (() -> Unit)? = null
    /** Coordinates are logical page coordinates, not screen/window coordinates. */
    var onContextMenuRequested: ((Float, Float) -> Unit)? = null
    var onPageEdgeGesture: ((PageEdgeDirection) -> Unit)? = null
    var onPageEdgeProgress: ((PageEdgeProgress?) -> Unit)? = null
    /** Called with intersecting page IDs and the page nearest the viewport center. */
    var onVisiblePagesChanged: ((List<String>, String?) -> Unit)? = null
    var onViewportChanged: ((NotebookViewport) -> Unit)? = null
        set(value) { if (field === value) return; field = value; if (value != null) notifyViewport() }
    /** Must synchronously activate a cached page in the model before an edit can begin. */
    var onPageActivationRequested: ((String) -> Boolean)? = null
    private var pageOrder: List<String> = emptyList()
    private var suppliedPageOrder: List<String>? = null
    private var suppliedDocuments: Map<String, PageDocument>? = null
    private var suppliedAssets: Map<String, Map<String, Bitmap>>? = null
    private var pageIdSet: Set<String> = emptySet()
    // An edit on a partially visible page owns Undo until the user actually scrolls again.
    private var inputPagePinned = false
    private var windowDocuments: Map<String, PageDocument> = emptyMap()
    private var windowAssets: Map<String, Map<String, Bitmap>> = emptyMap()
    private val knownSizes = mutableMapOf<String, PageStripLayout.Size>()
    private val strip = PageStripLayout()
    private val continuous: Boolean get() = pageOrder.isNotEmpty() && !isReadOnly
    private var lastNavigationToken: Long? = null
    private var pendingNavigation: Pair<String, Boolean>? = null
    private val viewportRunnable = Runnable {
        if (!continuous) return@Runnable
        val top = -offsetY / scale
        val bottom = (height - offsetY) / scale
        val slots = strip.visible(top, bottom)
        val visible = slots.map { it.id }
        val center = strip.nearest((height / 2f - offsetY) / scale)?.id
        onViewportChanged?.invoke(NotebookViewport(center, slots.map {
            PageViewportSlice(it.id, ((top - it.top) / it.height).coerceIn(0f, 1f), ((bottom - it.top) / it.height).coerceIn(0f, 1f))
        }, (-offsetX / (scale * PageStripLayout.WIDTH)).coerceIn(0f, 1f),
            ((width - offsetX) / (scale * PageStripLayout.WIDTH)).coerceIn(0f, 1f)))
        if (visible != lastVisibleIds || center != lastCenterId) {
            lastVisibleIds = visible
            lastCenterId = center
            onVisiblePagesChanged?.invoke(visible, center)
        }
        if (isEnabled && !inputPagePinned && pointerId < 0 && !multiTouch && !contextMenuShown && center != null && selection.isEmpty()) activatePage(center)
    }
    private var lastVisibleIds: List<String> = emptyList()
    private var lastCenterId: String? = null
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scroller = OverScroller(context)
    private var velocity: VelocityTracker? = null
    private val minimumFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val maximumFling = ViewConfiguration.get(context).scaledMaximumFlingVelocity

    /** Atomic window update. Empty order restores the original single-page editor. */
    fun setPageWindow(pageIds: List<String>, documents: Map<String, PageDocument>, assetsByPage: Map<String, Map<String, Bitmap>>) {
        if (pageIds === suppliedPageOrder && documents === suppliedDocuments && assetsByPage === suppliedAssets) return
        suppliedDocuments = documents
        suppliedAssets = assetsByPage
        val wasContinuous = continuous
        // The caller supplies immutable page-order snapshots. Color, save-status and ink
        // recompositions must not allocate or walk the complete notebook's ID list.
        val orderChanged = pageIds !== suppliedPageOrder && pageIds != pageOrder
        val order = if (orderChanged) pageIds.distinct() else pageOrder
        suppliedPageOrder = pageIds
        val ids = if (orderChanged) order.toHashSet() else pageIdSet
        val geometryChanged = orderChanged || documents.values.any {
            it.id in ids && knownSizes[it.id] != PageStripLayout.Size(it.width, it.height)
        }
        val anchor = if (geometryChanged) captureAnchor() else null
        val changedBook = orderChanged && pageOrder.isNotEmpty() && order.none { it in pageIdSet }
        if (changedBook) {
            cancelGesture()
            lastNavigationToken = null
            pendingNavigation = null
        }
        pageOrder = order
        pageIdSet = ids
        windowDocuments = documents.filterKeys { it in ids }.mapValues { (id, incoming) ->
            windowDocuments[id]?.takeIf { it.revision > incoming.revision && !changedBook } ?: incoming
        }
        windowAssets = assetsByPage.filterKeys { it in windowDocuments }
        frameCache.retainPages(windowDocuments.keys)
        if (orderChanged) knownSizes.keys.retainAll(ids)
        windowDocuments.values.forEach { knownSizes[it.id] = PageStripLayout.Size(it.width, it.height) }
        if (geometryChanged) strip.rebuild(order, knownSizes)
        if (wasContinuous != continuous || (continuous && changedBook)) resetViewport()
        else if (continuous && geometryChanged) restoreAnchor(anchor)
        if (pendingNavigation != null) applyPendingNavigation()
        notifyViewport()
        invalidate()
    }

    /** Call only for an explicit navigation request. Reusing a token never resets natural scroll. */
    fun navigateToPage(pageId: String, token: Long, atBottom: Boolean = false) {
        if (lastNavigationToken == token) return
        inputPagePinned = true
        lastNavigationToken = token
        pendingNavigation = pageId to atBottom
        applyPendingNavigation()
    }

    private fun applyPendingNavigation() {
        val (id, bottom) = pendingNavigation ?: return
        if (!continuous || width <= 0 || height <= 0) return
        val slot = strip.slot(id) ?: return
        cancelGesture()
        offsetY = if (bottom) height - 24f * resources.displayMetrics.density - slot.bottom * scale
            else 16f * resources.displayMetrics.density - slot.top * scale
        constrainViewport()
        pendingNavigation = null
        notifyViewport()
        invalidate()
    }

    internal fun pageBoundsInView(pageId: String): RectF? = strip.slot(pageId)?.let {
        RectF(offsetX, offsetY + it.top * scale, offsetX + PageStripLayout.WIDTH * scale, offsetY + it.bottom * scale)
    }

    private fun captureAnchor(): PageStripLayout.Anchor? {
        if (!continuous || scale <= 0f) return null
        val screenY = if (stylusActive) lastFocusY else height / 2f
        val y = (screenY - offsetY) / scale
        val slot = strip.nearest(y) ?: return null
        return PageStripLayout.Anchor(slot.id, (y - slot.top) / slot.height, screenY)
    }

    private fun restoreAnchor(anchor: PageStripLayout.Anchor?) {
        anchor?.let { strip.slot(it.id)?.let { slot -> offsetY = it.screenY - (slot.top + slot.height * it.fraction) * scale } }
        constrainViewport()
    }

    private fun notifyViewport() {
        if (!continuous || width <= 0 || height <= 0) return
        gestureHandler.removeCallbacks(viewportRunnable)
        gestureHandler.post(viewportRunnable)
    }

    private fun activatePage(id: String): Boolean {
        val loaded = windowDocuments[id] ?: return false
        if (document?.id == id) return true
        if (onPageActivationRequested?.invoke(id) != true) return false
        document = loaded
        return true
    }

    private fun inputPageAt(x: Float, y: Float): PageStripLayout.Slot? {
        if ((x - offsetX) / scale !in 0f..PageStripLayout.WIDTH) return null
        return strip.at((y - offsetY) / scale)
    }

    private val pageScale: Float get() = if (continuous) scale * (document?.let { PageStripLayout.WIDTH / it.width } ?: 1f) else scale
    private val pageOffsetY: Float get() = offsetY + if (continuous) (document?.id?.let(strip::slot)?.top ?: 0f) * scale else 0f
    private fun pageX(x: Float): Float = (x - offsetX) / pageScale
    private fun pageY(y: Float): Float = (y - pageOffsetY) / pageScale
    var edgeNavigationEnabled: Boolean = false
        set(value) { if (field != value) resetEdgePull(); field = value }
    var canNavigatePrevious: Boolean = false
        set(value) { if (field != value) resetEdgePull(); field = value }
    var canNavigateNext: Boolean = false
        set(value) { if (field != value) resetEdgePull(); field = value }
    var canAddPageAtEnd: Boolean = false
        set(value) { if (field != value) resetEdgePull(); field = value }

    val selectedElementId: String? get() = selectionId
    val selectedIds: Set<String> get() = selection.toSet()
    val selectedElements: List<PageElement> get() = document?.elements?.filter { it.id in selection }.orEmpty()
    var isTemporaryEraserActive: Boolean = false
        private set

    private enum class Mode { NONE, INK, SHAPE, ERASE, DRAG, LASSO, PAN }
    private var mode = Mode.NONE
    private var pointerId = -1
    private var stylusActive = false
    private var multiTouch = false
    private val gestureHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val edgePull = PageEdgePull(96f * resources.displayMetrics.density)
    private var publishedEdgeProgress: PageEdgeProgress? = null
    private var longPressTask: Runnable? = null
    private var holdToShapeTask: Runnable? = null
    private var holdAnchorX = 0f
    private var holdAnchorY = 0f
    private var holdPathLength = 0f
    private val holdSlopPx = 8f * resources.displayMetrics.density
    private val minHoldPathPx = 24f * resources.displayMetrics.density
    private val holdDurationMs = 450L
    private var heldShapeActive = false
    private var multiTapStartTime = 0L
    private var multiTapMaxPointers = 0
    private var multiTapMoved = false
    private var multiTapStartFocusX = 0f
    private var multiTapStartFocusY = 0f
    private var eraserCursorX = -1f
    private var eraserCursorY = -1f
    private var eraserCursorVisible = false
    private val eraserCursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val eraserCursorFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var eyedropperPointerId = -1
    private var eyedropperScreenX = 0f
    private var eyedropperScreenY = 0f
    private var eyedropperColor: Int? = null
    private val eyedropperPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val eyedropperStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var sampleBitmap: Bitmap? = null
    private var sampleCanvas: Canvas? = null
    private var gestureSequence = 0L
    private var fingerPanEligible = false
    private var fingerPanMoved = false
    private var contextMenuShown = false
    private var panStartScreenX = 0f
    private var panStartScreenY = 0f
    private var baseScale = 1f
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private val scale: Float get() = baseScale * zoom
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var startX = 0f
    private var startY = 0f
    private var lastInkX = 0f
    private var lastInkY = 0f
    private var gestureConfig = DrawingConfig()
    private var gestureTool = DrawingTool.PEN
    // Button changes split a contact into previews, never separate persistent edits.
    // A canceled contact discards every pen/eraser segment together.
    private var stagedElements: List<PageElement>? = null
    private var segmentAllowsTap = true
    private val points = ArrayList<InkPoint>()
    private var previewStroke: StrokeElement? = null
    private var previewShape: ShapeElement? = null
    private var selection = linkedSetOf<String>()
    private val selectionId: String? get() = selection.firstOrNull()
    private var draggedOriginals: List<PageElement> = emptyList()
    private var draggedPreviews: List<PageElement> = emptyList()
    private var dragFrameBase: List<PageElement>? = null
    private var dragFrameInput: List<PageElement>? = null
    private var dragFrameElements: List<PageElement>? = null
    private var cachedSelectedElements: List<PageElement>? = null
    private var cachedSelectedIds: Set<String> = emptySet()
    private var cachedSelectedBounds: RectF? = null
    private val scratchSelectionBounds = RectF()
    private val lassoPath = Path()
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6558D9.toInt()
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f, 9f), 0f)
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean = !stylusActive
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (stylusActive) return false
            val newZoom = (zoom * detector.scaleFactor).coerceIn(0.85f, 6.5f)
            if (newZoom != zoom) inputPagePinned = false
            val logicalX = (detector.focusX - offsetX) / scale
            val logicalY = (detector.focusY - offsetY) / scale
            zoom = newZoom
            offsetX = detector.focusX - logicalX * scale
            offsetY = detector.focusY - logicalY * scale
            constrainViewport()
            onZoomChanged?.invoke(zoom)
            invalidate()
            return true
        }
    })

    init {
        isFocusable = true
        contentDescription = tr("Defter sayfası. Kalemle yazın, iki parmakla yakınlaştırın.")
        setBackgroundColor(0xFFEEF1F6.toInt())
        setDefaultFocusHighlightEnabled(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val anchor = captureAnchor()
        cancelGesture()
        if (continuous && oldw > 0 && oldh > 0) {
            baseScale = ((w - 32f * resources.displayMetrics.density) / PageStripLayout.WIDTH).coerceAtLeast(.01f)
            restoreAnchor(anchor)
            notifyViewport()
        } else resetViewport()
        applyPendingNavigation()
    }

    fun resetViewport(atBottom: Boolean = false) {
        cancelGesture()
        inputPagePinned = true
        val page = document ?: return
        if (width <= 0 || height <= 0) return
        val padding = 16f * resources.displayMetrics.density
        // 100% means fit page width. In landscape this keeps handwriting readable;
        // the rest of the page is reached by vertical panning rather than shrinking it.
        val logicalWidth = if (continuous) PageStripLayout.WIDTH else page.width
        baseScale = ((width - padding * 2f) / logicalWidth).coerceAtLeast(0.01f)
        zoom = 1f
        offsetX = (width - logicalWidth * scale) / 2f
        val margin = 24f * resources.displayMetrics.density
        val slot = if (continuous) strip.slot(page.id) ?: pageOrder.firstOrNull()?.let(strip::slot) else null
        val pageHeight = (slot?.height ?: page.height) * scale
        offsetY = (if (atBottom && pageHeight > height - margin * 2f) height - pageHeight - margin else padding) - (slot?.top ?: 0f) * scale
        onZoomChanged?.invoke(zoom)
        notifyViewport()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        renderedFrames++
        val page = document ?: return
        val saved = canvas.save()
        // AndroidView may share an unclipped Compose drawing surface with sibling controls.
        // Clip in view coordinates before applying the document viewport transform.
        canvas.clipRect(0, 0, width, height)
        val edgeOffset = edgePull.visualOffsetPx
        if (edgeOffset != 0f) canvas.translate(0f, edgeOffset)
        if (continuous) {
            for (slot in strip.visible(-offsetY / scale, (height - offsetY) / scale)) {
                val pageSave = canvas.save()
                canvas.translate(offsetX, offsetY + slot.top * scale)
                canvas.scale(scale * slot.localScale, scale * slot.localScale)
                canvas.clipRect(0f, 0f, slot.size.width, slot.size.height)
                val loaded = if (slot.id == page.id) page else windowDocuments[slot.id]
                if (loaded != null) drawPageContents(canvas, loaded, windowAssets[slot.id] ?: if (slot.id == page.id) assets else emptyMap(), slot.id == page.id)
                else {
                    placeholderPaint.color = 0xFFFFFEF9.toInt()
                    canvas.drawRect(0f, 0f, slot.size.width, slot.size.height, placeholderPaint)
                    placeholderPaint.color = 0xFF8793A2.toInt()
                    placeholderPaint.textSize = 24f / slot.localScale
                    canvas.drawText("${strip.index(slot.id) + 1}", 32f / slot.localScale, 50f / slot.localScale, placeholderPaint)
                }
                canvas.restoreToCount(pageSave)
            }
            canvas.restoreToCount(saved)
            drawOverlays(canvas, page)
            return
        }
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)
        canvas.clipRect(0f, 0f, page.width, page.height)
        drawPageContents(canvas, page, assets, true)
        canvas.restoreToCount(saved)
        drawOverlays(canvas, page)
    }

    private fun drawOverlays(canvas: Canvas, page: PageDocument) {
        val density = resources.displayMetrics.density
        if (eraserCursorVisible && !isReadOnly) {
            val radiusPx = max(12f, config.width * 2f) * pageScale
            val darkPaper = Color.luminance(page.backgroundColor) < 0.45f
            eraserCursorFillPaint.color = if (darkPaper) 0x22FFFFFF else 0x1A000000
            eraserCursorPaint.color = if (darkPaper) 0xCCFFFFFF.toInt() else 0x9924344B.toInt()
            eraserCursorPaint.strokeWidth = 1.5f * density
            canvas.drawCircle(eraserCursorX, eraserCursorY, radiusPx, eraserCursorFillPaint)
            canvas.drawCircle(eraserCursorX, eraserCursorY, radiusPx, eraserCursorPaint)
        }
        val sampled = eyedropperColor
        if (eyedropperActive && sampled != null && !isReadOnly) {
            val radius = 24f * density
            val cx = eyedropperScreenX.coerceIn(radius + 4f * density, (width - radius - 4f * density).coerceAtLeast(radius))
            val cy = (eyedropperScreenY - 56f * density).coerceAtLeast(radius + 4f * density)
            eyedropperPaint.color = sampled
            canvas.drawCircle(cx, cy, radius, eyedropperPaint)
            eyedropperStrokePaint.color = 0xFFFFFFFF.toInt()
            eyedropperStrokePaint.strokeWidth = 3f * density
            canvas.drawCircle(cx, cy, radius, eyedropperStrokePaint)
            eyedropperStrokePaint.color = 0x66000000
            eyedropperStrokePaint.strokeWidth = 1f * density
            canvas.drawCircle(cx, cy, radius + 1.5f * density, eyedropperStrokePaint)
        }
    }

    private fun drawPageContents(canvas: Canvas, page: PageDocument, pageAssets: Map<String, Bitmap>, active: Boolean) {
        // A moving viewport must not allocate a screen-sized bitmap on each scroll frame.
        val movingViewport = mode == Mode.PAN || multiTouch || !scroller.isFinished
        if (!active) {
            frameCache.draw(canvas, page, pageAssets, scale * PageStripLayout.WIDTH / page.width, false)
            return
        }
        val previewPage = if (draggedPreviews.isNotEmpty()) {
            val base = stagedElements ?: page.elements
            if (dragFrameBase !== base || dragFrameInput !== draggedPreviews) {
                val replacements = draggedPreviews.associateBy { it.id }
                dragFrameElements = base.map { replacements[it.id] ?: it }
                dragFrameBase = base
                dragFrameInput = draggedPreviews
            }
            page.copy(elements = requireNotNull(dragFrameElements))
        } else stagedElements?.let { page.copy(elements = it) } ?: page
        frameCache.draw(canvas, previewPage, pageAssets, pageScale, !movingViewport,
            if (stagedElements != null || draggedPreviews.isNotEmpty()) gestureSequence else null)
        previewStroke?.let {
            if (it.kind == InkKind.PEN) liveStrokeRaster.draw(canvas, it, pageScale)
            else PageRenderer.drawElement(canvas, it, pageAssets)
        }
        previewShape?.let { PageRenderer.drawElement(canvas, it, pageAssets) }
        val selectedBounds = if (selection.isEmpty()) null else {
            if (cachedSelectedElements !== previewPage.elements || cachedSelectedIds != selection) {
                cachedSelectedElements = previewPage.elements
                cachedSelectedIds = selection.toSet()
                cachedSelectedBounds = InkEditing.groupBounds(previewPage.elements.filter { it.id in selection })
            }
            cachedSelectedBounds
        }
        if (selectedBounds != null && !isTemporaryEraserActive) {
            scratchSelectionBounds.set(selectedBounds)
            scratchSelectionBounds.inset(-8f / pageScale, -8f / pageScale)
            selectionPaint.strokeWidth = 1.5f / pageScale
            canvas.drawRect(scratchSelectionBounds, selectionPaint)
        }
        if (mode == Mode.LASSO && points.isNotEmpty()) {
            lassoPath.rewind()
            lassoPath.moveTo(points.first().x, points.first().y)
            for (index in 1 until points.size) lassoPath.lineTo(points[index].x, points[index].y)
            lassoPath.close()
            selectionPaint.strokeWidth = 1.5f / pageScale
            canvas.drawPath(lassoPath, selectionPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean = guardEditing { handleTouchEvent(event) }

    private inline fun guardEditing(action: () -> Boolean): Boolean = try {
        action()
    } catch (error: GeometryLimitException) {
        cancelGesture()
        onEditingError?.invoke(error.message ?: tr("Çizim işlemi tamamlanamadı."))
        invalidate()
        true
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            cancelGesture()
            return false
        }
        if (document == null) return false
        if (eyedropperActive && !isReadOnly) {
            handleEyedropperTouch(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) stopFling()
        parent?.requestDisallowInterceptTouchEvent(true)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val wasMultiTouch = multiTouch || event.pointerCount >= 2
            cancelGesture()
            resetMultiTap()
            if (wasMultiTouch) scaleDetector.onTouchEvent(event)
            invalidate()
            return true
        }
        val actionIndex = event.actionIndex
        val down = event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
        val toolType = event.getToolType(actionIndex)
        val newStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

        // A pen takes precedence over fingers. Palm pointers cannot change the pen's viewport.
        if (down && newStylus && !stylusActive) {
            // Limit unbuffered dispatch to stylus contacts; finger pan keeps Android resampling.
            if (!isReadOnly && config.tool != DrawingTool.HAND) requestUnbufferedDispatch(event)
            cancelGesture()
            beginGesture(event, actionIndex, true)
            invalidate()
            return true
        }
        if (stylusActive) {
            handleActivePointer(event)
            return true
        }

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            multiTapStartTime = event.eventTime
            multiTapMaxPointers = 1
            multiTapMoved = false
            if (continuous && toolType == MotionEvent.TOOL_TYPE_FINGER) velocity = VelocityTracker.obtain().also { it.addMovement(event) }
            beginGesture(event, actionIndex, false)
            return true
        }
        velocity?.addMovement(event)

        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount >= 2) {
            // The initial finger line remains transient, so pinch never leaves a stray mark.
            val tapStart = multiTapStartTime.takeIf { it > 0L } ?: event.eventTime
            val tapMax = max(multiTapMaxPointers, event.pointerCount)
            val tapMoved = multiTapMoved
            cancelGesture()
            multiTouch = true
            multiTapStartTime = tapStart
            multiTapMaxPointers = tapMax
            multiTapMoved = tapMoved
            val focus = focus(event)
            if (tapMax == 2) {
                multiTapStartFocusX = focus.first
                multiTapStartFocusY = focus.second
            }
            lastFocusX = focus.first
            lastFocusY = focus.second
            scaleDetector.onTouchEvent(event)
            invalidate()
            return true
        }
        if (multiTouch) {
            if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                val focus = focus(event)
                if (hypot(focus.first - multiTapStartFocusX, focus.second - multiTapStartFocusY) > touchSlop) {
                    multiTapMoved = true
                }
                if (focus.first != lastFocusX || focus.second != lastFocusY) inputPagePinned = false
                offsetX += focus.first - lastFocusX
                offsetY += focus.second - lastFocusY
                lastFocusX = focus.first
                lastFocusY = focus.second
                scaleDetector.onTouchEvent(event)
                constrainViewport()
                invalidate()
            } else {
                scaleDetector.onTouchEvent(event)
                val excluding = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) actionIndex else -1
                val focus = focus(event, excluding)
                lastFocusX = focus.first
                lastFocusY = focus.second
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val elapsed = event.eventTime - multiTapStartTime
                    val isQuickTap = !multiTapMoved && elapsed in 0L..250L
                    val tapPointers = multiTapMaxPointers
                    resetMultiTap()
                    snapZoomToBounds()
                    cancelGesture()
                    notifyViewport()
                    if (isQuickTap && !isReadOnly) {
                        if (tapPointers == 2) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onUndoRequested?.invoke()
                        } else if (tapPointers == 3) {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onRedoRequested?.invoke()
                        }
                    }
                }
            }
            return true
        }
        handleActivePointer(event)
        return true
    }

    private fun beginGesture(event: MotionEvent, index: Int, isStylus: Boolean) {
        if (continuous) {
            val fingerPan = !isStylus && !config.touchDrawing
            val target = inputPageAt(event.getX(index), event.getY(index))
            if (!fingerPan && config.tool != DrawingTool.HAND && (target == null || !activatePage(target.id))) return
            if (!fingerPan && config.tool != DrawingTool.HAND) inputPagePinned = true
        }
        pointerId = event.getPointerId(index)
        stylusActive = isStylus
        gestureConfig = config
        panStartScreenX = event.getX(index)
        panStartScreenY = event.getY(index)
        beginSegment(event, index, allowsTap = true)
    }

    private fun beginSegment(event: MotionEvent, index: Int, allowsTap: Boolean) {
        segmentAllowsTap = allowsTap
        updateTemporaryEraser(event, index)
        gestureTool = effectiveTool(event, index)
        lastFocusX = event.getX(index)
        lastFocusY = event.getY(index)
        startX = pageX(lastFocusX)
        startY = pageY(lastFocusY)
        lastInkX = startX
        lastInkY = startY
        if (gestureTool == DrawingTool.HAND || (!stylusActive && !gestureConfig.touchDrawing)) {
            mode = Mode.PAN
            fingerPanEligible = !stylusActive && event.getToolType(index) == MotionEvent.TOOL_TYPE_FINGER && event.pointerCount == 1
            if (fingerPanEligible) scheduleLongPress()
            return
        }
        val page = document ?: return
        if (!startX.isFinite() || !startY.isFinite() || startX < 0 || startY < 0 || startX > page.width || startY > page.height) {
            mode = Mode.NONE
            return
        }
        val tool = gestureTool
        when (tool) {
            DrawingTool.PEN, DrawingTool.HIGHLIGHTER -> {
                mode = Mode.INK
                holdAnchorX = lastFocusX
                holdAnchorY = lastFocusY
                holdPathLength = 0f
                heldShapeActive = false
                points.add(InkPoint(startX, startY, pressure(event, index)))
                previewStroke = StrokeElement(
                    points = points,
                    color = gestureConfig.color,
                    width = gestureConfig.width,
                    kind = if (tool == DrawingTool.HIGHLIGHTER) InkKind.HIGHLIGHTER else InkKind.PEN
                )
            }
            DrawingTool.ERASER -> {
                mode = Mode.ERASE
                eraserCursorX = lastFocusX
                eraserCursorY = lastFocusY
                eraserCursorVisible = true
                eraseAt(startX, startY)
            }
            DrawingTool.LINE, DrawingTool.ARROW, DrawingTool.RECTANGLE, DrawingTool.ELLIPSE -> {
                mode = Mode.SHAPE
                val shape = when (tool) {
                    DrawingTool.ARROW -> ShapeKind.ARROW
                    DrawingTool.RECTANGLE -> ShapeKind.RECTANGLE
                    DrawingTool.ELLIPSE -> ShapeKind.ELLIPSE
                    else -> ShapeKind.LINE
                }
                previewShape = ShapeElement(shape = shape, startX = startX, startY = startY,
                    endX = startX, endY = startY, color = gestureConfig.color, width = gestureConfig.width)
            }
            DrawingTool.SELECT, DrawingTool.LASSO -> {
                val elements = stagedElements ?: page.elements
                val element = elements.lastOrNull { ElementGeometry.hitTest(it, startX, startY, 12f / pageScale) }
                val selected = elements.filter { it.id in selection }
                val groupBounds = InkEditing.groupBounds(selected)
                val inGroup = element?.id in selection || (tool == DrawingTool.LASSO && groupBounds?.contains(startX, startY) == true)
                if (inGroup && selected.isNotEmpty()) {
                    draggedOriginals = selected
                    draggedPreviews = selected
                    mode = Mode.DRAG
                } else if (tool == DrawingTool.LASSO) {
                    select(null)
                    points.add(InkPoint(startX, startY))
                    mode = Mode.LASSO
                } else {
                    select(element?.id)
                    draggedOriginals = listOfNotNull(element)
                    draggedPreviews = draggedOriginals
                    mode = if (element == null) Mode.NONE else Mode.DRAG
                }
            }
            DrawingTool.HAND -> mode = Mode.PAN
        }
        invalidate()
    }

    private fun handleActivePointer(event: MotionEvent) {
        if (pointerId < 0) return
        val index = event.findPointerIndex(pointerId)
        if (index < 0) {
            cancelGesture()
            invalidate()
            return
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!switchToolSegment(event, index)) updateGesture(event, index)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) != pointerId) return
                val canceled = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
                var edgeDirection: PageEdgeDirection? = null
                var flingX = 0f
                var flingY = 0f
                val wasContextMenuShown = contextMenuShown
                val wasRealEraserStroke = !canceled && mode == Mode.ERASE && !isTemporaryEraserActive && gestureConfig.tool == DrawingTool.ERASER
                if (!canceled) {
                    // A release reported only on UP must not create a new pen dot or
                    // connect ink across the preceding eraser segment.
                    if (effectiveTool(event, index) == gestureTool) updateGesture(event, index)
                    if (mode == Mode.PAN && fingerPanEligible && !contextMenuShown && edgeNavigationEnabled) {
                        edgeDirection = edgePull.finish()?.takeIf {
                            if (continuous) it == PageEdgeDirection.NEXT && canAddPageAtEnd
                            else if (it == PageEdgeDirection.PREVIOUS) canNavigatePrevious else canNavigateNext || canAddPageAtEnd
                        }
                    }
                    if (continuous && mode == Mode.PAN && fingerPanMoved && !contextMenuShown && edgeDirection == null) {
                        velocity?.computeCurrentVelocity(1000, maximumFling.toFloat())
                        flingX = velocity?.getXVelocity(pointerId) ?: 0f
                        flingY = velocity?.getYVelocity(pointerId) ?: 0f
                    }
                    finishGesture()
                }
                cancelGesture()
                invalidate()
                // Clear the contact before external code can switch pages or open a dialog.
                if (!canceled && !wasContextMenuShown) performClick()
                if (wasRealEraserStroke) onEraserStrokeFinished?.invoke()
                edgeDirection?.let {
                    performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
                    if (!continuous || pageOrder.lastOrNull()?.let(::activatePage) == true) onPageEdgeGesture?.invoke(it)
                }
                if (!canceled && edgeDirection == null) startFling(flingX, flingY)
                notifyViewport()
            }
        }
    }

    private fun sideButtonHeld(event: MotionEvent, index: Int): Boolean {
        if (event.getToolType(index) != MotionEvent.TOOL_TYPE_STYLUS) return false
        val mask = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY
        val buttons = when (event.actionMasked) {
            MotionEvent.ACTION_BUTTON_PRESS -> event.buttonState or event.actionButton
            MotionEvent.ACTION_BUTTON_RELEASE -> event.buttonState and event.actionButton.inv()
            else -> event.buttonState
        }
        return buttons and mask != 0
    }

    private fun effectiveTool(event: MotionEvent, index: Int): DrawingTool =
        if (isReadOnly) DrawingTool.HAND
        else if (stylusActive && (event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER || sideButtonHeld(event, index)))
            DrawingTool.ERASER else gestureConfig.tool

    private fun setTemporaryEraser(active: Boolean) {
        if (isTemporaryEraserActive == active) return
        isTemporaryEraserActive = active
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onTemporaryEraserChanged?.invoke(active)
        invalidate()
    }

    private fun updateTemporaryEraser(event: MotionEvent, index: Int) {
        setTemporaryEraser(!isReadOnly && sideButtonHeld(event, index))
    }

    /** Returns true when this sample begins a new tool segment. Its history belongs
     * to an unknown button state, so do not draw/erase a bridge across the change. */
    private fun switchToolSegment(event: MotionEvent, index: Int): Boolean {
        if (!stylusActive) return false
        updateTemporaryEraser(event, index)
        if (effectiveTool(event, index) == gestureTool) return false
        val page = document ?: return false
        stagedElements = elementsAfterSegment(stagedElements ?: page.elements, allowSinglePoint = false)
        clearSegment()
        beginSegment(event, index, allowsTap = false)
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean = guardEditing { handleGenericMotion(event) }

    private fun handleGenericMotion(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) {
            if (handleStylusHoverOrButton(event)) return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean = guardEditing {
        if (handleStylusHoverOrButton(event)) true else super.onHoverEvent(event)
    }

    private fun handleStylusHoverOrButton(event: MotionEvent): Boolean {
        if (!isEnabled || document == null) {
            setTemporaryEraser(false)
            return false
        }
        val index = if (stylusActive) event.findPointerIndex(pointerId) else event.actionIndex
        if (index < 0 || index >= event.pointerCount || event.getToolType(index) != MotionEvent.TOOL_TYPE_STYLUS) return false
        if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            if (!stylusActive) {
                setTemporaryEraser(false)
                if (eraserCursorVisible) { eraserCursorVisible = false; invalidate() }
            }
        } else if (stylusActive) {
            switchToolSegment(event, index)
        } else {
            updateTemporaryEraser(event, index)
            val hoverTool = if (isReadOnly) DrawingTool.HAND
                else if (event.getToolType(index) == MotionEvent.TOOL_TYPE_ERASER || sideButtonHeld(event, index)) DrawingTool.ERASER
                else config.tool
            if (hoverTool == DrawingTool.ERASER) {
                eraserCursorX = event.getX(index)
                eraserCursorY = event.getY(index)
                eraserCursorVisible = true
                invalidate()
            } else if (eraserCursorVisible) {
                eraserCursorVisible = false
                invalidate()
            }
        }
        return true
    }

    private fun updateGesture(event: MotionEvent, index: Int) {
        val screenX = event.getX(index)
        val screenY = event.getY(index)
        if (!screenX.isFinite() || !screenY.isFinite()) { cancelGesture(); return }
        val x = pageX(screenX)
        val y = pageY(screenY)
        when (mode) {
            Mode.INK -> {
                val strokeKind = previewStroke?.kind
                if (strokeKind == InkKind.HIGHLIGHTER && gestureConfig.straightHighlighter && points.isNotEmpty() && x.isFinite() && y.isFinite()) {
                    val step = 15.0 * PI / 180.0
                    val dx = x - startX
                    val dy = y - startY
                    val angle = round(atan2(dy.toDouble(), dx.toDouble()) / step) * step
                    val length = hypot(dx, dy)
                    val snappedX = startX + cos(angle).toFloat() * length
                    val snappedY = startY + sin(angle).toFloat() * length
                    val p0 = points.first()
                    points.clear()
                    points.add(p0)
                    points.add(InkPoint(snappedX, snappedY, pressure(event, index)))
                } else {
                    for (history in 0 until event.historySize) {
                        appendPoint(pageX(event.getHistoricalX(index, history)),
                            pageY(event.getHistoricalY(index, history)),
                            if (stylusActive) event.getHistoricalPressure(index, history).coerceIn(0f, 1f) else 1f)
                    }
                    appendPoint(x, y, pressure(event, index))
                    if (strokeKind == InkKind.PEN && gestureConfig.holdToShape) {
                        val movedFromLast = hypot(screenX - lastFocusX, screenY - lastFocusY)
                        if (movedFromLast.isFinite()) holdPathLength += movedFromLast
                        if (hypot(screenX - holdAnchorX, screenY - holdAnchorY) > holdSlopPx) {
                            holdAnchorX = screenX
                            holdAnchorY = screenY
                            scheduleHoldToShape()
                        } else if (holdToShapeTask == null && holdPathLength >= minHoldPathPx) {
                            scheduleHoldToShape()
                        }
                    }
                }
            }
            Mode.SHAPE -> if (x.isFinite() && y.isFinite()) previewShape = previewShape?.let { InkEditing.snapped(it, x, y, gestureConfig.shapeSnap, gestureConfig.snapAngleDegrees) }
            Mode.ERASE -> {
                eraserCursorX = screenX
                eraserCursorY = screenY
                eraserCursorVisible = true
                for (history in 0 until event.historySize) {
                    eraseTo(pageX(event.getHistoricalX(index, history)),
                        pageY(event.getHistoricalY(index, history)))
                }
                eraseTo(x, y)
            }
            Mode.DRAG -> if (x.isFinite() && y.isFinite()) draggedPreviews = draggedOriginals.map { ElementGeometry.translated(it, x - startX, y - startY) }
            Mode.LASSO -> {
                for (history in 0 until event.historySize) {
                    appendPoint(pageX(event.getHistoricalX(index, history)),
                        pageY(event.getHistoricalY(index, history)), 1f)
                }
                appendPoint(x, y, 1f)
            }
            Mode.PAN -> {
                panTo(screenX, screenY)
            }
            Mode.NONE -> Unit
        }
        lastFocusX = screenX
        lastFocusY = screenY
        invalidate()
    }

    private fun panTo(screenX: Float, screenY: Float) {
        var deltaY = screenY - lastFocusY
        val deltaX = screenX - lastFocusX
        val totalX = screenX - panStartScreenX
        val totalY = screenY - panStartScreenY
        if (fingerPanEligible && !fingerPanMoved) {
            if (hypot(totalX, totalY) <= touchSlop) return
            fingerPanMoved = true
            cancelContextLongPress()
            if (continuous) select(null)
        }
        val trackEdge = fingerPanEligible && edgeNavigationEnabled &&
            abs(totalY) > abs(totalX) * 1.2f
        if (trackEdge) deltaY = edgePull.consumeReversal(deltaY) else resetEdgePull()
        val beforeY = offsetY
        val beforeX = offsetX
        offsetX += deltaX
        offsetY += deltaY
        constrainViewport()
        if (continuous && (beforeX != offsetX || beforeY != offsetY)) inputPagePinned = false
        if (trackEdge) {
            val unconsumed = deltaY - (offsetY - beforeY)
            // Normal panning consumes the delta completely and cannot arm navigation.
            if (abs(unconsumed) > 0.01f) {
                edgePull.addUnconsumed(unconsumed, !continuous && canNavigatePrevious, if (continuous) canAddPageAtEnd else canNavigateNext || canAddPageAtEnd)
            }
            publishEdgeProgress()
        }
    }

    private fun scheduleLongPress() {
        cancelContextLongPress()
        val target = if (continuous) inputPageAt(panStartScreenX, panStartScreenY) ?: return else null
        val page = if (target != null) windowDocuments[target.id] ?: return else document ?: return
        val targetScale = if (target != null) scale * target.localScale else scale
        val targetY = offsetY + (target?.top ?: 0f) * scale
        val pageX = (panStartScreenX - offsetX) / targetScale
        val pageY = (panStartScreenY - targetY) / targetScale
        if (isReadOnly || onContextMenuRequested == null || pageX !in 0f..page.width || pageY !in 0f..page.height) return
        val sequence = gestureSequence
        val pageId = page.id
        val task = Runnable {
            longPressTask = null
            guardEditing {
                val callback = onContextMenuRequested ?: return@guardEditing false
                if (sequence != gestureSequence || !isEnabled || isReadOnly ||
                    pointerId < 0 || stylusActive || multiTouch || !fingerPanEligible || fingerPanMoved || mode != Mode.PAN) return@guardEditing false
                if (continuous && !activatePage(pageId)) return@guardEditing false
                if (document?.id != pageId) return@guardEditing false
                inputPagePinned = true
                contextMenuShown = true
                mode = Mode.NONE
                resetEdgePull()
                val hit = document?.elements?.lastOrNull { ElementGeometry.hitTest(it, pageX, pageY, 12f / pageScale) }
                if (hit?.id !in selection) select(hit?.id)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                invalidate()
                callback(pageX, pageY)
                true
            }
        }
        longPressTask = task
        gestureHandler.postDelayed(task, ViewConfiguration.getLongPressTimeout().toLong())
    }

    private fun cancelContextLongPress() {
        longPressTask?.let { gestureHandler.removeCallbacks(it) }
        longPressTask = null
    }

    private fun scheduleHoldToShape() {
        cancelHoldToShape()
        if (holdPathLength < minHoldPathPx || !gestureConfig.holdToShape || heldShapeActive) return
        val sequence = gestureSequence
        val task = Runnable {
            holdToShapeTask = null
            guardEditing {
                if (sequence != gestureSequence || !isEnabled || isReadOnly || pointerId < 0 || mode != Mode.INK || !gestureConfig.holdToShape) return@guardEditing false
                val stroke = previewStroke ?: return@guardEditing false
                if (stroke.kind != InkKind.PEN) return@guardEditing false
                val recognized = ShapeRecognizer.recognize(stroke) ?: return@guardEditing false
                performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
                previewStroke = null
                previewShape = recognized
                startX = recognized.startX
                startY = recognized.startY
                mode = Mode.SHAPE
                heldShapeActive = true
                invalidate()
                true
            }
        }
        holdToShapeTask = task
        gestureHandler.postDelayed(task, holdDurationMs)
    }

    private fun cancelHoldToShape() {
        holdToShapeTask?.let { gestureHandler.removeCallbacks(it) }
        holdToShapeTask = null
    }

    private fun resetMultiTap() {
        multiTapStartTime = 0L
        multiTapMaxPointers = 0
        multiTapMoved = false
    }

    private fun clearEyedropper() {
        eyedropperPointerId = -1
        eyedropperColor = null
    }

    private fun handleEyedropperTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                eyedropperPointerId = event.getPointerId(event.actionIndex)
                updateEyedropperSample(event.getX(event.actionIndex), event.getY(event.actionIndex))
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(eyedropperPointerId)
                if (idx >= 0) updateEyedropperSample(event.getX(idx), event.getY(idx))
            }
            MotionEvent.ACTION_UP -> {
                val idx = event.findPointerIndex(eyedropperPointerId)
                if (idx >= 0) updateEyedropperSample(event.getX(idx), event.getY(idx))
                val picked = eyedropperColor
                clearEyedropper()
                invalidate()
                if (picked != null) {
                    performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
                    onColorPicked?.invoke(picked)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                clearEyedropper()
                invalidate()
            }
        }
    }

    private fun updateEyedropperSample(screenX: Float, screenY: Float) {
        if (!screenX.isFinite() || !screenY.isFinite()) return
        eyedropperScreenX = screenX
        eyedropperScreenY = screenY
        val bmp = sampleBitmap ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).also {
            sampleBitmap = it
            sampleCanvas = Canvas(it)
        }
        val sc = sampleCanvas ?: Canvas(bmp).also { sampleCanvas = it }
        val page = document ?: return
        bmp.eraseColor(page.backgroundColor)
        val saved = sc.save()
        sc.translate(-screenX, -screenY)
        if (continuous) {
            val slot = inputPageAt(screenX, screenY)
            val loaded = slot?.let { if (it.id == page.id) page else windowDocuments[it.id] }
            if (slot != null && loaded != null) {
                sc.translate(offsetX, offsetY + slot.top * scale)
                sc.scale(scale * slot.localScale, scale * slot.localScale)
                val targetAssets = windowAssets[slot.id] ?: if (slot.id == page.id) assets else emptyMap()
                PageRenderer.draw(sc, loaded, targetAssets)
            }
        } else {
            sc.translate(offsetX, offsetY)
            sc.scale(scale, scale)
            PageRenderer.draw(sc, page, assets)
        }
        sc.restoreToCount(saved)
        eyedropperColor = bmp.getPixel(0, 0) or 0xFF000000.toInt()
        invalidate()
    }

    private fun resetEdgePull() {
        edgePull.reset()
        publishEdgeProgress()
    }

    private fun publishEdgeProgress() {
        val progress = edgePull.progress
        if (progress == publishedEdgeProgress) return
        if (progress?.armed == true && publishedEdgeProgress?.armed != true) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        publishedEdgeProgress = progress
        onPageEdgeProgress?.invoke(progress)
    }

    private fun eraseTo(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        val distance = hypot(x - lastInkX, y - lastInkY)
        val steps = ceil(distance / max(6f, gestureConfig.width)).toInt().coerceIn(1, 512)
        for (step in 1..steps) {
            val t = step.toFloat() / steps
            eraseAt(lastInkX + (x - lastInkX) * t, lastInkY + (y - lastInkY) * t)
        }
        lastInkX = x
        lastInkY = y
    }

    private fun appendPoint(x: Float, y: Float, pressure: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        if (continuous && mode == Mode.INK && document?.let { x !in 0f..it.width || y !in 0f..it.height } == true) return
        val last = points.lastOrNull()
        if (last == null || abs(last.x - x) + abs(last.y - y) > 0.2f) {
            points.add(InkPoint(x, y, if (pressure.isFinite()) pressure.coerceIn(0f, 1f) else 1f))
        }
    }

    private fun eraseAt(x: Float, y: Float) {
        val page = document ?: return
        val tolerance = max(12f, gestureConfig.width * 2f)
        stagedElements = InkEditing.erased(stagedElements ?: page.elements, x, y, tolerance, gestureConfig.eraserMode, gestureConfig.eraserFilter)
    }

    private fun finishGesture() {
        val page = document ?: return
        if (mode == Mode.LASSO) selectMany(InkEditing.lassoSelection(stagedElements ?: page.elements, points))
        val elements = elementsAfterSegment(stagedElements ?: page.elements, segmentAllowsTap)
        if (elements != page.elements) commit(page.copy(elements = elements, revision = page.revision + 1))
    }

    private fun elementsAfterSegment(base: List<PageElement>, allowSinglePoint: Boolean): List<PageElement> =
        when (mode) {
            Mode.INK -> {
                val stroke = previewStroke
                if (stroke == null || (!allowSinglePoint && points.size < 2)) base
                else base + stroke.copy(points = points.toList())
            }
            Mode.SHAPE -> {
                val shape = previewShape
                if (shape == null || hypot(shape.endX - shape.startX, shape.endY - shape.startY) < 1f) base
                else base + shape
            }
            Mode.ERASE -> base
            Mode.DRAG -> {
                if (draggedPreviews == draggedOriginals) base
                else draggedPreviews.associateBy { it.id }.let { moved -> base.map { moved[it.id] ?: it } }
            }
            else -> base
        }

    private fun commit(updated: PageDocument) {
        if (isReadOnly) return
        if (continuous) windowDocuments = windowDocuments + (updated.id to updated)
        document = updated
        onDocumentChanged?.invoke(updated)
    }

    fun deleteSelection() {
        if (!isEnabled || isReadOnly || selection.isEmpty()) return
        val selected = selection.toSet()
        val page = document ?: return
        cancelGesture()
        select(null)
        commit(page.copy(elements = page.elements.filterNot { it.id in selected }, revision = page.revision + 1))
    }

    fun scaleSelection(factor: Float) {
        if (!isEnabled || isReadOnly || !factor.isFinite() || factor <= 0f) return
        val page = document ?: return
        val elements = selectedElements
        if (elements.isEmpty()) return
        cancelGesture()
        replaceSelection(InkEditing.scaled(elements, factor, page.width, page.height))
    }

    private fun select(id: String?) {
        selectMany(if (id == null) emptySet() else setOf(id))
    }

    private fun selectMany(ids: Set<String>) {
        if (selection == ids) return
        selection = LinkedHashSet(ids)
        onSelectionChanged?.invoke(selectionId)
        onSelectionIdsChanged?.invoke(selection.toSet())
        invalidate()
    }

    fun selectElements(ids: Set<String>) {
        if (isReadOnly) return
        cancelGesture()
        val existing = document?.elements?.mapTo(hashSetOf()) { it.id }.orEmpty()
        selectMany(ids.filterTo(linkedSetOf()) { it in existing })
    }

    fun copySelection() {
        if (!isEnabled || isReadOnly) return
        val page = document ?: return
        val selected = selectedElements
        val (dx, dy) = InkEditing.copyOffset(selected, page.width, page.height)
        val copies = selected.map { InkEditing.copied(it, dx, dy) }
        if (copies.isEmpty()) return
        cancelGesture()
        commit(page.copy(elements = page.elements + copies, revision = page.revision + 1))
        selectMany(copies.mapTo(linkedSetOf()) { it.id })
    }

    fun recolorSelection(color: Int) = replaceSelection(selectedElements.map { InkEditing.recolored(it, color) })

    fun rotateSelection(degrees: Float = 90f) {
        if (!degrees.isFinite()) return
        replaceSelection(selectedElements.map { if (it is ImageElement) it.copy(rotationDegrees = ((it.rotationDegrees + degrees) % 360f + 360f) % 360f) else it })
    }

    /** Crop coordinates are normalized to the original asset, so crops can be reset to 0,0,1,1. */
    fun cropSelectedImage(left: Float, top: Float, right: Float, bottom: Float) {
        if (!listOf(left, top, right, bottom).all { it.isFinite() } || left < 0f || top < 0f || right > 1f || bottom > 1f || right - left < .009999f || bottom - top < .009999f) return
        val image = selectedElements.singleOrNull() as? ImageElement ?: return
        val width = image.width * (right - left) / (image.cropRight - image.cropLeft)
        val height = image.height * (bottom - top) / (image.cropBottom - image.cropTop)
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f || width > 100_000f || height > 100_000f) return
        replaceSelection(listOf(image.copy(x = image.x + (image.width - width) / 2f, y = image.y + (image.height - height) / 2f,
            width = width, height = height, cropLeft = left, cropTop = top, cropRight = right, cropBottom = bottom)))
    }

    fun updateSelectedText(text: String, size: Float? = null, color: Int? = null) {
        val original = selectedElements.singleOrNull() as? TextElement ?: return
        if (text.isBlank() || (size != null && !size.isFinite())) return
        val nextSize = size?.let { if (it == original.size) it else it.coerceIn(8f, 200f) } ?: original.size
        replaceSelection(listOf(original.copy(text = text.take(10_000), size = nextSize, color = color ?: original.color)))
    }

    private fun replaceSelection(replacements: List<PageElement>) {
        if (!isEnabled || isReadOnly || replacements.isEmpty()) return
        val page = document ?: return
        val byId = replacements.associateBy { it.id }
        val elements = page.elements.map { byId[it.id] ?: it }
        if (elements == page.elements) return
        cancelGesture()
        commit(page.copy(elements = elements, revision = page.revision + 1))
    }

    private fun snapZoomToBounds() {
        val clamped = zoom.coerceIn(1f, 6f)
        if (clamped == zoom) return
        val logicalX = (lastFocusX - offsetX) / scale
        val logicalY = (lastFocusY - offsetY) / scale
        zoom = clamped
        offsetX = lastFocusX - logicalX * scale
        offsetY = lastFocusY - logicalY * scale
        constrainViewport()
        onZoomChanged?.invoke(zoom)
        invalidate()
    }

    private fun cancelGesture() {
        stopFling()
        velocity?.recycle()
        velocity = null
        cancelContextLongPress()
        cancelHoldToShape()
        resetEdgePull()
        resetMultiTap()
        snapZoomToBounds()
        gestureSequence++
        pointerId = -1
        stylusActive = false
        multiTouch = false
        fingerPanEligible = false
        fingerPanMoved = false
        contextMenuShown = false
        stagedElements = null
        clearSegment()
        setTemporaryEraser(false)
    }

    private fun clearSegment() {
        cancelHoldToShape()
        heldShapeActive = false
        eraserCursorVisible = false
        mode = Mode.NONE
        points.clear()
        previewStroke = null
        previewShape = null
        draggedOriginals = emptyList()
        draggedPreviews = emptyList()
        dragFrameBase = null; dragFrameInput = null; dragFrameElements = null
    }

    override fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        super.setEnabled(enabled)
        if (!enabled) {
            cancelGesture()
            invalidate()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            cancelGesture()
            invalidate()
        }
    }

    private fun constrainViewport() {
        val page = document ?: return
        val margin = 24f * resources.displayMetrics.density
        val pageWidth = (if (continuous) PageStripLayout.WIDTH else page.width) * scale
        val pageHeight = (if (continuous) strip.height else page.height) * scale
        offsetX = if (pageWidth <= width - margin * 2) (width - pageWidth) / 2f
            else offsetX.coerceIn(width - pageWidth - margin, margin)
        offsetY = if (pageHeight <= height - margin * 2) 16f * resources.displayMetrics.density
            else offsetY.coerceIn(height - pageHeight - margin, margin)
        notifyViewport()
    }

    private fun stopFling() { if (!scroller.isFinished) scroller.abortAnimation() }

    private fun startFling(x: Float, y: Float) {
        if (!continuous || !isEnabled || max(abs(x), abs(y)) < minimumFling) return
        val margin = 24f * resources.displayMetrics.density
        val minX = minOf(offsetX, width - PageStripLayout.WIDTH * scale - margin).toInt()
        val maxX = maxOf(offsetX, margin).toInt()
        val minY = minOf(offsetY, height - strip.height * scale - margin).toInt()
        val maxY = maxOf(offsetY, margin).toInt()
        scroller.fling(offsetX.toInt(), offsetY.toInt(), x.toInt(), y.toInt(), minX, maxX, minY, maxY)
        postInvalidateOnAnimation()
    }

    override fun computeScroll() {
        super.computeScroll()
        if (!continuous || !isEnabled) { stopFling(); return }
        if (scroller.computeScrollOffset()) {
            offsetX = scroller.currX.toFloat()
            offsetY = scroller.currY.toFloat()
            constrainViewport()
            postInvalidateOnAnimation()
        }
    }

    private fun pressure(event: MotionEvent, index: Int): Float =
        if (stylusActive) event.getPressure(index).let { if (it.isFinite()) it.coerceIn(0f, 1f) else 1f } else 1f

    private fun focus(event: MotionEvent, excluding: Int = -1): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        var count = 0
        for (index in 0 until event.pointerCount) {
            if (index == excluding) continue
            x += event.getX(index)
            y += event.getY(index)
            count++
        }
        return if (count == 0) lastFocusX to lastFocusY else x / count to y / count
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        cancelGesture()
        clearEyedropper()
        sampleBitmap?.recycle()
        sampleBitmap = null
        sampleCanvas = null
        stopFling()
        frameCache.clear()
        liveStrokeRaster.clear()
        gestureHandler.removeCallbacks(viewportRunnable)
        super.onDetachedFromWindow()
    }
}

