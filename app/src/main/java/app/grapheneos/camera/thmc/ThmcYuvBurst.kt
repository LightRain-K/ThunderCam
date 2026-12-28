package app.grapheneos.camera.thmc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.Camera
import app.grapheneos.camera.CamConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Настоящий бурст: N кадров подряд одним запросом Camera2 в YUV_420_888.
 *
 * Почему не JPEG-серия: JPEG-кадры снимаются последовательно через
 * `takePicture` — между ними AE/AF успевают перестроиться, а JPEG-артефакты
 * у каждого кадра свои. Складывать их — склеивать разные фотографии.
 * Здесь один запрос, захваченный серией (captureBurst), с зафиксированными
 * AE/AF/AWB: кадры отличаются только шумом и микробдрееьююём руки — именно
 * то, что нужно стеку (шум гасится √N, микродрожь убирает равнение).
 *
 * Конверсия YUV->Bitmap: плоскости собираются в NV12-Mat и красятся OpenCV
 * (COLOR_YUV2RGB_NV12). Планарный вариант (pixelStride==1) собирается вручную
 * в тот же NV12. Порядок UV на Samsung — NV12; если байты окажутся NV21,
 * картинка уйдёт в красно-синий сдвиг — это видно сразу на тесте, фикс -
 * поменять порядок при сборке.
 *
 * Владение: возвращает новые Bitmap рабочего размера (sensor-space, как
 * декодированные JPEG в обычной серии). При любой проблеме — null,
 * вызыватель идёт старым путём. CameraX отвязывается на время сессии
 * и привязывается обратно в finally (HAL один на всех).
 */
object ThmcYuvBurst {
    private const val TAG = "ThmcYuv"

    data class Frames(
        val bmps: MutableList<Bitmap>,
        val timesNs: MutableList<Long>,
    )

    /** Камера по умолчанию — текущая CameraX (её id через совпадение фокусного). */
    private fun pickCameraId(context: Context, camera: Camera): String? {
        val manager = context.applicationContext
            .getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
        val ci = try {
            androidx.camera.camera2.interop.Camera2CameraInfo.from(camera.cameraInfo)
        } catch (_: Throwable) { null }
        val focals = toFloatArr(try {
            ci?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        } catch (_: Throwable) { null })
        val facing = try {
            ci?.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
        } catch (_: Throwable) { null }
        for (id in manager.cameraIdList) {
            try {
                val ch = manager.getCameraCharacteristics(id)
                val f = ch.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != null && f != facing) continue
                val fl = toFloatArr(ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS))
                if (focals.isEmpty()) return id
                val cur = focals[0]
                if (fl.any { abs(it - cur) < 0.05f }) return id
            } catch (_: Throwable) {}
        }
        return null
    }

    /** Размер YUV ближе всего к капу (по площади), пропорции — сенсорные. */
    fun pickYuvSize(context: Context, cameraId: String, capSide: Int): Pair<Int, Int>? {
        return try {
            val manager = context.applicationContext
                .getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
            val ch = manager.getCameraCharacteristics(cameraId)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return null
            // Аспект должен совпадать с сенсорным 4:3: иначе ближайший к капу
            // размер оказывается 16:9 (2336x1080), и стек идёт не в той геометрии.
            val all = sizes.filter { it.width >= 320 && it.height >= 240 }
            val ar = all.filter {
                val r = max(it.width, it.height).toFloat() / min(it.width, it.height).toFloat()
                r in 1.28f..1.38f
            }
            val cands = if (ar.isNotEmpty()) ar else all
            cands.sortedWith(
                compareBy<android.util.Size>(
                    { abs(max(it.width, it.height) - capSide) },
                    { -(it.width * it.height) }
                )
            ).firstOrNull()?.let { it.width to it.height }
        } catch (_: Throwable) { null }
    }

    /**
     * Снять [count] одинаковых YUV-кадров. Только с фона.
     * null = не получилось (вызыватель идёт в JPEG-серию).
     */
    fun capture(
        context: Context,
        camConfig: CamConfig,
        camera: Camera,
        count: Int,
        capSide: Int,
        cancelled: AtomicBoolean,
    ): Frames? {
        val cameraId = pickCameraId(context, camera) ?: run {
            Log.w(TAG, "no camera id")
            return null
        }
        val size = pickYuvSize(context, cameraId, capSide) ?: run {
            Log.w(TAG, "no yuv size")
            return null
        }
        val (w, h) = size
        Log.i(TAG, "yuv burst id=$cameraId size=${w}x$h n=$count")
        // unbindAll требует main-поток (CameraX Preconditions) — с фона падает.
        val unbLatch = CountDownLatch(1)
        var unbErr: Throwable? = null
        try {
            Handler(android.os.Looper.getMainLooper()).post {
                try { camConfig.cameraProvider?.unbindAll() } catch (t: Throwable) { unbErr = t }
                unbLatch.countDown()
            }
            if (!unbLatch.await(4, TimeUnit.SECONDS) || unbErr != null) {
                Log.w(TAG, "unbind failed", unbErr)
                return null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "unbind failed", t)
            return null
        }
        val manager = context.applicationContext
            .getSystemService(Context.CAMERA_SERVICE) as CameraManager
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var reader: ImageReader? = null
        var camThread: HandlerThread? = null
        val result = try {
            camThread = HandlerThread("ThmcYuv").apply { start() }
            val bg = Handler(camThread.looper)
            val openLatch = CountDownLatch(1)
            var openErr: Exception? = null
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    openLatch.countDown()
                }

                override fun onDisconnected(d: CameraDevice) {
                    try { d.close() } catch (_: Throwable) {}
                    openLatch.countDown()
                }

                override fun onError(d: CameraDevice, error: Int) {
                    try { d.close() } catch (_: Throwable) {}
                    openErr = Exception("open $error")
                    openLatch.countDown()
                }
            }, bg)
            if (!openLatch.await(6, TimeUnit.SECONDS) || device == null) {
                throw openErr ?: Exception("open timeout")
            }
            val dev = device!!

            reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, count + 2)
            val images = LinkedBlockingQueue<Image>(count + 2)
            val imgTimes = LinkedBlockingQueue<Long>(count + 2)
            reader.setOnImageAvailableListener({ r ->
                try {
                    val img = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    if (!images.offer(img)) try { img.close() } catch (_: Throwable) {}
                    else imgTimes.offer(SystemClock.elapsedRealtimeNanos())
                } catch (_: Throwable) {}
            }, bg)

            val sessLatch = CountDownLatch(1)
            var sessErr: Exception? = null
            var sess: CameraCaptureSession? = null
            dev.createCaptureSession(
                listOf(reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        sess = s
                        sessLatch.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        sessErr = Exception("session")
                        sessLatch.countDown()
                    }
                },
                bg
            )
            if (!sessLatch.await(6, TimeUnit.SECONDS) || sess == null) {
                throw sessErr ?: Exception("session timeout")
            }
            session = sess!!

            // AF/AE/AWB сходятся на первом кадре, затем фиксируются.
            val meter = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }.build()
            val mLatch = CountDownLatch(1)
            var meterExpNs = 0L
            var meterIso = 0
            session.capture(meter, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult,
                ) {
                    try {
                        meterExpNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                        meterIso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                    } catch (_: Throwable) {}
                    mLatch.countDown()
                }
            }, bg)
            mLatch.await(1800, TimeUnit.MILLISECONDS)
            try { images.poll(300, TimeUnit.MILLISECONDS)?.close() } catch (_: Throwable) {}
            imgTimes.poll(50, TimeUnit.MILLISECONDS)

            // Ручная экспозиция под цель 240мс: сток на S25U ночью даёт
            // 0.12с @ ISO3200 одним кадром + HAL-фьюжн нескольких; у нас
            // замер AE (39мс@5715) сохраняет ту же яркость метра, но тени
            // остаются на ~1EV темнее стока. ISO капим на 3200 (меньше шума),
            // недобор добрасываем временем (до 400мс).
            var manualExpNs = 0L
            var manualIso = 0
            if (meterExpNs > 0L && meterIso > 0) {
                val targetNs = 240_000_000L
                val needIso = meterIso.toDouble() * meterExpNs.toDouble() / targetNs.toDouble()
                manualIso = needIso.toInt().coerceIn(100, 3200)
                manualExpNs = if (needIso > 3200.0) {
                    (meterIso.toDouble() * meterExpNs.toDouble() / 3200.0)
                        .toLong().coerceIn(targetNs, 400_000_000L)
                } else targetNs
                Log.i(TAG, "manual exp=${manualExpNs / 1_000_000}ms iso=$manualIso (meter ${meterExpNs / 1_000_000}ms@$meterIso)")
            }

            // Серия одинаковых запросов (captureBurst).
            val idle = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                if (manualExpNs > 0L && manualIso > 0) {
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, manualIso)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, manualExpNs)
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                }
            }
            val requests = ArrayList<CaptureRequest>(count)
            repeat(count) {
                requests.add(idle.build())
            }
            val doneLatch = CountDownLatch(count)
            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession, req: CaptureRequest, res: TotalCaptureResult,
                ) {
                    doneLatch.countDown()
                }

                override fun onCaptureFailed(
                    s: CameraCaptureSession, req: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure,
                ) {
                    doneLatch.countDown()
                }
            }, bg)
            if (!doneLatch.await(12, TimeUnit.SECONDS)) {
                Log.w(TAG, "burst timeout")
            }
            if (cancelled.get()) throw Exception("cancelled")

            val bmps = ArrayList<Bitmap>()
            val times = ArrayList<Long>()
            while (bmps.size < count) {
                val img = images.poll(2, TimeUnit.SECONDS) ?: break
                val t = imgTimes.poll(50, TimeUnit.MILLISECONDS) ?: SystemClock.elapsedRealtimeNanos()
                try {
                    val bmp = yuvToBitmap(img)
                    if (bmp != null) {
                        bmps.add(bmp)
                        times.add(t)
                    }
                } catch (ex: Throwable) {
                    Log.w(TAG, "yuv convert failed", ex)
                } finally {
                    try { img.close() } catch (_: Throwable) {}
                }
            }
            Log.i(TAG, "yuv burst got ${bmps.size}/$count ${w}x$h")
            if (bmps.size >= 2) Frames(bmps, times) else null
        } catch (t: Throwable) {
            Log.w(TAG, "yuv burst failed", t)
            null
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { reader?.close() } catch (_: Throwable) {}
            try { device?.close() } catch (_: Throwable) {}
            try { camThread?.quitSafely() } catch (_: Throwable) {}
            // Камеру возвращаем всегда, иначе видоискатель мёртв.
            try {
                Handler(android.os.Looper.getMainLooper()).post {
                    try { camConfig.startCamera(true) } catch (_: Throwable) {
                        try { camConfig.initializeCamera(true) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }
        return result
    }

    /** YUV_420_888 Image -> ARGB Bitmap (NV12 через OpenCV, планки руками). */
    fun yuvToBitmap(img: Image): Bitmap? {
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0 || img.planes.size < 3) return null
        try {
            com.example.thundercam20.utils.OpencvManager.init()
            if (!com.example.thundercam20.utils.OpencvManager.available) return null
        } catch (_: Throwable) { return null }
        val nv12 = org.opencv.core.Mat(h * 3 / 2, w, org.opencv.core.CvType.CV_8UC1)
        try {
            val yPlane = img.planes[0]
            val yBuf = yPlane.buffer
            val yRow = yPlane.rowStride
            val yPix = yPlane.pixelStride
            val data = ByteArray(w)
            yBuf.rewind()
            if (yPix == 1) {
                // Весь буфер целиком (h строк со страйдом), потом режем по строкам.
                val yBytes = ByteArray(yBuf.remaining())
                yBuf.get(yBytes)
                for (yy in 0 until h) {
                    val off = yy * yRow
                    val n = minOf(w, yBytes.size - off)
                    if (n <= 0) break
                    System.arraycopy(yBytes, off, data, 0, n)
                    nv12.put(yy, 0, data)
                }
            } else {
                val tmp = ByteArray(w * yPix)
                for (yy in 0 until h) {
                    yBuf.position(yy * yRow)
                    val n = minOf(tmp.size, yBuf.remaining())
                    yBuf.get(tmp, 0, n)
                    for (xx in 0 until w) data[xx] = tmp[xx * yPix]
                    nv12.put(yy, 0, data)
                }
            }
            val uPlane = img.planes[1]
            val vPlane = img.planes[2]
            val uvRow = minOf(uPlane.rowStride, vPlane.rowStride)
            val uvPix = uPlane.pixelStride
            val uvW = w / 2
            val uvH = h / 2
            val uvData = ByteArray(w)
            if (uvPix == 2 && uPlane.pixelStride == 2) {
                val buf = uPlane.buffer
                val tmp = ByteArray(uvRow.coerceAtLeast(w))
                buf.rewind()
                for (yy in 0 until uvH) {
                    buf.position(yy * uPlane.rowStride)
                    val n = minOf(tmp.size, buf.remaining())
                    buf.get(tmp, 0, n)
                    System.arraycopy(tmp, 0, uvData, 0, w)
                    nv12.put(h + yy, 0, uvData)
                }
            } else {
                // Планарные U/V: собираем NV12 вручную.
                val ub = uPlane.buffer; val vb = vPlane.buffer
                val uTmp = ByteArray(uvW); val vTmp = ByteArray(uvW)
                for (yy in 0 until uvH) {
                    ub.position(yy * uPlane.rowStride)
                    vb.position(yy * vPlane.rowStride)
                    ub.get(uTmp, 0, minOf(uvW, ub.remaining()))
                    vb.get(vTmp, 0, minOf(uvW, vb.remaining()))
                    if (uPixStrideIs2(uPlane)) {
                        // уже interleaved в uPlane — копируем как есть
                        val all = ByteArray(w)
                        System.arraycopy(uTmp, 0, all, 0, uvW)
                        nv12.put(h + yy, 0, all)
                    } else {
                        for (xx in 0 until uvW) {
                            uvData[xx * 2] = uTmp[xx]
                            uvData[xx * 2 + 1] = vTmp[xx]
                        }
                        nv12.put(h + yy, 0, uvData)
                    }
                }
            }
            val rgb = org.opencv.core.Mat()
            org.opencv.imgproc.Imgproc.cvtColor(
                nv12, rgb, org.opencv.imgproc.Imgproc.COLOR_YUV2RGB_NV12
            )
            nv12.release()
            val rgba = org.opencv.core.Mat()
            org.opencv.imgproc.Imgproc.cvtColor(rgb, rgba, org.opencv.imgproc.Imgproc.COLOR_RGB2RGBA)
            rgb.release()
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            org.opencv.android.Utils.matToBitmap(rgba, out)
            rgba.release()
            return out
        } catch (t: Throwable) {
            Log.w(TAG, "yuvToBitmap failed", t)
            try { nv12.release() } catch (_: Throwable) {}
            return null
        }
    }

    private fun toFloatArr(a: Any?): FloatArray = when (a) {
        is FloatArray -> a
        is Array<*> -> FloatArray(a.size) { k -> (a[k] as? Number)?.toFloat() ?: 0f }
        else -> floatArrayOf()
    }

    private fun uPixStrideIs2(p: android.media.Image.Plane): Boolean =
        p.pixelStride == 2
}
