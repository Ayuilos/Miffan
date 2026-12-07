package me.ayuilos.miffan.ui.pages.extensions.workspace.screen

import androidx.compose.runtime.Stable
import androidx.compose.runtime.snapshotFlow
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import me.ayuilos.miffan.data.repository.RemoteSurfaceTarget
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The remote picture and its gestures. [width]/[height] are the picture's pixels, which are also
 * the input coordinates: either [bitmap] (VNC, RDP) or [video] (a Sunshine stream decoded into a
 * Surface) supplies the picture.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun RemoteScreenCanvas(
    width: Int,
    height: Int,
    bitmap: Bitmap?,
    video: RemoteSurfaceTarget?,
    frameVersion: State<Long>,
    cursor: State<RemoteCursor>,
    trackpad: Boolean,
    macOS: Boolean,
    vm: RemoteScreenVM,
    modifier: Modifier = Modifier,
    zoomControls: Boolean = true,
    /** The spot an action awaiting approval would act on; drawn at the picture's zoom and pan. */
    marker: RemoteScreenMarker? = null,
    /** Touches only call [onBlockedTap] (one per tap) instead of reaching the computer. */
    blocked: Boolean = false,
    onBlockedTap: () -> Unit = {},
    /**
     * Pixels at the bottom of the view hidden under the keyboard; the picture can be moved above them.
     * Read where it is used, so the keyboard's animation does not recompose the page around it.
     */
    coveredBottom: () -> Float = { 0f },
    /** Set when the page draws the zoom buttons itself (full screen puts them beside the picture). */
    zoom: RemoteScreenZoom? = null,
    /** Where the picture lies on the computer's screen, when it says (a window shown with its menus). */
    area: me.rerere.workspace.screen.RemoteFrameArea? = null,
) {
    var macExpanded by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val image = remember(bitmap) { bitmap?.asImageBitmap() }
    val scope = rememberCoroutineScope()
    // Remembered so a new picture size starts at the view's size instead of drawing one frame
    // unscaled in the corner; switching modes keeps the same gestures, zoom and pan.
    val viewSize = remember { mutableStateOf(Size.Zero) }
    // Kept when the picture changes size (a window's menu opening grows it): the zoom stays, and the
    // pointer stays on the same spot of the computer's screen instead of jumping onto another menu item.
    val input = remember(vm) {
        ScreenGestures(context, width, height, vm, scope).apply { resize(viewSize.value) }
    }
    val framed = remember { mutableStateOf(Triple(width, height, area)) }
    if (framed.value != Triple(width, height, area)) {
        val (oldWidth, oldHeight, oldArea) = framed.value
        input.reframe(width, height) { point -> reframedPoint(point, oldWidth, oldHeight, oldArea, width, height, area) }
        framed.value = Triple(width, height, area)
    }
    val covered by rememberUpdatedState(coveredBottom)
    LaunchedEffect(input) { snapshotFlow { covered() }.collect { input.cover(it) } }
    if (zoom != null) LaunchedEffect(input, zoom) {
        zoom.zoomIn = { input.zoomStep(zoomIn = true) }
        zoom.zoomOut = { input.zoomStep(zoomIn = false) }
        snapshotFlow { input.zoomed }.collect { zoom.canZoomOut = it }
    }
    DisposableEffect(input, trackpad) {
        input.trackpad = trackpad
        onDispose { input.cancel() }
    }
    // A stream draws the real pointer into the video, a network round trip after the finger
    // moves; a faint ring at the predicted spot bridges that gap and fades once the finger rests.
    val predicted = remember(input) { Animatable(0f) }
    LaunchedEffect(input, input.lastMoved) {
        if (video == null || !trackpad || input.lastMoved == 0L) return@LaunchedEffect
        predicted.snapTo(1f)
        delay(ScreenGestures.PREDICTED_POINTER_HOLD_MS)
        predicted.animateTo(0f, tween(ScreenGestures.PREDICTED_POINTER_FADE_MS))
    }
    val markerStyle = RemoteScreenMarkerStyle(MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onTertiary, rememberTextMeasurer())
    var blockedDown by remember { mutableStateOf<Offset?>(null) }
    val slop = remember(context) { ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(input, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) input.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); input.cancel() }
    }
    Box(modifier) {
    // The video sits under the gesture canvas, which stays transparent where there is no bitmap.
    // One view per stream: a new picture size goes to the same Surface (the decoder starts over at the
    // size's keyframe), where a new view would miss that keyframe and wait for another.
    if (video != null) key(video) { RemoteVideoSurface(video, width, height, input, vm.videoFrames) }
    Canvas(Modifier.fillMaxSize().onSizeChanged { viewSize.value = Size(it.width.toFloat(), it.height.toFloat()); input.resize(viewSize.value) }
        // Touching the picture folds the desktop shortcuts away, without taking the touch.
        .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); macExpanded = false } }
        .pointerInteropFilter { event ->
            if (!blocked) return@pointerInteropFilter input.event(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> blockedDown = Offset(event.x, event.y)
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> blockedDown = null
                MotionEvent.ACTION_UP -> {
                    val down = blockedDown
                    if (down != null && hypot(event.x - down.x, event.y - down.y) < slop) onBlockedTap()
                    blockedDown = null
                }
            }
            true
        }) {
        // The VM mutates the same Bitmap. Reading this State here invalidates drawing each frame
        // without recomposing the page or allocating another framebuffer.
        frameVersion.value
        val topLeft = input.topLeft
        val scale = input.scale
        if (image != null) {
            vm.framesDrawn.incrementAndGet()
            drawImage(image, dstOffset = IntOffset(topLeft.x.roundToInt(), topLeft.y.roundToInt()),
                dstSize = IntSize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt())),
                filterQuality = FilterQuality.Medium)
        }
        if (marker != null) drawApprovalMarker(input.toViewport(Offset(marker.x * width, marker.y * height)), marker, markerStyle)
        if (trackpad && video != null && predicted.value > 0f) drawPredictedPointer(input.toViewport(input.pointer), predicted.value)
        if (trackpad) {
            val tip = input.toViewport(input.pointer)
            when (val shape = cursor.value) {
                RemoteCursor.Unknown -> drawArrowCursor(tip)
                RemoteCursor.Hidden -> Unit
                is RemoteCursor.Shape -> {
                    // One cursor pixel per dp on a normal screen, two on Retina.
                    val unit = 1.dp.toPx() / shape.scale
                    drawImage(
                        shape.bitmap.asImageBitmap(),
                        dstOffset = IntOffset((tip.x - shape.hotspotX * unit).roundToInt(), (tip.y - shape.hotspotY * unit).roundToInt()),
                        dstSize = IntSize((shape.bitmap.width * unit).roundToInt().coerceAtLeast(1), (shape.bitmap.height * unit).roundToInt().coerceAtLeast(1)),
                        filterQuality = FilterQuality.Medium,
                    )
                }
            }
        }
    }
    // Pinching is the computer's own zoom, so enlarging the picture on the phone has buttons.
    if (zoomControls) RemoteScreenControls(
        canZoomOut = input.zoomed,
        onZoomIn = { input.zoomStep(zoomIn = true) },
        onZoomOut = { input.zoomStep(zoomIn = false) },
        onMacShortcut = if (macOS) vm::macShortcut else null,
        macExpanded = macExpanded,
        onMacExpandedChange = { macExpanded = it },
        modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)
            .padding(bottom = with(LocalDensity.current) { coveredBottom().toDp() }),
    )
    }
}

/** The picture's zoom, for buttons the page places itself; filled in by [RemoteScreenCanvas]. */
@Stable
internal class RemoteScreenZoom {
    var zoomIn: () -> Unit by mutableStateOf({})
    var zoomOut: () -> Unit by mutableStateOf({})
    var canZoomOut: Boolean by mutableStateOf(false)
}

/**
 * Shows a decoded stream at the gestures' zoom and pan. The decoder writes [width]×[height] frames
 * into the TextureView's buffer; a transform maps that buffer onto the same rectangle a bitmap
 * would occupy, so panning and zooming never resize the view or restart the decoder.
 */
@Composable
private fun RemoteVideoSurface(target: RemoteSurfaceTarget, width: Int, height: Int, input: ScreenGestures, frames: RemoteVideoFrames) {
    val placement = remember { VideoPlacement() }
    // The view outlives size changes; its callbacks read the size now.
    val size by rememberUpdatedState(width to height)
    val shownTexture = remember { mutableStateOf<SurfaceTexture?>(null) }
    LaunchedEffect(width, height) { shownTexture.value?.setDefaultBufferSize(width, height) }
    AndroidView(
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
                        st.setDefaultBufferSize(size.first, size.second)
                        shownTexture.value = st
                        surface = Surface(st).also(target::setSurface)
                        // The buffer at thumbnail size, without the zoom's transform.
                        val view = this@apply
                        frames.reader = { if (view.isAvailable) frames.read(view, size.first, size.second) else null }
                    }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) = Unit
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        // The last chance to read what it shows, for a page that keeps it.
                        frames.keepFrom(this@apply, size.first, size.second)
                        shownTexture.value = null
                        // Detach the decoder before the buffer goes away; the stream itself keeps running.
                        frames.reader = null
                        target.setSurface(null)
                        surface?.release()
                        surface = null
                        return true
                    }
                    private var keptAt = 0L
                    // Now and then keep a copy for pages that remember the screen: by the time the page
                    // goes, this view's buffer may already be gone. Pages that do not, read nothing.
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                        if (!frames.keep) return
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - keptAt < FRAME_KEEP_MILLIS) return
                        keptAt = now
                        frames.keepFrom(this@apply, size.first, size.second)
                    }
                }
                addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> placement.apply(view as TextureView) }
            }
        },
        // Reading the gestures' zoom and pan here re-runs this block whenever either changes.
        update = { view -> placement.set(width * input.scale, height * input.scale, input.topLeft); placement.apply(view) },
        modifier = Modifier.fillMaxSize(),
    )
}

/**
 * Where [point] of an [oldWidth]×[oldHeight] picture is on the new [newWidth]×[newHeight] one: through
 * the computer's screen when both pictures say where they lie on it ([oldArea], [newArea]), so it stays
 * on the same spot as a window's menu widens the picture or moves its corner; else at the same
 * fraction of the picture.
 */
internal fun reframedPoint(point: Offset, oldWidth: Int, oldHeight: Int, oldArea: me.rerere.workspace.screen.RemoteFrameArea?,
    newWidth: Int, newHeight: Int, newArea: me.rerere.workspace.screen.RemoteFrameArea?): Offset {
    if (oldWidth <= 0 || oldHeight <= 0) return Offset(newWidth / 2f, newHeight / 2f)
    val fx = point.x / oldWidth
    val fy = point.y / oldHeight
    if (oldArea == null || newArea == null) return Offset(fx * newWidth, fy * newHeight)
    val screenX = oldArea.x + fx * oldArea.width
    val screenY = oldArea.y + fy * oldArea.height
    return Offset(((screenX - newArea.x) / newArea.width * newWidth).toFloat(), ((screenY - newArea.y) / newArea.height * newHeight).toFloat())
}

private const val FRAME_KEEP_MILLIS = 3_000L

/** Where the video should appear in view pixels; kept so a later layout pass can apply it too. */
private class VideoPlacement {
    private val matrix = Matrix()
    private var shownWidth = 0f
    private var shownHeight = 0f
    private var topLeft = Offset.Zero
    private var appliedView: java.lang.ref.WeakReference<TextureView>? = null
    private var appliedViewWidth = 0
    private var appliedViewHeight = 0
    private var appliedWidth = 0f
    private var appliedHeight = 0f
    private var appliedTopLeft = Offset.Unspecified

    fun set(width: Float, height: Float, topLeft: Offset) {
        shownWidth = width
        shownHeight = height
        this.topLeft = topLeft
    }

    /** A TextureView stretches its buffer over the whole view; this scales it back to the picture's rectangle. */
    fun apply(view: TextureView) {
        if (view.width == 0 || view.height == 0 || shownWidth <= 0f || shownHeight <= 0f) return
        // The same placement again (the page recomposed, nothing moved) costs the view a transform pass.
        if (appliedView?.get() === view && view.width == appliedViewWidth && view.height == appliedViewHeight && shownWidth == appliedWidth &&
            shownHeight == appliedHeight && topLeft == appliedTopLeft) return
        appliedView = java.lang.ref.WeakReference(view)
        appliedViewWidth = view.width; appliedViewHeight = view.height
        appliedWidth = shownWidth; appliedHeight = shownHeight; appliedTopLeft = topLeft
        matrix.setScale(shownWidth / view.width, shownHeight / view.height)
        matrix.postTranslate(topLeft.x, topLeft.y)
        view.setTransform(matrix)
    }
}

/** Where the touchpad will put the pointer, ahead of the video: a ring that reads on light and dark desktops. */
private fun DrawScope.drawPredictedPointer(center: Offset, alpha: Float) {
    val radius = 7.dp.toPx()
    drawCircle(Color.Black.copy(alpha = 0.3f * alpha), radius, center, style = Stroke(width = 4.dp.toPx()))
    drawCircle(Color.White.copy(alpha = 0.9f * alpha), radius, center, style = Stroke(width = 2.dp.toPx()))
}

/**
 * A desktop arrow pointer whose tip is the click point, at a fixed on-screen size regardless of
 * zoom: black with a white outline, like the macOS cursor.
 */
private fun DrawScope.drawArrowCursor(tip: Offset) {
    val unit = 1.2.dp.toPx()
    val arrow = Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(tip.x, tip.y + 17 * unit)
        lineTo(tip.x + 4 * unit, tip.y + 13 * unit)
        lineTo(tip.x + 7 * unit, tip.y + 20 * unit)
        lineTo(tip.x + 9.5f * unit, tip.y + 19 * unit)
        lineTo(tip.x + 6.5f * unit, tip.y + 12 * unit)
        lineTo(tip.x + 12 * unit, tip.y + 12 * unit)
        close()
    }
    drawPath(arrow, Color.Black.copy(alpha = 0.25f), style = Stroke(width = 4 * unit, join = StrokeJoin.Round))
    drawPath(arrow, Color.White, style = Stroke(width = 2.5f * unit, join = StrokeJoin.Round))
    drawPath(arrow, Color.Black)
}

/**
 * Android's tap timing for one finger; [MultiTouchClassifier] decides what two or more fingers
 * mean. One owner always releases drags.
 */
private class ScreenGestures(
    context: Context,
    width: Int,
    height: Int,
    private val vm: RemoteScreenVM,
    private val scope: CoroutineScope,
) {
    /** The picture's size in server pixels; see [reframe]. */
    private var width by mutableIntStateOf(width)
    private var height by mutableIntStateOf(height)

    /**
     * The picture is now [newWidth]×[newHeight]; [place] says where a point of the old picture is on the
     * new one. The pointer goes there (the computer's own pointer has not moved), zoom stays.
     */
    fun reframe(newWidth: Int, newHeight: Int, place: (Offset) -> Offset) {
        val moved = place(pointer)
        width = newWidth
        height = newHeight
        pointer = clampPoint(moved)
        clampPan()
    }

    /** Set by the page's mode switch; moving the pointer by finger instead of touching where it should go. */
    var trackpad = false
    private var fling: Job? = null
    private var viewport by mutableStateOf(Size.Zero)
    private var zoom by mutableFloatStateOf(1f)
    private var pan by mutableStateOf(Offset.Zero)
    var pointer by mutableStateOf(Offset(width / 2f, height / 2f))
        private set
    /** Uptime of the last touchpad movement; 0 until the finger first moves the pointer. */
    var lastMoved by mutableLongStateOf(0L)
        private set
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density = context.resources.displayMetrics.density
    private var down = Offset.Zero
    private var last = Offset.Zero
    private var longPressed = false
    private var doublePressed = false
    private var dragging = false
    private var moved = false
    private var multi = false
    /** The first finger had already moved when the others landed, so this is not a two-finger tap. */
    private var movedBeforeMulti = false
    private var multiCenter = Offset.Zero
    private var classifier: MultiTouchClassifier? = null

    val scale: Float get() = if (viewport == Size.Zero) 1f else min(viewport.width / width, viewport.height / height) * zoom
    val topLeft: Offset get() = Offset((viewport.width - width * scale) / 2f, (viewport.height - height * scale) / 2f) + pan
    val zoomed: Boolean get() = zoom > 1f
    fun toViewport(point: Offset): Offset = topLeft + point * scale
    private fun toBitmap(point: Offset): Offset = (point - topLeft) / scale
    private fun inside(point: Offset): Boolean = point.x in 0f..width.toFloat() && point.y in 0f..height.toFloat()
    private fun clampPoint(point: Offset) = Offset(point.x.coerceIn(0f, (width - 1).toFloat()), point.y.coerceIn(0f, (height - 1).toFloat()))
    /** Height at the bottom of the view hidden under the keyboard. */
    private var covered = 0f
    private val visibleHeight: Float get() = (viewport.height - covered).coerceAtLeast(1f)
    /** Whether part of the picture is out of sight, so a one-finger drag in direct mode moves it. */
    private val pannable: Boolean get() = zoom > 1f || height * scale > visibleHeight + 0.5f
    private fun clampPan() {
        val x = max(0f, (width * scale - viewport.width) / 2f)
        // Vertically the picture stays within the part of the view the keyboard leaves visible.
        val shown = height * scale
        val centered = (viewport.height - shown) / 2f
        val y = if (shown <= visibleHeight) (visibleHeight - shown) / 2f - centered
        else pan.y.coerceIn(visibleHeight - shown - centered, -centered)
        pan = Offset(pan.x.coerceIn(-x, x), y)
    }
    fun resize(size: Size) { viewport = size; clampPan() }
    /** The keyboard came or went: keep the spot last pointed at in the visible part. */
    fun cover(pixels: Float) {
        if (pixels == covered) return
        covered = pixels
        if (pixels > 0f) pan = Offset(pan.x, pan.y + visibleHeight / 2f - toViewport(pointer).y)
        clampPan()
    }
    private fun click(button: RemoteMouseButton, count: Int = 1, at: Offset = last) {
        val point = if (trackpad) pointer else toBitmap(at)
        if (!trackpad && inside(point)) pointer = point
        if (trackpad || inside(point)) vm.click(point.x, point.y, button, count)
    }
    private fun move(point: Offset) {
        pointer = clampPoint(point)
        vm.movePointer(pointer.x, pointer.y)
    }
    /** Moves the touchpad pointer by a finger movement, faster for quick swipes like a trackpad. */
    private fun movePointerBy(delta: Offset) {
        val speed = delta.getDistance() / max(1f, density)
        val acceleration = (1f + speed / 24f).coerceAtMost(3f)
        move(pointer + delta / scale * acceleration)
        lastMoved = SystemClock.uptimeMillis()
        followPointer()
    }
    private fun followPointer() {
        val point = toViewport(pointer)
        val margin = min(32f * density, min(viewport.width, viewport.height) / 4f)
        pan += Offset(
            when { point.x < margin -> margin - point.x; point.x > viewport.width - margin -> viewport.width - margin - point.x; else -> 0f },
            when { point.y < margin -> margin - point.y; point.y > visibleHeight - margin -> visibleHeight - margin - point.y; else -> 0f },
        )
        clampPan()
    }
    private fun zoomBy(factor: Float, anchor: Offset) {
        val pixel = toBitmap(anchor)
        zoom = (zoom * factor).coerceIn(1f, MAX_VIEW_ZOOM)
        pan += anchor - toViewport(pixel)
        clampPan()
        if (trackpad) followPointer()
    }
    /** The zoom buttons: around the pointer on a touchpad, around the middle of the view otherwise. */
    fun zoomStep(zoomIn: Boolean) {
        val anchor = if (trackpad) toViewport(pointer) else Offset(viewport.width / 2f, viewport.height / 2f)
        zoomBy(if (zoomIn) VIEW_ZOOM_STEP else 1f / VIEW_ZOOM_STEP, anchor)
    }
    fun release() {
        if (dragging) vm.press(RemoteMouseButton.LEFT, false)
        dragging = false
    }

    /** Momentum after a two-finger scroll, like a trackpad: keep scrolling and slow down. */
    private fun startFling(velocityX: Float, velocityY: Float) {
        fling?.cancel()
        fling = scope.launch {
            val step = MultiTouchClassifier.SCROLL_STEP_DP * density
            var vx = velocityX
            var vy = velocityY
            var wheelX = 0f
            var wheelY = 0f
            while (hypot(vx, vy) > FLING_STOP_DP_PER_MS * density) {
                delay(FLING_FRAME_MS)
                // Fingers moving up scroll content down, with the live scroll's sign and gain.
                val gain = MultiTouchClassifier.acceleration(hypot(vx, vy), density)
                wheelX -= vx * FLING_FRAME_MS * gain
                wheelY -= vy * FLING_FRAME_MS * gain
                val vertical = (wheelY / step).toInt().coerceIn(-MAX_FLING_NOTCHES, MAX_FLING_NOTCHES)
                val horizontal = (wheelX / step).toInt().coerceIn(-MAX_FLING_NOTCHES, MAX_FLING_NOTCHES)
                if (vertical != 0) vm.scroll(vertical)
                if (horizontal != 0) vm.scroll(horizontal, horizontal = true)
                wheelX -= horizontal * step
                wheelY -= vertical * step
                vx *= FLING_DECAY
                vy *= FLING_DECAY
            }
        }
    }

    fun cancel() {
        fling?.cancel()
        release()
        classifier = null
        val time = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(time, time, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        detector.onTouchEvent(event)
        event.recycle()
    }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!multi) click(RemoteMouseButton.LEFT, at = Offset(e.x, e.y))
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { doublePressed = true; return true }
        override fun onDoubleTapEvent(e: MotionEvent): Boolean = true
        override fun onLongPress(e: MotionEvent) { if (!multi && !doublePressed) longPressed = true }
    })

    private fun perform(actions: List<MultiTouchAction>) = actions.forEach { action ->
        when (action) {
            is MultiTouchAction.Scroll -> {
                if (action.vertical != 0) vm.scroll(action.vertical)
                if (action.horizontal != 0) vm.scroll(action.horizontal, horizontal = true)
            }
            // The keyboard shortcut apps use for zoom: Command on a Mac, Ctrl elsewhere.
            is MultiTouchAction.Zoom -> vm.key(if (action.zoomIn) KEY_EQUAL else KEY_MINUS, setOf(RemoteModifier.COMMAND))
            MultiTouchAction.RightClick -> if (!movedBeforeMulti) click(RemoteMouseButton.RIGHT, at = multiCenter)
            is MultiTouchAction.Fling -> startFling(action.velocityX, action.velocityY)
        }
    }

    fun event(e: MotionEvent): Boolean {
        val point = Offset(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Touching the glass stops momentum, as on a trackpad.
                fling?.cancel()
                vm.takeControl()
                release()
                down = point
                last = point
                longPressed = false
                doublePressed = false
                moved = false
                multi = false
                classifier = null
                detector.onTouchEvent(e)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                release()
                if (!multi) {
                    val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                    detector.onTouchEvent(cancel)
                    cancel.recycle()
                    multi = true
                    movedBeforeMulti = moved
                    multiCenter = center(e)
                    classifier = MultiTouchClassifier(slop, density)
                    // Scroll and right-click act where the fingers are, unless a pointer is shown.
                    if (trackpad) vm.movePointer(pointer.x, pointer.y)
                    else {
                        val target = toBitmap(multiCenter)
                        if (inside(target)) vm.movePointer(target.x, target.y)
                    }
                }
                classifier?.pointersDown(xs(e), ys(e), e.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                if (multi) {
                    classifier?.let { perform(it.move(xs(e), ys(e), e.eventTime)) }
                } else {
                    val delta = point - last
                    if ((point - down).getDistance() > slop) moved = true
                    if (moved && (longPressed && !trackpad && inside(toBitmap(down)) || doublePressed && trackpad)) {
                        if (!dragging) {
                            if (!trackpad) move(toBitmap(down))
                            vm.press(RemoteMouseButton.LEFT, true)
                            dragging = true
                        }
                    }
                    if (moved) {
                        if (trackpad) movePointerBy(delta)
                        else if (dragging) move(toBitmap(point))
                        else if (!longPressed && pannable) { pan += delta; clampPan() }
                    }
                    detector.onTouchEvent(e)
                }
                last = point
            }
            MotionEvent.ACTION_POINTER_UP -> Unit // The classifier rebases on the next move; wait for all fingers.
            MotionEvent.ACTION_UP -> {
                if (multi) {
                    classifier?.let { perform(it.end(e.eventTime)) }
                    classifier = null
                    release()
                } else {
                    when {
                        dragging -> release()
                        doublePressed -> if (!moved) click(RemoteMouseButton.LEFT, count = 2, at = point)
                        longPressed -> if (!moved) click(RemoteMouseButton.RIGHT, at = point)
                    }
                    detector.onTouchEvent(e)
                }
            }
            MotionEvent.ACTION_CANCEL -> { release(); classifier = null; detector.onTouchEvent(e) }
        }
        return true
    }

    private fun center(e: MotionEvent): Offset = Offset(xs(e).average().toFloat(), ys(e).average().toFloat())
    private fun xs(e: MotionEvent) = FloatArray(e.pointerCount) { e.getX(it) }
    private fun ys(e: MotionEvent) = FloatArray(e.pointerCount) { e.getY(it) }

    companion object {
        const val MAX_VIEW_ZOOM = 5f
        const val PREDICTED_POINTER_HOLD_MS = 250L
        const val PREDICTED_POINTER_FADE_MS = 300
        const val FLING_FRAME_MS = 16L
        /** Per-frame velocity kept: a quick flick glides for well over a second, like a trackpad. */
        const val FLING_DECAY = 0.975f
        const val FLING_STOP_DP_PER_MS = 0.01f
        /** Keeps one frame from flooding the connection with wheel events. */
        const val MAX_FLING_NOTCHES = 40
        const val VIEW_ZOOM_STEP = 1.5f
        const val KEY_EQUAL = 0x003D
        const val KEY_MINUS = 0x002D
    }
}
