package app.grapheneos.camera.thmc

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PSF-ядро смаза из гиро-траектории за время экспозиции (пункт 4 плана «убить смаз»).
 *
 * Путь поворота (рад) * focalPx даёт путь камеры в пикселях кадра. Растрируем
 * ломаную пути в маленькое ядро: каждый пиксель пути добавляет вес ближайшему
 * пикселю ядра, сумма нормируется к 1. Ядро центрируется по центроиду пути.
 *
 * Кап 15x15: смаз длиннее ~14px за экспозицию деконволюцией не лечится без
 * жутких артефактов — там честнее переснять кадр (burst QC это и делает).
 * Деконволюция по ядру включается только после тёмной валидации на телефоне
 * (знак осей гиро↔кадр зависит от ориентации; для прямого пути ядро от общего
 * знака не зависит, для кривого — приближение).
 *
 * Чистый Kotlin без Android — тестируется на JVM.
 */
object ThmcPsf {

    const val MAX_KERNEL = 15

    data class Kernel(val w: Int, val h: Int, val data: FloatArray) {
        fun sum(): Float = data.sum()
        /** Вес в (x,y), вне — 0. */
        operator fun get(x: Int, y: Int): Float =
            if (x in 0 until w && y in 0 until h) data[y * w + x] else 0f
    }

    /**
     * @param pathRad кумулятивная траектория поворота (рад), точки (x,y).
     * @param focalPx фокусное в пикселях целевого кадра.
     * @return ядро или null (нет пути / смаз больше капа / focal<=0).
     */
    fun buildKernel(pathRad: List<Pair<Double, Double>>, focalPx: Float): Kernel? {
        if (pathRad.size < 2 || focalPx <= 0f || focalPx.isNaN()) return null
        // Путь в пикселях, центрируем по центроиду (ядро — вокруг центра масс).
        val px = pathRad.map { (it.first * focalPx) to (it.second * focalPx) }
        var mx = 0.0; var my = 0.0
        for (p in px) { mx += p.first; my += p.second }
        mx /= px.size; my /= px.size
        val pts = px.map { (it.first - mx) to (it.second - my) }
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (p in pts) {
            minX = min(minX, p.first); maxX = max(maxX, p.first)
            minY = min(minY, p.second); maxY = max(maxY, p.second)
        }
        val w = ceil(maxX - minX).toInt() + 3 // +1 на округление, +2 паддинг
        val h = ceil(maxY - minY).toInt() + 3
        if (w > MAX_KERNEL || h > MAX_KERNEL || w < 1 || h < 1) return null
        val data = FloatArray(w * h)
        fun stamp(x: Double, y: Double) {
            val ix = (x - minX + 1.0).roundToInt().coerceIn(0, w - 1)
            val iy = (y - minY + 1.0).roundToInt().coerceIn(0, h - 1)
            data[iy * w + ix] += 1f
        }
        for (i in 1 until pts.size) {
            val (x0, y0) = pts[i - 1]
            val (x1, y1) = pts[i]
            val dx = x1 - x0; val dy = y1 - y0
            val steps = max(1, ceil(max(abs(dx), abs(dy)) * 2.0).toInt())
            for (s in 0..steps) {
                stamp(x0 + dx * s / steps, y0 + dy * s / steps)
            }
        }
        val sum = data.sum()
        if (sum <= 0f) return null
        for (i in data.indices) data[i] /= sum
        return Kernel(w, h, data)
    }

    /** Длина смаза в пикселях (размах пути * focal). 0 при пустом пути. */
    fun blurLengthPx(pathRad: List<Pair<Double, Double>>, focalPx: Float): Float {
        if (pathRad.size < 2 || focalPx <= 0f) return 0f
        var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
        for (p in pathRad) {
            minX = min(minX, p.first); maxX = max(maxX, p.first)
            minY = min(minY, p.second); maxY = max(maxY, p.second)
        }
        val dx = (maxX - minX) * focalPx
        val dy = (maxY - minY) * focalPx
        return kotlin.math.hypot(dx, dy).toFloat()
    }
}
