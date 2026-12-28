package app.grapheneos.camera.thmc

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import app.grapheneos.camera.R
import app.grapheneos.camera.capturer.ImageCapturer
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

/**
 * ThunderCam ночь V1: серия ОДИНАКОВЫХ коротких недоэкспонированных кадров
 * (много коротких + усреднение вместо одного длинного со смазом),
 * гиро-гейт спуска, lucky-опора, выравнивание, робастный мерж, P0.
 *
 * Включается авто по тёмной сцене (см. isNight + thmcNightAuto), приоритетом над HDR:
 * брекетинг в темноте даёт смаз, стек — нет. База не тронута, фолбэк — одиночный.
 *
 * V1 осознанно в JPEG-домене (reuse ThmcAlign/Merge/denoise), работа на 2048 —
 * как HDR. V2 (Camera2 YUV + тайловый Винер) — отдельным этапом.
 */
object ThmcNight {
    private const val TAG = "ThmcNight"

    /**
     * Ниже — ночь (та же граница, что тёмный гейт HDR).
     * 0.35 → 0.48: сумерки (0.35–0.5) были МЁРТВОЙ ЗОНЕЙ — одиночный кадр на
     * ISO 800–3000, который P0 потом лифтит = «светлит и жутко шумит». Стек —
     * единственный инструмент, реально давящий шум (√N), он и получает сумерки.
     * Guards на месте: firstL>0.55 → одиночный, QC по годным кадрам, adaptiveFrames
     * по тряске, отстой гиро. Глубокая ночь ниже 0.35 — как жила.
     */
    // 0.48 → 0.20: в магазине/комнате превью 0.3–0.45, и серия включалась на
    // обычном свете — человек ждал секунды и получал кадр не лучше стока.
    // Ночная серия теперь только для реальной темноты, остальное — одиночный.
    const val NIGHT_PREVIEW_L = 0.20f

    /** Рабочая сторона стека: как HDR (память бюджетника). */
    const val NIGHT_WORK_SIDE = 2048

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    // Идёт именно НАБОР кадров (не обработка): повторный тап по затвору
    // должен прервать ожидание, а не отменить уже готовый результат.
    @Volatile private var capturing = false
    // Capture-пул общий (см. ThmcHdr): серии не ждут чужой мерж.

    fun isRunning(): Boolean = running.get()

    fun cancel(): Boolean {
        if (!running.get()) return false
        cancelled.set(true)
        return true
    }

    /** Прервать только набор кадров (обработку не трогаем). true = прервали. */
    fun cancelIfCapturing(): Boolean {
        if (!running.get() || !capturing) return false
        cancelled.set(true)
        return true
    }

    /** Тёмная сцена (превью-яркость из трекера). Чистая, тестируется. */
    fun isNight(previewL: Float): Boolean = previewL in 0.02f..NIGHT_PREVIEW_L

    /**
     * Устойчивое решение о ночной серии: тьма подтверждена медианой окна + сцена не скачет.
     * Чинит ложные срабатывания на светлом (протухший lastPreviewL после выхода из тьмы
     * или один тёмный кадр превью). Глубокая тьма (<0.12) — сразу, без бюрократии.
     */
    fun shouldRunNight(previewL: Float): Boolean {
        if (!isNight(previewL)) return false
        if (previewL < 0.12f) return true
        val med = ThmcTrackState.medianPreviewL()
        if (med < 0f) return true // мало истории (старт) — доверяем кадру
        // Раньше здесь был sceneChanged-гейт: он блокировал серию почти всегда,
        // потому что при наведении на тёмную сцену spread яркости > 0.12 —
        // и пользователь жаловался «ночь сама не запускается». Медианы достаточно:
        // светлое окно (магазин) она отсекает надёжно.
        val ok = med <= NIGHT_PREVIEW_L
        try {
            android.util.Log.i(
                TAG,
                "shouldRunNight previewL=$previewL med=$med -> $ok"
            )
        } catch (_: Throwable) {}
        return ok
    }

    /** План серии: темнее → больше кадров (√N давит шум). Кап — профилем тира. Чистый. */
    data class Plan(val frames: Int)

    /**
     * План серии: темнее → больше кадров (√N давит шум). Кап — профилем тира. Чистый.
     * Бурст 4–6 кадров: каждый короче (120–160мс), сумма света та же, а смаз
     * и шум меньше, чем у 3 длинных. Остальное — шумодав и перенос деталей.
     */
    fun planNight(previewL: Float, maxFrames: Int = 6): Plan {
        val n = when {
            previewL < 0.08f -> 6
            previewL < 0.14f -> 5
            else -> 4
        }
        return Plan(n.coerceAtMost(maxFrames.coerceAtLeast(2)))
    }

    /** true = серия забрана в работу. false = снимай стоком. */
    fun capture(imageCapturer: ImageCapturer): Boolean {
        val camConfig = imageCapturer.camConfig
        val camera = camConfig.camera ?: return false
        val imageCapture = camConfig.imageCapture ?: return false
        if (running.get()) return false
        if (!running.compareAndSet(false, true)) return false
        cancelled.set(false)
        val seq = imageCapturer.nextSeq()
        try {
            imageCapturer.onCaptureSuccess(null)
        } catch (_: Throwable) {}
        try {
            imageCapturer.mActivity.runOnUiThread {
                try {
                    imageCapturer.mActivity.showSeriesStatus(
                        "Ночь 0 • " + try {
                            imageCapturer.mActivity.getString(R.string.thmc_tap_to_shoot)
                        } catch (_: Throwable) { "" }
                    )
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        ThmcExec.capture.execute { runSeries(imageCapturer, seq) }
        return true
    }

    private fun finish(imageCapturer: ImageCapturer, restore: () -> Unit) {
        capturing = false
        try { restore() } catch (_: Throwable) {}
        try { ThmcGyro.stop() } catch (_: Throwable) {}
        try {
            imageCapturer.mActivity.runOnUiThread {
                try { imageCapturer.mActivity.hideSeriesStatus() } catch (_: Throwable) {}
                try { imageCapturer.mActivity.updateSelfTimerBadge() } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        running.set(false)
    }

    private fun progress(imageCapturer: ImageCapturer, text: String) {
        try {
            imageCapturer.mActivity.runOnUiThread {
                try {
                    imageCapturer.mActivity.showSeriesStatus(text)
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun runSeries(imageCapturer: ImageCapturer, seq: Long) {
        val camConfig = imageCapturer.camConfig
        val camera = camConfig.camera
        val imageCapture = camConfig.imageCapture
        if (camera == null || imageCapture == null) {
            running.set(false)
            return
        }
        val restore: () -> Unit = {
            try { camera.cameraControl.cancelFocusAndMetering() } catch (_: Throwable) {}
            try {
                val orig = camera.cameraInfo.exposureState.exposureCompensationIndex
                camera.cameraControl.setExposureCompensationIndex(orig)
            } catch (_: Throwable) {}
        }
        try {
            val seriesStart = System.nanoTime()
            ThmcGyro.start(imageCapturer.mActivity)
            val expState = camera.cameraInfo.exposureState
            val origIndex = expState.exposureCompensationIndex
            val range = expState.exposureCompensationRange
            // Недоэкспозиция всего −0.3EV (−0.5EV в полной темноте): раньше было
            // −0.8…−1.5EV от «20% диапазона», и стек выходил тёмным с убитыми
            // тенями — жалоба «ночь хуже стока». Шаг считаем в EV, как в HDR.
            val stepEv = try {
                val s = expState.exposureCompensationStep
                (s.numerator.toDouble() / s.denominator.coerceAtLeast(1).toDouble()).coerceIn(0.1, 1.0)
            } catch (_: Throwable) { 1.0 / 3.0 }
            val underEv = if (ThmcTrackState.lastPreviewL < 0.08f) 0.5 else 0.3
            val off = (underEv / stepEv).toInt().coerceAtLeast(1)
            val nightIndex = (origIndex - off).coerceIn(range.lower, range.upper)
            // Профиль тира: сколько кадров и на каком разрешении тянет телефон.
            // ZSL motion metering: тряска режет число кадров (как Night Sight).
            val prof = try {
                ThmcBench.effectiveProfile(imageCapturer.mActivity, camConfig.thmc)
            } catch (_: Throwable) { ThmcBench.profileOf(ThmcBench.TIER_MID) }
            val basePlan = planNight(ThmcTrackState.lastPreviewL, prof.nightMax)
            val plan = try {
                basePlan.copy(frames = ThmcTrackState.adaptiveFrames(basePlan.frames, 2, prof.nightMax))
            } catch (_: Throwable) { basePlan }

            // Один AF-лок на серию. Ночь длинная (1200мс) — тем ценнее пропуск при стоящей сцене.
            if (ThmcZsl.skipAf()) {
                try { Log.i(TAG, "af skipped (zsl)") } catch (_: Throwable) {}
            } else try {
                val pv = imageCapturer.mActivity.previewView
                if (pv.width > 0 && pv.height > 0) {
                    val factory = SurfaceOrientedMeteringPointFactory(pv.width.toFloat(), pv.height.toFloat())
                    val pt = factory.createPoint(pv.width / 2f, pv.height / 2f)
                    val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF)
                        .disableAutoCancel().build()
                    // 500мс вместо 1200: тап-фокус обычно сходится за 1-3 кадра.
                    // Не дождались — AF продолжает работать в фоне (disableAutoCancel),
                    // а «lucky»-QC всё равно выбирает резчайший кадр серии.
                    camera.cameraControl.startFocusAndMetering(action).get(500, TimeUnit.MILLISECONDS)
                    ThmcZsl.markAf()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "af lock skipped", t)
            }

            // EC применяется к следующим запросам быстро: 400мс хватает AE
            // сойтись на бюджетнике (было 700 + sleep(25) — до 725мс простоя).
            try {
                camera.cameraControl.setExposureCompensationIndex(nightIndex).get(400, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {}
            val quality = imageCapture.jpegQuality
            val nightSide = try {
                ThmcBench.effectiveProfile(imageCapturer.mActivity, camConfig.thmc).nightSide
            } catch (_: Throwable) { NIGHT_WORK_SIDE }
            // Настоящий бурст первым: один Camera2-запрос xN в YUV (AE/AF зафиксированы),
            // кадры отличаются только шумом. Опорный JPEG берём заранее — для EXIF
            // и переноса деталей 12 Мп. Любая проблема -> старая JPEG-серия ниже.
            capturing = true
            try {
                val refJpeg = try { ImageSaverShared.takeOne(imageCapture, quality) } catch (_: Throwable) { null }
                if (refJpeg != null && !cancelled.get()) {
                    progress(imageCapturer, "Ночь: бурст ${plan.frames} кадров")
                    val yuv = ThmcYuvBurst.capture(
                        imageCapturer.mActivity, camConfig, camera,
                        plan.frames, nightSide, cancelled
                    )
                    if (yuv != null && yuv.bmps.size >= 2 && !cancelled.get()) {
                        processDecoded(
                            imageCapturer, camera, yuv.bmps, yuv.timesNs,
                            List(yuv.bmps.size) { 0 }, 1, listOf(refJpeg),
                            quality, seq, seriesStart
                        )
                        finish(imageCapturer, restore)
                        return
                    }
                    Log.i(TAG, "yuv burst unavailable, jpeg series fallback")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "yuv burst failed, jpeg series fallback", t)
            }
            capturing = true
            // После YUV-пробы CameraX мог перепривязаться: берём актуальный юзкейс.
            val imageCaptureNow = try { camConfig.imageCapture ?: imageCapture } catch (_: Throwable) { imageCapture }
            // Декод «на лету»: кадр расшифровывается, пока HAL снимает следующий.
            val burst = ThmcBurst(nightSide)
            val collected = mutableListOf<ByteArray>()
            capturing = true
            for (idx in 0 until plan.frames) {
                if (cancelled.get()) {
                    Log.i(TAG, "night cancelled")
                    finish(imageCapturer, restore)
                    imageCapturer.onShotAborted()
                    return
                }
                // Подсказка по дрожи: спокойно — «держите ровно», крутит — «замрите».
                val calm = try { ThmcGyro.isCalm() } catch (_: Throwable) { true }
                try {
                    val hint = imageCapturer.mActivity.getString(
                        if (calm) R.string.thmc_night_hold else R.string.thmc_night_freeze
                    )
                    progress(imageCapturer, "Ночь ${idx + 1}/${plan.frames} • $hint")
                } catch (_: Throwable) {
                    progress(imageCapturer, "Ночь ${idx + 1}/${plan.frames}")
                }
                // Гиро-гейт: не снимаем в момент рывка. Спокойные руки — 0мс и так.
                // 70мс вместо 150: на 6 кадрах экономит до 0.5с, смаз всё равно
                // отсекает и QC (кадр не хуже 55% от лучшего).
                try { ThmcGyro.awaitCalm(70) } catch (_: Throwable) {}
                try {
                    val tFrame = SystemClock.elapsedRealtimeNanos()
                    val bytes = ImageSaverShared.takeOne(imageCaptureNow, quality)
                        ?: throw Exception("frame null")
                    collected.add(bytes)
                    burst.submit(collected.size - 1, bytes, tFrame)
                } catch (t: Throwable) {
                    Log.w(TAG, "night frame $idx failed", t)
                }
            }
            capturing = false
            if (collected.size < 2) throw Exception("night short: ${collected.size}")
            processAndSave(imageCapturer, camera, burst, collected, quality, seq, seriesStart)
            finish(imageCapturer, restore)
        } catch (t: Throwable) {
            Log.w(TAG, "night fallback to stock", t)
            finish(imageCapturer, restore)
            imageCapturer.onShotAborted()
            try {
                imageCapturer.mActivity.runOnUiThread {
                    imageCapturer.hdrBypass = true
                    try { imageCapturer.takePicture() } finally { imageCapturer.hdrBypass = false }
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Подъём теней гаммой (только v<170, света не тронуты). In-place, полосами.
     * Чёрный (0) остаётся чёрным — шумового пола не поднимаем.
     */
    private fun liftShadows(bmp: Bitmap) {
        if (!bmp.isMutable) return
        val w = bmp.width; val h = bmp.height
        // Таблица 256: применена ко всем каналам (gamma 0.62 в тенях).
        val lut = IntArray(256) { v ->
            if (v >= 170) v else {
                val t = v / 255.0
                val lifted = 255.0 * Math.pow(t, 0.62)
                val m0 = (170.0 - v) / 170.0
                val m = m0 * m0 * (3.0 - 2.0 * m0)
                (v * (1.0 - m) + lifted * m).toInt().coerceIn(0, 255)
            }
        }
        val band = 256
        val px = IntArray(w * band)
        var y = 0
        while (y < h) {
            val hh = minOf(band, h - y)
            bmp.getPixels(px, 0, w, 0, y, w, hh)
            for (i in 0 until w * hh) {
                val p = px[i]
                px[i] = (p and -0x1000000) or
                    (lut[(p shr 16) and 255] shl 16) or
                    (lut[(p shr 8) and 255] shl 8) or
                    lut[p and 255]
            }
            bmp.setPixels(px, 0, w, 0, y, w, hh)
            y += hh
        }
    }

    /**
     * Локальный подъём: карта усиления по тайлам 8x6 (mean яркости даунскейла),
     * gain = (target/mean)^0.3, только вверх (1..1.9). Билинейная интерполяция
     * карты на каждый пиксель, RGB умножается пропорционально (цвет не ломаем).
     */
    private fun localToneLift(bmp: Bitmap) {
        if (!bmp.isMutable) return
        val w = bmp.width; val h = bmp.height
        if (w < 64 || h < 64) return
        val tw = 8; val th = 6
        val sw = 192; val sh = 144
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val spx = IntArray(sw * sh)
        small.getPixels(spx, 0, sw, 0, 0, sw, sh)
        try { small.recycle() } catch (_: Throwable) {}
        val gains = FloatArray(tw * th)
        val target = 92.0
        for (ty in 0 until th) {
            for (tx in 0 until tw) {
                var sum = 0L; var cnt = 0
                val x0 = tx * sw / tw; val x1 = (tx + 1) * sw / tw
                val y0 = ty * sh / th; val y1 = (ty + 1) * sh / th
                for (yy in y0 until y1) for (xx in x0 until x1) {
                    val p = spx[yy * sw + xx]
                    sum += (((p shr 16) and 255) * 299 + ((p shr 8) and 255) * 587 + (p and 255) * 114) / 1000
                    cnt++
                }
                val mean = if (cnt > 0) sum.toDouble() / cnt else target
                gains[ty * tw + tx] = if (mean < target && mean > 0.5) {
                    Math.pow(target / mean, 0.30).coerceIn(1.0, 1.9).toFloat()
                } else 1f
            }
        }
        fun gainAt(x: Int, y: Int): Float {
            val gx = (x.toFloat() / w) * (tw - 1)
            val gy = (y.toFloat() / h) * (th - 1)
            val x0 = gx.toInt().coerceIn(0, tw - 2)
            val y0 = gy.toInt().coerceIn(0, th - 2)
            val fx = (gx - x0).coerceIn(0f, 1f)
            val fy = (gy - y0).coerceIn(0f, 1f)
            val g00 = gains[y0 * tw + x0]; val g10 = gains[y0 * tw + x0 + 1]
            val g01 = gains[(y0 + 1) * tw + x0]; val g11 = gains[(y0 + 1) * tw + x0 + 1]
            return (g00 * (1 - fx) + g10 * fx) * (1 - fy) + (g01 * (1 - fx) + g11 * fx) * fy
        }
        val band = 128
        val px = IntArray(w * band)
        var y = 0
        while (y < h) {
            val hh = minOf(band, h - y)
            bmp.getPixels(px, 0, w, 0, y, w, hh)
            for (row in 0 until hh) {
                val yy = y + row
                val base = row * w
                for (x in 0 until w) {
                    val g = gainAt(x, yy)
                    if (abs(g - 1f) < 0.01f) continue
                    val p = px[base + x]
                    val r = (((p shr 16) and 255) * g).toInt().coerceIn(0, 255)
                    val gg = (((p shr 8) and 255) * g).toInt().coerceIn(0, 255)
                    val b = ((p and 255) * g).toInt().coerceIn(0, 255)
                    px[base + x] = (p and -0x1000000) or (r shl 16) or (gg shl 8) or b
                }
            }
            bmp.setPixels(px, 0, w, 0, y, w, hh)
            y += hh
        }
    }

    private fun sharpScore(b: Bitmap): Double {
        return try {
            com.example.thundercam20.analysis.FastGray.meanAbsLaplacian(
                com.example.thundercam20.analysis.FastGray.of(b, 320)
            )
        } catch (_: Throwable) { 0.0 }
    }

    /** Фокусное в пикселях серого превью — см. ThmcAlign (общее для серий). */
    private fun focalPxGray(camera: Camera, grayW: Int): Float =
        ThmcAlign.focalPxGray(camera, grayW)

    private fun processAndSave(
        imageCapturer: ImageCapturer,
        camera: Camera,
        burst: ThmcBurst,
        frames: List<ByteArray>,
        quality: Int,
        seq: Long,
        seriesStart: Long = 0L,
    ) {
        val dec = burst.awaitAll()
        processDecoded(imageCapturer, camera, dec.bmps, dec.times, dec.srcIdx, dec.sample, frames, quality, seq, seriesStart)
    }

    /**
     * Общий остаток ночной серии на уже декодированных кадрах (JPEG или YUV-бурст).
     * frames/srcIdx нужны только для EXIF-источника и переноса деталей:
     * для YUV-бурста frames = [опорный JPEG], srcIdx = все нули.
     */
    private fun processDecoded(
        imageCapturer: ImageCapturer,
        camera: Camera,
        bmpsIn: MutableList<Bitmap>,
        bmpTimesNsIn: List<Long>,
        srcIdxIn: List<Int>,
        sample: Int,
        frames: List<ByteArray>,
        quality: Int,
        seq: Long,
        seriesStart: Long = 0L,
    ) {
        val camConfig = imageCapturer.camConfig
        val t0 = System.nanoTime()
        // Для тостов: полное время серии (AF/EC/съёмка/обработка), а не только обработка.
        val tAll = if (seriesStart > 0L) seriesStart else t0
        fun mark(m: String) {
            try { Log.i(TAG, "night stage $m ${(System.nanoTime() - t0) / 1_000_000}ms") } catch (_: Throwable) {}
        }
        val bmps = bmpsIn
        val bmpTimesNs = bmpTimesNsIn
        val srcIdx = srcIdxIn
        if (bmps.size < 2) throw Exception("decode short")
        mark("decode x${bmps.size} s=$sample")
        val workW = bmps[0].width; val workH = bmps[0].height
        // Страховка от протухшего триггера: первый кадр светлый — серия не нужна.
        // Одиночный с P0 быстрее и чище, чем стек из светлых (тот ещё и пересвечивает).
        val firstL = try {
            com.example.thundercam20.analysis.FastGray.of(bmps[0], 160).mean() / 255f
        } catch (_: Throwable) { 0f }
        // 12-Мп этап (перенос деталей + энкод) — самый жадный по памяти.
        // Рабочие кадры больше не нужны: освобождаем ДО него (список оставляем,
        // чтобы счётчики в тостах остались прежними; recycle идемпотентен).
        fun freeWorkFrames(keep: Bitmap? = null) {
            try {
                for (b in bmps) if (b !== keep) ThmcBitmaps.recycleQuietly(b)
            } catch (_: Throwable) {}
        }
        if (firstL > 0.55f) {
            val sharpAll = com.example.thundercam20.multiframe.FrameSelector().selectSharpest(bmps)
            val single = sharpAll.copy(Bitmap.Config.ARGB_8888, false) ?: sharpAll
            val singleSrc = frames.getOrNull(srcIdx.getOrNull(bmps.indexOf(sharpAll)) ?: -1)
            mark("daylight-single")
            freeWorkFrames(single)
            saveWithP0(
                imageCapturer, single, frames[frames.size / 2], quality, seq,
                detailBase = singleSrc, detailCrop = null, workW = workW, workH = workH, noise = 8f
            )
            mark("p0single")
            toast(imageCapturer, "Ночь ${(elapsedSec(tAll))}с: светло, одиночный")
            return
        }
        progress(imageCapturer, "Ночь равнение")
        try {
            // QC относительный (как HDR): не хуже 55% от лучшего, веса из тех же скоров.
            val scored = bmps.map { it to sharpScore(it) }
            val bestScore = scored.maxOfOrNull { it.second } ?: 0.0
            val goodIdx = scored.indices.filter { scored[it].second >= bestScore * 0.55 }
            val good = goodIdx.map { bmps[it] }
            val weights = goodIdx.map { i ->
                if (bestScore <= 0.0) 1 else (1 + (4 * scored[i].second / bestScore).toInt()).coerceIn(1, 5)
            }
            mark("qc good=${good.size}/${bmps.size}")
            // Годных <2 → lucky-опора одиночным с макс-шумодавом (нечего стекать).
            // Лучший вид: P0 на рабочем размере, апскейл после (не наоборот).
            if (good.size < 2) {
                val sharpAll = com.example.thundercam20.multiframe.FrameSelector().selectSharpest(bmps)
                val single = sharpAll.copy(Bitmap.Config.ARGB_8888, false) ?: sharpAll
                val singleSrc = frames.getOrNull(srcIdx.getOrNull(bmps.indexOf(sharpAll)) ?: -1)
                mark("single")
                freeWorkFrames(single)
                saveWithP0(
                    imageCapturer, single, frames[frames.size / 2], quality, seq,
                    detailBase = singleSrc, detailCrop = null, workW = workW, workH = workH, noise = 8f
                )
                mark("p0single")
                toast(imageCapturer, "Ночь ${(elapsedSec(tAll))}с: одиночный (годных ${good.size}/${bmps.size})")
                return
            }
            val sharp = com.example.thundercam20.multiframe.FrameSelector().selectSharpest(good)
            val baseIdx = good.indexOf(sharp).coerceAtLeast(0)
            // Гиро-приор: предсказанный |сдвиг| сужает радиус грубого поиска
            // (спокойно → быстро, тряска → полный диапазон). Только модуль — без риска знака.
            val goodTimes = goodIdx.map { bmpTimesNs[it] }
            val refTime = goodTimes[baseIdx]
            val focal = try {
                val gw = good[0].width; val gh = good[0].height
                val grayW = if (gw >= gh) 320 else (320 * gw / gh.coerceAtLeast(1)).coerceAtLeast(1)
                focalPxGray(camera, grayW)
            } catch (_: Throwable) { 0f }
            var t = System.nanoTime()
            val alignedRes = ThmcAlignV2.alignEx(good, baseIdx) { i ->
                try {
                    val mag = ThmcGyro.predictedShiftMag(refTime, goodTimes[i], focal)
                    if (mag <= 0f) 16 else ((mag / 4f + 4f).toInt()).coerceIn(4, 16)
                } catch (_: Throwable) { 16 }
            }
            val aligned = alignedRes.frames
            // Опорный кадр в полном разрешении для переноса деталей (пакет 2):
            // goodIdx переводит индекс в good → индекс в bmps, srcIdx → индекс в frames.
            val detailCrop = alignedRes.rects?.getOrNull(baseIdx)
            val detailBase = frames.getOrNull(
                srcIdx.getOrNull(goodIdx.getOrNull(baseIdx) ?: -1) ?: -1
            )
            val dAlign = (System.nanoTime() - t) / 1_000_000
            mark("align")
            t = System.nanoTime()
            // Винер для fixed-burst (HDR+ style): ночь — одинаковая недодержка, Мертенс вреден.
            // noise по ISO среднего кадра; ISO неизвестен (EXIF пуст) → 12 как ночью.
            val isoNight = try { ThmcP0.readIso(frames[frames.size / 2]) } catch (_: Throwable) { 0 }
            val noiseNight = if (isoNight > 0) ThmcMerge.noiseForIso(isoNight).coerceAtLeast(8f) else 12f
            val merged = ThmcMerge.mergeWiener(aligned, baseIdx, noise = noiseNight, rejectThr = 28)
            // Подъём теней стека: сток на той же сцене даёт meanL~62 и клиппинг
            // чёрного 2.4%, у нас было 28–34 и 29–55% — тени продавлены в чёрное.
            // Мягкая гамма только в тенях (<170), света не трогаем.
            try { liftShadows(merged) } catch (_: Throwable) {}
            // Локальный тон: тёмные зоны (шкаф слева) поднимаем сильнее светлых —
            // так делает сток (local tone mapping), глобальной гаммой этого не достичь.
            try { localToneLift(merged) } catch (_: Throwable) {}
            val dMerge = (System.nanoTime() - t) / 1_000_000
            mark("merge")
            // Кропы алайнмента — view на пиксели рабочих кадров: в пул их отдавать
            // нельзя (не конфигурируются под inBitmap), только снять ссылку.
            for (b in aligned) if (b !== merged && b !in bmps) ThmcBitmaps.recycleQuietly(b)
            // Гард «стек не должен быть хуже опоры»: промах равнения/гостинг на
            // движущейся сцене иногда даёт кашу. Если резкость стека заметно ниже
            // резчайшего кадра (порог консервативный — шум завышает лапласиан),
            // честно сохраняем одиночный кадр, а не «что-то непонятное».
            try {
                val refScore = sharpScore(sharp)
                val mergedScore = sharpScore(merged)
                if (refScore > 1.0 && mergedScore < refScore * 0.6) {
                    Log.w(TAG, "merge worse than ref (%.2f < %.2f), single".format(mergedScore, refScore))
                    val single = sharp.copy(Bitmap.Config.ARGB_8888, false) ?: sharp
                    ThmcBitmaps.recycleQuietly(merged)
                    freeWorkFrames(single)
                    saveWithP0(
                        imageCapturer, single, frames[frames.size / 2], quality, seq,
                        detailBase = detailBase, detailCrop = detailCrop,
                        workW = workW, workH = workH, noise = noiseNight
                    )
                    toast(imageCapturer, "Ночь ${elapsedSec(tAll)}с: стек не вышел, одиночный")
                    return
                }
            } catch (_: Throwable) {}
            freeWorkFrames()
            progress(imageCapturer, "Ночь P0")
            val tP0s = System.nanoTime()
            // Лучший вид: merged уже рабочего размера — P0 на нём, апскейл внутри saveWithP0.
            saveWithP0(
                imageCapturer, merged, frames[frames.size / 2], quality, seq,
                detailBase = detailBase, detailCrop = detailCrop,
                workW = workW, workH = workH, noise = noiseNight
            )
            val dP0 = (System.nanoTime() - tP0s) / 1_000_000
            mark("p0")
            toast(imageCapturer, "Ночь ${elapsedSec(tAll)}с: кадров ${good.size}/${bmps.size}, равнение ${dAlign}мс, мерж ${dMerge}мс, P0 ${dP0}мс")
        } finally {
            for (b in bmps) ThmcBitmaps.release(b)
        }
    }

    private fun elapsedSec(t0: Long) = "%.1f".format((System.nanoTime() - t0) / 1_000_000_000.0)

    private fun toast(imageCapturer: ImageCapturer, msg: String) {
        try {
            imageCapturer.mActivity.runOnUiThread {
                try {
                    android.widget.Toast.makeText(
                        imageCapturer.mActivity, msg, android.widget.Toast.LENGTH_LONG
                    ).show()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    /** P0 на рабочем размере + апскейл + детали 12 Мп + EXIF + сохранение. bmpIn освобождается внутри. */
    private fun saveWithP0(
        imageCapturer: ImageCapturer,
        bmpIn: Bitmap,
        exifSource: ByteArray,
        quality: Int,
        seq: Long,
        detailBase: ByteArray? = null,
        detailCrop: android.graphics.Rect? = null,
        workW: Int = 0,
        workH: Int = 0,
        noise: Float = 8f,
    ) {
        val camConfig = imageCapturer.camConfig
        val cc = camConfig
        val front = try {
            cc.lensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT
        } catch (_: Throwable) { false }
        val params = ThmcP0.Params(
            // Ночь: тон ×1.5 (был ×0.85 — стек выходил заметно темнее стока:
            // замер на S25U meanL 34 против стоковых 62, клиппинг чёрного 29%).
            // Шум уже подавлен слиянием, лифт теней безопасен; света держит highlightPull.
            tone = (cc.thmcTone * 1.5f).toInt(),
            contrast = cc.thmcContrast, sat = cc.thmcSat,
            warmth = cc.thmcWarmth,
            denoise = 100,
            frontCamera = front,
            autoScene = cc.thmcAutoScene,
            globalRefine = cc.thmcGlobalRefine,
            stacked = true,
        )
        com.example.thundercam20.imageprocessing.SuperResZoom.powerful = cc.thmcSrPowerful
        com.example.thundercam20.imageprocessing.SuperResZoom.blendPercent = cc.thmcSrBlend
        // 1. P0 на рабочем размере (шумодав/деталь дёшево), без JPEG туда-обратно.
        var work: Bitmap = bmpIn
        if (cc.thmcP0 && cc.thmcP0Strength > 0) {
            // Ночь: раньше сила ужималась до 80% — «эффект почти не виден».
            // Стек уже погасил шум √N, P0 может работать в полную (95% кап на страх).
            work = ThmcP0.processWorkBitmap(bmpIn, params, ThmcP0.readIso(exifSource), minOf(cc.thmcP0Strength / 100f, 0.95f))
        }
        // 2. Дотяжка до габаритов исходника (EXIF не врёт).
        val (fullW, fullH) = ThmcSave.fullSize(exifSource)
        var full: Bitmap = ThmcSave.upscaleTo(work, fullW, fullH, preferFast = detailBase != null)
        // 2b. Перенос настоящих деталей с полного разрешения опорного кадра.
        // Без него 2048→4000 — чистая интерполяция: «чисто, но мыльно».
        // Гейты (амплитуда + знаковое согласие) не дают вернуть зерно/гостинг.
        var detailOk = false
        val zoom = cc.thmcExtraZoom
        if (detailBase != null && workW > 0 && workH > 0 && zoom <= 1.01f) {
            try {
                detailOk = ThmcDetail.inject(
                    detailBase, full, detailCrop, workW, workH, noise,
                    amount = if (cc.thmcDenoise >= 70) 0.9f else 0.85f
                )
            } catch (_: Throwable) {}
        }
        // 3. Зум-кроп на финале без второго шумодава.
        if (zoom > 1.01f) {
            try {
                val bw = full.width; val bh = full.height
                val cw = ((bw / zoom).toInt().coerceAtLeast(16) / 2) * 2
                val ch = ((bh / zoom).toInt().coerceAtLeast(16) / 2) * 2
                val cropped = Bitmap.createBitmap(full, (bw - cw) / 2, (bh - ch) / 2, cw, ch)
                var up: Bitmap? = null
                if (zoom >= 2f) {
                    try {
                        // ZoomRouter: flat-skip + ROI-центр + кап 2 тайла (как в HDR).
                        up = ZoomRouter.upscale(
                            imageCapturer.mActivity, cropped, bw, bh, zoom
                        )
                        if (up != null && !com.example.thundercam20.imageprocessing.SuperResZoom.lastUsedSr) {
                            ThmcBitmaps.release(up)
                            up = null
                        }
                    } catch (_: Throwable) { up = null }
                }
                val zf = up ?: Bitmap.createScaledBitmap(cropped, bw, bh, true)
                if (zf !== cropped) ThmcBitmaps.release(cropped)
                if (full !== zf) ThmcBitmaps.release(full)
                full = zf
            } catch (t: Throwable) { android.util.Log.w(TAG, "zoom crop failed", t) }
        } else {
            try {
                // Пост-шарп после апскейла 2048→full. Если детали 12 Мп уже
                // перенесены — шарпу почти нечего компенсировать: 0.28 (мягче),
                // иначе 0.45/8 (0.55/6 давало серую кайму вокруг фонарей).
                val sh = com.example.thundercam20.imageprocessing.Sharpener()
                    .unsharpFast(full, radius = 0.8f, amount = if (detailOk) 0.28f else 0.45f, threshold = 8.0)
                if (sh !== full) ThmcBitmaps.release(full)
                full = sh
            } catch (_: Throwable) {}
        }
        val isoOut = try { ThmcP0.readIso(exifSource) } catch (_: Throwable) { 0 }
        // Один проход: рецепт пишется вместе с EXIF (было два прохода по JPEG).
        var finalBytes: ByteArray = ThmcSave.encodeWithExif(
            full, exifSource, quality, ThmcP0.recipeDescription(isoOut)
        )
        if (camConfig.removeExifAfterCapture) {
            finalBytes = ThmcSave.stripExif(finalBytes)
        }
        ThmcSave.saveFinal(imageCapturer, finalBytes, seq)
    }
}
