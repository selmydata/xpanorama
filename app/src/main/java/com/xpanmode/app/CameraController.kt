package com.xpanorama.cam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.util.IdentityHashMap
import java.util.concurrent.Executor
import kotlin.math.min

class CameraController(
    private val ctx: Context,
    private val repo: LensRepository,
    private val cb: Callback
) {
    interface Callback {
        fun onReady(info: OpenInfo)
        fun onError(msg: String)
        fun onShot(shot: ShotResult)
    }

    class OpenInfo(
        val lens: LensInfo, val preview: Size, val direct: Boolean, val sensorOrientation: Int,
        val evMin: Int, val evMax: Int, val evStep: Float, val maxZoom: Float, val raw: Boolean
    )

    class ShotMeta(
        val exposureNs: Long, val iso: Int, val aperture: Float, val focalMm: Float,
        val eq35: Float, val zoom: Float, val rotation: Int
    )

    class ShotResult(val jpeg: File, val dng: File?, val meta: ShotMeta)

    private data class OpenRequest(
        val requestId: Int,
        val lens: LensInfo,
        val texture: SurfaceTexture,
        val previewSize: Size,
        val raw: Boolean,
        val attempt: Int
    )

    private class Pending(
        val rawWanted: Boolean,
        val zoom: Float,
        val rotation: Int,
        val generation: Int
    ) {
        var jpeg: File? = null
        var result: TotalCaptureResult? = null
        var raw: Image? = null
        var timeout: Runnable? = null
    }



    private val thread = HandlerThread("xpan-camera").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executor { handler.post(it) }

    @Volatile private var gen = 0
    private var requestId = 0
    private var openingCount = 0
    private var closingCount = 0
    @Volatile private var released = false
    private var pendingOpen: OpenRequest? = null
    private val closeCompletions = IdentityHashMap<CameraDevice, Runnable>()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var chars: CameraCharacteristics? = null
    private var lens: LensInfo? = null
    private var physicalId: String? = null
    private var wantRaw = false
    private var previewBuilder: CaptureRequest.Builder? = null
    private var ev = 0
    private var zoom = 1f
    private var afRegions: Array<MeteringRectangle>? = null
    private var busy = false
    private var pending: Pending? = null
    private var texture: SurfaceTexture? = null
    private var previewSize = Size(1280, 720)

    companion object {
        private const val CAPTURE_TIMEOUT_MS = 12_000L
    }

    fun open(l: LensInfo, st: SurfaceTexture, preview: Size, raw: Boolean) {
        handler.post {
            if (released) return@post
            requestId++
            pendingOpen = OpenRequest(
                requestId, l, st, preview, raw && l.rawSize != null && l.standalone,
                if (l.standalone) 0 else 1
            )
            closeCurrent()
            startPendingOpenIfReady()
        }
    }

    fun close() {
        handler.post {
            requestId++
            pendingOpen = null
            closeCurrent()
            lens = null
            texture = null
            chars = null
            physicalId = null
            wantRaw = false
            maybeStopThread()
        }
    }

    fun release() {
        handler.post {
            if (released) return@post
            released = true
            requestId++
            pendingOpen = null
            closeCurrent()
            lens = null
            texture = null
            chars = null
            physicalId = null
            wantRaw = false
            maybeStopThread()
        }
    }

    private fun closeCurrent() {
        gen++
        busy = false
        pending?.let { discardPending(it) }
        pending = null

        try { session?.close() } catch (_: Exception) {}
        session = null
        previewBuilder = null

        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        try { rawReader?.close() } catch (_: Exception) {}
        rawReader = null

        val oldDevice = device
        val oldSurface = previewSurface
        device = null
        previewSurface = null

        if (oldDevice == null) {
            try { oldSurface?.release() } catch (_: Exception) {}
            startPendingOpenIfReady()
            maybeStopThread()
            return
        }

        closeDetachedDevice(oldDevice, Runnable {
            try { oldSurface?.release() } catch (_: Exception) {}
        })
    }

    private fun closeDetachedDevice(d: CameraDevice, after: Runnable? = null) {
        if (closeCompletions.containsKey(d)) return
        closingCount++
        var completed = false
        lateinit var timeout: Runnable
        val completion = Runnable {
            if (completed) return@Runnable
            completed = true
            closeCompletions.remove(d)
            handler.removeCallbacks(timeout)
            closingCount = (closingCount - 1).coerceAtLeast(0)
            after?.run()
            startPendingOpenIfReady()
            maybeStopThread()
        }
        timeout = Runnable { completion.run() }
        closeCompletions[d] = completion
        handler.postDelayed(timeout, 1500L)
        try {
            d.close()
        } catch (_: Exception) {
            completion.run()
        }
    }

    private fun startPendingOpenIfReady() {
        if (released || openingCount > 0 || closingCount > 0) return
        val request = pendingOpen ?: return
        if (request.requestId != requestId) {
            pendingOpen = null
            return
        }
        pendingOpen = null
        lens = request.lens
        texture = request.texture
        previewSize = request.previewSize
        chars = repo.chars[request.lens.id]
        wantRaw = request.raw
        ev = 0
        afRegions = null
        zoom = zoom.coerceAtLeast(1f)
        attemptOpen(gen, request.attempt)
    }

    private fun maybeStopThread() {
        if (released && openingCount == 0 && closingCount == 0 && closeCompletions.isEmpty()) {
            thread.quitSafely()
        }
    }

    private fun fail(msg: String) {
        main.post { if (!released) cb.onError(msg) }
    }

    @SuppressLint("MissingPermission")
    private fun attemptOpen(g: Int, attempt: Int) {
        val l = lens ?: return
        if (released || g != gen) return
        val camId: String
        val phys: String?
        val parent = l.parentId
        if (attempt == 0) {
            camId = l.id
            phys = null
        } else if (parent != null) {
            camId = parent
            phys = l.id
        } else {
            fail("Could not open lens ${l.id}")
            return
        }

        physicalId = phys
        openingCount++
        var openingResolved = false
        var openingFailed = false
        fun resolveOpening() {
            if (!openingResolved) {
                openingResolved = true
                openingCount = (openingCount - 1).coerceAtLeast(0)
            }
        }

        try {
            repo.manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    resolveOpening()
                    if (openingFailed || g != gen || released) {
                        closeDetachedDevice(d)
                        return
                    }
                    device = d
                    createSession(g, d, attempt)
                }

                override fun onDisconnected(d: CameraDevice) {
                    resolveOpening()
                    openingFailed = true
                    if (device === d) device = null
                    closeDetachedDevice(d, Runnable {
                        if (g == gen && !released) {
                            closeCurrent()
                            fail("Camera ${l.id} disconnected")
                        }
                    })
                }

                override fun onClosed(d: CameraDevice) {
                    closeCompletions[d]?.run()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    resolveOpening()
                    openingFailed = true
                    if (device === d) device = null
                    if (g != gen || released) {
                        closeDetachedDevice(d)
                        return
                    }
                    if (attempt == 0 && l.parentId != null) {
                        closeDetachedDevice(d, Runnable {
                            if (g == gen && pendingOpen == null && !released) reopen(1, false)
                        })
                    } else {
                        closeDetachedDevice(d, Runnable {
                            if (g == gen && !released) {
                                closeCurrent()
                                fail("Could not open camera ${l.id} (error ${error})")
                            }
                        })
                    }
                }
            }, handler)
        } catch (e: Exception) {
            resolveOpening()
            if (g == gen && !released && attempt == 0 && l.parentId != null) {
                attemptOpen(g, 1)
            } else if (g == gen && !released) {
                fail("Could not open camera ${l.id}: ${e.message}")
            }
            startPendingOpenIfReady()
            maybeStopThread()
        }
    }



    private fun outCfg(s: Surface): OutputConfiguration {
        val c = OutputConfiguration(s)
        physicalId?.let { c.setPhysicalCameraId(it) }
        return c
    }

    private fun createSession(g: Int, d: CameraDevice, attempt: Int) {
        val l = lens ?: return
        val st = texture ?: return
        try {
            st.setDefaultBufferSize(previewSize.width, previewSize.height)
            val ps = Surface(st)
            previewSurface = ps
            val jr = ImageReader.newInstance(l.jpegSize.width, l.jpegSize.height, ImageFormat.JPEG, 2)
            jr.setOnImageAvailableListener({ r -> onJpeg(r) }, handler)
            jpegReader = jr
            val outs = ArrayList<OutputConfiguration>()
            outs.add(outCfg(ps))
            outs.add(outCfg(jr.surface))
            val rs = l.rawSize
            if (wantRaw && rs != null) {
                val rr = ImageReader.newInstance(rs.width, rs.height, ImageFormat.RAW_SENSOR, 2)
                rr.setOnImageAvailableListener({ r -> onRaw(r) }, handler)
                rawReader = rr
                outs.add(outCfg(rr.surface))
            }
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (g != gen || released) {
                            s.close()
                            return
                        }
                        session = s
                        startPreview()
                        val inf = info()
                        main.post { if (g == gen && !released) cb.onReady(inf) }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        s.close()
                        if (g != gen || released) return
                        if (wantRaw) reopen(attempt, false)
                        else if (attempt == 0 && l.parentId != null) reopen(1, false)
                        else {
                            fail("Could not create a camera session for lens ${l.id}")
                            closeCurrent()
                        }
                    }
                })
            d.createCaptureSession(cfg)
        } catch (e: Exception) {
            if (g != gen || released) return
            if (wantRaw) reopen(attempt, false)
            else if (attempt == 0 && l.parentId != null) reopen(1, false)
            else {
                fail("Camera session error: ${e.message}")
                closeCurrent()
            }
        }
    }

    private fun reopen(attempt: Int, raw: Boolean) {
        val l = lens ?: return
        val st = texture ?: return
        if (released) return
        pendingOpen = OpenRequest(requestId, l, st, previewSize, raw, attempt)
        closeCurrent()
        startPendingOpenIfReady()
    }



    private fun info(): OpenInfo {
        val c = chars!!
        val l = lens!!
        val evr = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        val maxZoom = (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtLeast(1f)
        return OpenInfo(
            l, previewSize, physicalId == null,
            c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            evr?.lower ?: 0, evr?.upper ?: 0, step?.toFloat() ?: 0f, maxZoom, wantRaw
        )
    }

    private fun activeArray(): Rect = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

    private fun crop(z: Float): Rect {
        val a = activeArray()
        val w = (a.width() / z).toInt()
        val h = (a.height() / z).toInt()
        val l = a.centerX() - w / 2
        val t = a.centerY() - h / 2
        return Rect(l, t, l + w, t + h)
    }

    private fun applyCommon(b: CaptureRequest.Builder) {
        val c = chars ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        val afm = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        if (afm.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        else if (afm.contains(CameraMetadata.CONTROL_AF_MODE_AUTO))
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
        afRegions?.let {
            b.set(CaptureRequest.CONTROL_AF_REGIONS, it)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, it)
        }
    }

    private fun startPreview() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyCommon(b)
            b.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom))
            previewBuilder = b
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            fail("Preview error: ${e.message}")
        }
    }

    private fun updatePreview() {
        val b = previewBuilder ?: return
        val s = session ?: return
        try {
            applyCommon(b)
            b.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom))
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (_: Exception) {}
    }

    fun setEv(index: Int) {
        handler.post { ev = index; updatePreview() }
    }

    fun setZoom(z: Float) {
        handler.post {
            val maxZoom = (chars?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceAtLeast(1f)
            zoom = z.coerceIn(1f, maxZoom)
            updatePreview()
        }
    }

    fun focusAt(nx: Float, ny: Float, bandFrac: Float, rot180: Boolean) {
        handler.post {
            val d = device ?: return@post
            val s = session ?: return@post
            val ps = previewSurface ?: return@post
            val a = activeArray()
            val cr = crop(zoom)
            var bx = nx
            var by = 0.5f + (ny - 0.5f) * bandFrac
            if (rot180) { bx = 1f - bx; by = 1f - by }
            val cx = cr.left + bx * cr.width()
            val cy = cr.top + by * cr.height()
            val half = (min(a.width(), a.height()) * 0.06f).toInt()
            val l = (cx - half).toInt().coerceIn(a.left, a.right - 3)
            val t = (cy - half).toInt().coerceIn(a.top, a.bottom - 3)
            val r = (cx + half).toInt().coerceIn(l + 1, a.right - 1)
            val bt = (cy + half).toInt().coerceIn(t + 1, a.bottom - 1)
            afRegions = arrayOf(MeteringRectangle(Rect(l, t, r, bt), 800))
            try {
                val tb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                tb.addTarget(ps)
                applyCommon(tb)
                tb.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom))
                tb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(tb.build(), null, handler)
                updatePreview()
            } catch (_: Exception) {}
        }
    }

    fun capture(rotation: Int) {
        handler.post {
            val d = device
            val s = session
            val ps = previewSurface
            val c = chars
            if (released || busy) return@post
            if (d == null || s == null || ps == null || c == null) {
                fail("Camera is not ready")
                return@post
            }

            busy = true
            val g = gen
            val p = Pending(wantRaw, zoom, rotation, g)
            pending = p
            p.timeout = Runnable {
                if (pending === p && p.generation == gen) {
                    failCapture(p, "Camera capture timed out; restarting the camera", restartCamera = true)
                }
            }
            handler.postDelayed(p.timeout!!, CAPTURE_TIMEOUT_MS)

            val afm = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            val hasAf = afm.any { it != CameraMetadata.CONTROL_AF_MODE_OFF }
            var fired = false
            val t0 = SystemClock.elapsedRealtime()
            val fire = Runnable {
                if (!fired && pending === p && g == gen) {
                    fired = true
                    doCapture(p)
                }
            }
            val waitCb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
                ) {
                    if (pending !== p || g != gen) return
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val afOk = !hasAf || af == null ||
                        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                    val aeOk = ae == null ||
                        ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                        ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                    if (afOk && aeOk && SystemClock.elapsedRealtime() - t0 > 250) fire.run()
                }
            }
            try {
                val tb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                tb.addTarget(ps)
                applyCommon(tb)
                tb.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom))
                if (hasAf) tb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                tb.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
                s.capture(tb.build(), waitCb, handler)
                previewBuilder?.let { s.setRepeatingRequest(it.build(), waitCb, handler) }
                handler.postDelayed(fire, 1400)
            } catch (e: Exception) {
                failCapture(p, "Capture preparation failed: ${e.message}")
            }
        }
    }

    private fun doCapture(p: Pending) {
        if (pending !== p || p.generation != gen) return
        val d = device
        val s = session
        val jr = jpegReader
        val c = chars
        if (d == null || s == null || jr == null || c == null) {
            failCapture(p, "Camera is no longer ready; capture cancelled", restartCamera = true)
            return
        }
        if (p.rawWanted && rawReader == null) {
            failCapture(p, "RAW output is unavailable; capture cancelled", restartCamera = true)
            return
        }
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(jr.surface)
            if (p.rawWanted) rawReader?.let { b.addTarget(it.surface) }
            applyCommon(b)

            b.set(CaptureRequest.SCALER_CROP_REGION, activeArray())
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, 0)

            fun hq(key: CameraCharacteristics.Key<IntArray>, req: CaptureRequest.Key<Int>, mode: Int) {
                if (c.get(key)?.contains(mode) == true) b.set(req, mode)
            }
            hq(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            hq(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            hq(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES,
                CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)

            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
                ) {
                    if (pending !== p || p.generation != gen) return
                    p.result = result
                    tryFinish(p)
                    resumePreview()
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession, request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    if (pending !== p || p.generation != gen) return
                    failCapture(p, "Camera capture failed", restartCamera = true)
                }
            }, handler)
        } catch (e: Exception) {
            failCapture(p, "Capture failed: ${e.message}")
        }
    }

    private fun cancelPendingTimeout(p: Pending) {
        p.timeout?.let { handler.removeCallbacks(it) }
        p.timeout = null
    }

    private fun discardPending(p: Pending) {
        cancelPendingTimeout(p)
        try { p.raw?.close() } catch (_: Exception) {}
        p.raw = null
        try { p.jpeg?.delete() } catch (_: Exception) {}
        p.jpeg = null
    }

    private fun failCapture(p: Pending, message: String, restartCamera: Boolean = false) {
        if (pending !== p) return
        discardPending(p)
        pending = null
        busy = false
        fail(message)
        if (restartCamera) {
            val attempt = if (physicalId == null) 0 else 1
            reopen(attempt, wantRaw)
        } else {
            resumePreview()
        }
    }



    private fun resumePreview() {
        val d = device ?: return
        val s = session ?: return
        val ps = previewSurface ?: return
        try {
            val tb = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            tb.addTarget(ps)
            applyCommon(tb)
            tb.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom))
            tb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            tb.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
            s.capture(tb.build(), null, handler)
            updatePreview()
        } catch (_: Exception) {}
    }

    private fun onJpeg(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return
        val p = pending
        if (r !== jpegReader || p == null || p.generation != gen) {
            img.close()
            return
        }
        try {
            val buf = img.planes[0].buffer
            val f = File(ctx.cacheDir, "shot_${System.nanoTime()}.jpg")
            FileOutputStream(f).use { out ->
                val ch = out.channel
                while (buf.hasRemaining()) ch.write(buf)
            }
            p.jpeg = f
        } catch (e: Exception) {
            failCapture(p, "Could not read JPEG image: ${e.message}", restartCamera = true)
            return
        } finally {
            img.close()
        }
        tryFinish(p)
    }

    private fun onRaw(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Exception) { null } ?: return
        val p = pending
        if (r !== rawReader || p == null || !p.rawWanted || p.generation != gen) {
            img.close()
            return
        }
        if (p.raw != null) {
            img.close()
            return
        }
        p.raw = img
        tryFinish(p)
    }

    private fun exifInt(rot: Int) = when (rot) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }

    private fun tryFinish(p: Pending) {
        if (pending !== p || p.generation != gen) return
        val res = p.result ?: return
        val jf = p.jpeg ?: return
        if (p.rawWanted && p.raw == null) return

        cancelPendingTimeout(p)
        pending = null
        var dng: File? = null
        if (p.rawWanted) {
            var dc: DngCreator? = null
            var rawFile: File? = null
            try {
                rawFile = File(ctx.cacheDir, "shot_${System.nanoTime()}.dng")
                dc = DngCreator(chars ?: throw IllegalStateException("Camera metadata unavailable"), res)
                dc.setOrientation(exifInt(p.rotation))
                FileOutputStream(rawFile).use { out -> dc.writeImage(out, p.raw!!) }
                dng = rawFile
            } catch (_: Exception) {
                rawFile?.delete()
                dng = null
            } finally {
                try { dc?.close() } catch (_: Exception) {}
                try { p.raw?.close() } catch (_: Exception) {}
                p.raw = null
            }
        }

        busy = false
        val l = lens ?: run {
            jf.delete()
            dng?.delete()
            return
        }
        val direct = physicalId == null
        val meta = ShotMeta(
            exposureNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            aperture = (if (direct) res.get(CaptureResult.LENS_APERTURE) else null) ?: l.aperture,
            focalMm = (if (direct) res.get(CaptureResult.LENS_FOCAL_LENGTH) else null) ?: l.focalMm,
            eq35 = l.eq35, zoom = p.zoom, rotation = p.rotation
        )
        val shot = ShotResult(jf, dng, meta)
        main.post { if (!released) cb.onShot(shot) else { jf.delete(); dng?.delete() } }
    }


}
