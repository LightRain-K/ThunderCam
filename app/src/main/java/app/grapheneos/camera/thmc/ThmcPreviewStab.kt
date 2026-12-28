package app.grapheneos.camera.thmc

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.camera.core.Camera

/**
 * Стабилизация превью движением окна кропа (EIS по-простому).
 *
 * Идея: зум — это кроп. Значит, чтобы картинка не тряслась, не надо двигать
 * пиксели — достаточно сдвигать само окно кропа в пределах запаса сенсора.
 * На превью это делается один-в-один: PreviewView рисуется чуть крупнее
 * (scale 1+MARGIN) и смещается на translationX/Y, компенсируя поворот телефона.
 *
 * Угол берём интегрированием гироскопа (рад), переводим в пиксели через
 * фокусное: shift = angle × focal × zoom. Медленный дрейф убираем high-pass'ом,
 * иначе окно уползёт к краю и там «прилипнет».
 *
 * Это только превью. Захват не трогаем: фото считается обычным путём
 * (зум-стек/ночь/HDR), поэтому WYSIWYG не ломается — кроме того, что
 * стабилизированный превью показывает на ~15% уже (плата за запас), как EIS
 * в любой камере.
 *
 * Выключено по умолчанию: знак осей (телефон vs кадр) может быть инвертирован
 * на конкретной модели — тогда картинка будет трястись сильнее. Проверяется
 * одним прогоном, при необходимости меняются SIGN_X/SIGN_Y.
 */
object ThmcPreviewStab {
    private const val MARGIN = 0.18f          // запас на сдвиг: масштаб 1.18, переполнение 9% с края
    private const val TAU = 0.9f              // high-pass: убираем дрейф, тряску 0.5–3 Гц пропускаем
    // Кламп сдвига — доля ПЕРЕПОЛНЕНИЯ (MARGIN/2 с края), не всего запаса:
    // раньше кламп (0.6*14%=8.4% ширины) превышал переполнение (7%) — при
    // отклонениях показывались края окна, превью «ездило по экрану».
    private const val MAX_SHIFT_FRAC = 0.8f   // от переполнения MARGIN/2
    // Усиление 1.35: компенсация с запасом — на сглаженном алгоритме окном
    // заметно не «ездит» (кламп внутри переполнения), а картинку держит крепче.
    // Было 0.85 (мягко, но слабовато по обратной связи) и 2.0 на старом
    // дёрганом алгоритме (перекомпенсация вдвое).
    // Полевая настройка: мягкая конфигурация ощущается лучше выключенной
    // стабилизации; «мощные» варианты (gain 1.35 + предсказание 70мс) делали
    // превью нервным — окно на виду хуже плавной картинки без компенсации.
    private const val GAIN = 0.85f
    private const val SMOOTH = 0.35f          // EMA выхода: плавная инерция, без дёрганья на микродрожании
    private const val DEADBAND_PX = 2f        // микродрожь не гоняет окно; крупные подвижки компенсируются
    // Предсказание отключено: на практике фаза задержки превью плавает, и
    // экстраполяция добавляла нервозности больше, чем убирала дрожи.
    private const val PREDICT_SEC = 0f
    private const val RATE_EMA = 0.35f

    // Знак «экран против движения сцены». Полевая проверка на S25 Ultra:
    // с -1 превью ехало ВДОГОНКУ наклону камеры (окно ездило по экрану) —
    // компенсация складывалась с движением сцены. Ставим +1.
    private const val SIGN_X = 1f
    private const val SIGN_Y = 1f

    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var view: View? = null
    private var cameraProvider: (() -> Camera?)? = null
    private var zoomProvider: (() -> Float)? = null

    private var lastNs = 0L
    private var yaw = 0f
    private var pitch = 0f
    private var slowYaw = 0f
    private var slowPitch = 0f
    // Сглаженный выход и рамп масштаба на старте (без резкого прыжка зума).
    private var outDx = 0f
    private var outDy = 0f
    private var sessionTicks = 0
    // EMA скорости поворота (рад/с) для предсказания на задержку превью.
    private var ratePanEma = 0f
    private var rateTiltEma = 0f
    // Для диагностики (долгий тап по кнопке): что реально применяется.
    @Volatile private var dbgDx = 0f
    @Volatile private var dbgDy = 0f
    @Volatile private var dbgFocal = 0f
    @Volatile private var dbgFrames = 0
    // Пик угловой скорости за сессию (рад/с) и пиковый сдвиг (px): отличает
    // «гиро молчит» (rateMax~0) от «знак не тот» (rateMax>0, dx большой, а тряска та же).
    @Volatile private var dbgRateMax = 0f
    @Volatile private var dbgShiftMax = 0f

    fun debugInfo(): String =
        "dx=%.0f dy=%.0f focal=%.0f ticks=%d rateMax=%.2f shiftMax=%.0f %s".format(
            dbgDx, dbgDy, dbgFocal, dbgFrames, dbgRateMax, dbgShiftMax, ThmcGyro.debugState()
        )

    /** Запас масштаба превью по зуму: 18% на 1x, +2% за каждую ступень, кап 34%. */
    private fun marginForZoom(zoom: Float): Float =
        (MARGIN + 0.02f * (zoom - 1f)).coerceIn(MARGIN, 0.34f)

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try { step() } catch (_: Throwable) {}
            handler.postDelayed(this, 16)
        }
    }

    fun isRunning(): Boolean = running

    fun start(v: View, camera: () -> Camera?, zoom: () -> Float) {
        if (running) return
        running = true
        view = v
        cameraProvider = camera
        zoomProvider = zoom
        lastNs = 0L
        yaw = 0f; pitch = 0f; slowYaw = 0f; slowPitch = 0f
        outDx = 0f; outDy = 0f; sessionTicks = 0
        ratePanEma = 0f; rateTiltEma = 0f
        try {
            // Масштаб нарастает в step() за ~0.3с — без резкого прыжка кадра.
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationX = 0f
            v.translationY = 0f
        } catch (_: Throwable) {}
        handler.post(tick)
    }

    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(tick)
        try {
            view?.let {
                it.translationX = 0f
                it.translationY = 0f
                it.scaleX = 1f
                it.scaleY = 1f
            }
        } catch (_: Throwable) {}
        view = null
        cameraProvider = null
        zoomProvider = null
    }

    private fun step() {
        val v = view ?: return
        if (v.width <= 0) return
        // Часы sensorEvent — elapsedRealtimeNanos (та же шкала, что у буфера гиро).
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        if (lastNs == 0L) { lastNs = now; return }
        val dt = ((now - lastNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
        val prevNs = lastNs
        lastNs = now
        sessionTicks++

        // Интегрируем угол ПО ВСЕМ сэмплам гиро между тиками (rotationBetween —
        // трапеция по буферу), а не latestRates*dt: мгновенная скорость шумит и
        // алиасится на 60 Гц тиках — отсюда дёрганое «туда-сюда» окна.
        val (wx, wy) = ThmcGyro.latestRates()
        val (incX, incY) = try {
            ThmcGyro.rotationBetween(prevNs, now)
        } catch (_: Throwable) { 0.0 to 0.0 }
        // Портрет: yaw(ось y) → горизонталь, pitch(ось x) → вертикаль.
        // Ландшафт (дисплей повёрнут): оси меняются местами — без свопа в
        // повороте телефона стабилизация работала не по той оси.
        val rot = try {
            (v.context as? android.app.Activity)?.windowManager?.defaultDisplay?.rotation
                ?: android.view.Surface.ROTATION_0
        } catch (_: Throwable) { android.view.Surface.ROTATION_0 }
        val (dPan, dTilt) = when (rot) {
            android.view.Surface.ROTATION_90 -> incX to incY
            android.view.Surface.ROTATION_270 -> (-incX) to (-incY)
            else -> incY to incX
        }
        yaw += dPan.toFloat()
        pitch += dTilt.toFloat()
        if (dt > 0.001f) {
            ratePanEma += ((dPan / dt).toFloat() - ratePanEma) * RATE_EMA
            rateTiltEma += ((dTilt / dt).toFloat() - rateTiltEma) * RATE_EMA
        }
        // Запас растёт с зумом: угловая дрожь на телефото даёт больше пикселей,
        // и фиксированный запас 18% упирается в кламп — компенсация насыщается.
        // На зуме 10+ превью уже́ на треть, зато стабилизация не упирается.
        val zoomNow = try {
            ((zoomProvider?.invoke() ?: 1f).coerceIn(1f, 20f))
        } catch (_: Throwable) { 1f }
        val marginDyn = marginForZoom(zoomNow)
        // Рамп масштаба на старте сессии: растягивание кадра за ~0.3с, без прыжка.
        try {
            val ramp = minOf(1f, sessionTicks / 18f)
            v.scaleX = 1f + marginDyn * ramp
            v.scaleY = 1f + marginDyn * ramp
        } catch (_: Throwable) {}
        // High-pass: медленный дрейф не должен уводить окно к краю.
        val a = (dt / TAU).coerceIn(0f, 1f)
        slowYaw += (yaw - slowYaw) * a
        slowPitch += (pitch - slowPitch) * a
        val hpYaw = yaw - slowYaw
        val hpPitch = pitch - slowPitch
        // Предсказание на задержку превью: угол через ~70мс по текущей скорости.
        val predYaw = hpYaw + ratePanEma * PREDICT_SEC
        val predPitch = hpPitch + rateTiltEma * PREDICT_SEC

        val cam = cameraProvider?.invoke() ?: return
        val zoom = zoomNow
        val focal = try {
            // Фокусное в px именно по ширине ВИДА: в портрете ширина вида —
            // это короткая сторона сенсора (physicalSize.height), в ландшафте —
            // длинная (width). ThmcAlign.focalPxGray всегда берёт width и в
            // портрете занижает focal ~на 25% — сдвиг пропорционально меньше.
            val info = androidx.camera.camera2.interop.Camera2CameraInfo.from(cam.cameraInfo)
            val fMm = info.getCameraCharacteristic(
                android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            )?.firstOrNull()
            val sensor = info.getCameraCharacteristic(
                android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE
            )
            val sideMm = if (sensor != null && fMm != null) {
                if (v.width <= v.height) sensor.height else sensor.width
            } else 0f
            if (fMm != null && sideMm > 0f) fMm.toFloat() / sideMm * v.width else v.width * 0.8f
        } catch (_: Throwable) { v.width * 0.8f }

        val maxShiftX = MAX_SHIFT_FRAC * (marginDyn / 2f) * v.width
        val maxShiftY = MAX_SHIFT_FRAC * (marginDyn / 2f) * v.height
        var dx = predYaw * focal * zoom * SIGN_X * GAIN
        var dy = predPitch * focal * zoom * SIGN_Y * GAIN
        dx = dx.coerceIn(-maxShiftX, maxShiftX)
        dy = dy.coerceIn(-maxShiftY, maxShiftY)
        // Дедбэнд + EMA: микродрожание не должно гонять окно туда-сюда.
        if (kotlin.math.abs(dx) < DEADBAND_PX) dx = 0f
        if (kotlin.math.abs(dy) < DEADBAND_PX) dy = 0f
        outDx += (dx - outDx) * SMOOTH
        outDy += (dy - outDy) * SMOOTH
        // Во время рампа масштаба окно ещё не растянуто — сдвиг не применяем,
        // иначе он упрётся в край; после рампа запас полный.
        val rampDone = sessionTicks >= 18
        v.translationX = if (rampDone) outDx else 0f
        v.translationY = if (rampDone) outDy else 0f
        dx = outDx; dy = outDy
        dbgDx = dx; dbgDy = dy; dbgFocal = focal; dbgFrames++
        val rateMag = kotlin.math.sqrt(wx * wx + wy * wy)
        if (rateMag > dbgRateMax) dbgRateMax = rateMag
        val shiftMag = kotlin.math.sqrt(dx * dx + dy * dy)
        if (shiftMag > dbgShiftMax) dbgShiftMax = shiftMag
    }
}
