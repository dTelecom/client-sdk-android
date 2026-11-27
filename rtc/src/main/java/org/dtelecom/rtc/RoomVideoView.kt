package org.dtelecom.rtc

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.RendererCommon
import livekit.org.webrtc.SurfaceViewRenderer
import livekit.org.webrtc.VideoTrack

/** A native room tile. Compose applications can mount it in AndroidView and call clear on disposal. */
class RoomVideoView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private var surface: SurfaceViewRenderer? = null
    private var room: Room? = null
    private var publicationId: String? = null
    private var track: VideoTrack? = null
    private var rendered: VideoTrack? = null
    private var egl: EglBase.Context? = null
    private var mirror = false
    private var fill = false
    private val bounds = Rect()
    private val preDraw = ViewTreeObserver.OnPreDrawListener { updateViewport(); true }

    fun bind(room: Room, publication: RoomPublication, local: Boolean = false, mirror: Boolean = false, fill: Boolean = false) {
        val id = publication.id.takeUnless { local }
        if (this.room !== room || publicationId != id) unregisterViewport()
        this.room = room
        publicationId = id
        show(publication.videoTrack.takeUnless { publication.muted }, room.eglContext, mirror, fill)
    }

    internal fun preview(track: VideoTrack, group: EglBase.Context, mirror: Boolean, fill: Boolean) {
        unregisterViewport()
        room = null
        publicationId = null
        show(track, group, mirror, fill)
    }

    private fun show(value: VideoTrack?, group: EglBase.Context?, mirror: Boolean, fill: Boolean) {
        this.track = value
        this.egl = group
        this.mirror = mirror
        this.fill = fill
        if (isAttachedToWindow) { attachRenderer(); updateViewport() }
    }

    private fun attachRenderer() {
        val target = track?.takeUnless { it.isDisposed }
        if (rendered !== target) {
            detachTrack()
            if (target == null) surface?.clearImage()
        }
        if (target == null || egl == null) return
        val renderer = surface ?: SurfaceViewRenderer(context).also {
            it.init(egl, null)
            it.setEnableHardwareScaler(true)
            addView(it, LayoutParams(-1, -1))
            surface = it
        }
        renderer.setMirror(mirror)
        renderer.setScalingType(if (fill) RendererCommon.ScalingType.SCALE_ASPECT_FILL else RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        if (rendered !== target) { target.addSink(renderer); rendered = target }
    }

    private fun updateViewport() {
        val id = publicationId ?: return
        var ancestor: View? = this
        while (ancestor != null && ancestor.alpha > 0f) ancestor = ancestor.parent as? View
        val visible = isAttachedToWindow && windowVisibility == VISIBLE && isShown && ancestor == null && getGlobalVisibleRect(bounds)
        room?.viewports?.update(id, this, if (visible) width else 0, if (visible) height else 0)
    }

    private fun unregisterViewport() {
        publicationId?.let { room?.viewports?.remove(it, this) }
    }

    private fun detachTrack() {
        val previous = rendered
        rendered = null
        if (previous != null && !previous.isDisposed) surface?.let { previous.removeSink(it) }
    }

    private fun releaseRenderer() {
        detachTrack()
        surface?.let { removeView(it); it.release() }
        surface = null
    }

    fun clear() {
        unregisterViewport()
        room = null
        publicationId = null
        track = null
        egl = null
        releaseRenderer()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(preDraw)
        attachRenderer()
        updateViewport()
    }

    override fun onDetachedFromWindow() {
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(preDraw)
        unregisterViewport()
        releaseRenderer()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) { super.onWindowVisibilityChanged(visibility); updateViewport() }
}

internal data class ViewSize(val width: Int, val height: Int)

internal class RoomViewports(private val apply: (String, ViewSize) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val mounted = mutableMapOf<String, MutableMap<RoomVideoView, ViewSize>>()
    private val sent = mutableMapOf<String, ViewSize>()
    private val dirty = mutableSetOf<String>()
    private var scheduled = false

    fun update(id: String, view: RoomVideoView, width: Int, height: Int) {
        val views = mounted.getOrPut(id) { mutableMapOf() }
        val size = ViewSize(width, height)
        if (views.put(view, size) != size) schedule(id)
    }

    fun remove(id: String, view: RoomVideoView) {
        val views = mounted[id] ?: return
        if (views.remove(view) == null) return
        if (views.isEmpty()) mounted.remove(id)
        schedule(id)
    }

    private fun schedule(id: String) {
        dirty.add(id)
        if (scheduled) return
        scheduled = true
        main.postDelayed(flush, 100)
    }

    private val flush = Runnable {
        scheduled = false
        val ids = dirty.toList()
        dirty.clear()
        for (id in ids) {
            val sizes = mounted[id]?.values.orEmpty()
            val desired = ViewSize(sizes.maxOfOrNull { it.width } ?: 0, sizes.maxOfOrNull { it.height } ?: 0)
            if (sent.put(id, desired) != desired) apply(id, desired)
            if (sizes.isEmpty()) sent.remove(id)
        }
    }

    fun reset() {
        main.removeCallbacks(flush)
        scheduled = false
        dirty.clear()
        mounted.clear()
        sent.clear()
    }
}
