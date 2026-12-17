package com.stormvr.app.vrroom

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface

/**
 * Câmera traseira pela Camera2, SEM ARCore — para as mãos funcionarem em celulares sem ARCore (ou quando ele falha).
 * Entrega ao [HandTracker] os mesmos quadros YUV que o ARCore entregaria; a orientação da cabeça vem do giroscópio
 * (via [VrRenderer.copyEyeToScene]), então as mãos acompanham o olhar mas sem posição 6DoF.
 */
class CameraFeed(
    private val ctx: Context,
    private val st: VrState,
    private val renderer: VrRenderer,
    private val tracker: () -> HandTracker?
) {
    @Volatile var status = "parada"
        private set
    @Volatile var running = false
        private set

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sensorOri = 90
    private var fx = 0f; private var fy = 0f; private var cx = 0f; private var cy = 0f

    @SuppressLint("MissingPermission")   // quem chama já conferiu a permissão de CÂMERA
    fun start() {
        if (running) return
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = try {
            cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: cm.cameraIdList.firstOrNull()
        } catch (e: Exception) { null }
        if (id == null) { status = "nenhuma câmera"; return }
        val ch = cm.getCameraCharacteristics(id)
        sensorOri = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        renderer.sensorOrientation = sensorOri
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
        // perto de 640x480, de preferência 4:3 (o campo de visão inteiro do sensor)
        val size = sizes.minByOrNull { s ->
            val a = Math.abs(s.width.toLong() * s.height - 640L * 480L)
            val asp = if (Math.abs(s.width * 3 - s.height * 4) <= s.width / 50) 0L else 200_000L
            a + asp
        } ?: Size(640, 480)
        computeIntrinsics(ch, size)

        val t = HandlerThread("StormVR-CameraFeed").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
        reader = r
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val tr = tracker()
                if (tr != null && tr.ready && st.handsOn) {
                    val rot = rotation()
                    tr.submit { j ->
                        j.copyFrom(img)
                        renderer.copyEyeToScene(j.pose)
                        j.fx = fx; j.fy = fy; j.cx = cx; j.cy = cy
                        j.rot = rot
                        j.tsNs = img.timestamp
                        j.submitNs = System.nanoTime()
                    }
                }
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }, h)
        running = true
        status = "abrindo ${size.width}x${size.height}"
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (!running) { d.close(); return }
                    device = d
                    createSession(d, r.surface, ch, h)
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null; status = "desconectada (outro app usando a câmera?)" }
                override fun onError(d: CameraDevice, error: Int) { d.close(); device = null; status = "erro $error ao abrir" }
            }, h)
        } catch (e: Exception) {
            status = "falhou: ${e.javaClass.simpleName}"
            stop()
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(d: CameraDevice, surface: Surface, ch: CameraCharacteristics, h: Handler) {
        try {
            d.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (!running) { s.close(); return }
                    session = s
                    try {
                        val rb = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        rb.addTarget(surface)
                        // mãos a 20-60 cm: foco contínuo; fps alto (menos borrão e menos atraso)
                        rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                        val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        val best = ranges?.filter { it.upper <= 60 }?.maxWithOrNull(compareBy<Range<Int>>({ it.upper }, { it.lower }))
                        if (best != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best)
                        s.setRepeatingRequest(rb.build(), null, h)
                        status = "rodando (sem ARCore)"
                    } catch (e: Exception) { status = "falhou: ${e.javaClass.simpleName}" }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) { status = "configuração recusada" }
            }, h)
        } catch (e: Exception) { status = "falhou: ${e.javaClass.simpleName}" }
    }

    /** Intrínsecos em pixels da imagem entregue: calibração da lente (Android 9+) ou, se não houver, distância focal / tamanho do sensor. */
    private fun computeIntrinsics(ch: CameraCharacteristics, size: Size) {
        val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val aw = active?.width()?.toFloat() ?: size.width.toFloat()
        val ah = active?.height()?.toFloat() ?: size.height.toFloat()
        // a imagem de saída é o centro do sensor recortado para o aspecto dela e reduzido
        val scale = Math.max(size.width / aw, size.height / ah)
        val offX = (aw * scale - size.width) / 2f
        val offY = (ah * scale - size.height) / 2f
        val cal = ch.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        if (cal != null && cal.size >= 4 && cal[0] > 1f) {
            fx = cal[0] * scale; fy = cal[1] * scale
            cx = cal[2] * scale - offX; cy = cal[3] * scale - offY
            return
        }
        val f = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val phys = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        fx = if (f != null && phys != null && phys.width > 0f) f / phys.width * aw * scale
             else size.width * 0.8f                                  // ~64° de campo horizontal: típico de câmera de celular
        fy = fx
        cx = size.width / 2f; cy = size.height / 2f
    }

    private fun rotation(): Int {
        val rotDeg = when (st.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return ((sensorOri - rotDeg) % 360 + 360) % 360
    }

    fun stop() {
        running = false
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        thread?.quitSafely()
        thread = null; handler = null
        if (!status.startsWith("falhou") && !status.startsWith("erro")) status = "parada"
    }
}
