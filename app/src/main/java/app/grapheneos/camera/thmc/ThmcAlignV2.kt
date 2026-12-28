package app.grapheneos.camera.thmc

import android.graphics.Bitmap
import android.util.Log
import com.example.thundercam20.analysis.FastGray

/**
 * AlignV2: пирамидальный translation-only на Y 160px, без доворота.
 * Веб-подтверждение HDR+: constant exposure -> алайн робастный, FFT/Wiener идеал,
 * на arm64 ближайший лёгкий аналог — LK-пирамида на даунскейле + robustness.
 * Скорость: 160px + окно ±(4+gyro) вместо 320px + 5x rotateGray -> ~x20 быстрее.
 * Сигнатура как у ThmcAlign для drop-in, фолбэк — ThmcAlign.
 */
object ThmcAlignV2 {
    private const val TAG = "ThmcAlignV2"

    /**
     * Результат равнения: кадры уже скропаны до общего пересечения, rects[i] —
     * прямоугольник кадра i в координатах ИСХОДНОГО (рабочего) кадра. Нужен
     * переносу деталей с полного разрешения: там кроп надо повторить в
     * масштабе full/work. null = кроп неизвестен (фолбэк v1) — детали не переносим.
     */
    data class Aligned(val frames: List<Bitmap>, val rects: List<android.graphics.Rect>?)

    fun align(frames: List<Bitmap>, refIdx: Int, coarseRadiusFor: ((Int) -> Int)? = null): List<Bitmap> =
        alignEx(frames, refIdx, coarseRadiusFor).frames

    fun alignEx(frames: List<Bitmap>, refIdx: Int, coarseRadiusFor: ((Int) -> Int)? = null): Aligned {
        if (frames.size <= 1) {
            return Aligned(frames, frames.map { android.graphics.Rect(0, 0, it.width, it.height) })
        }
        return try {
            val t0 = System.nanoTime()
            val ref = refIdx.coerceIn(frames.indices)
            val grays0 = frames.map { FastGray.of(it, 160) }
            // Поворот между кадрами (roll за время бурста): translation-only
            // выравнивание на углу 1° даёт на углах кадра сдвиг ~35px на 12Мп —
            // гостинг по краям стека. Оцениваем угол по gray 160px перебором
            // доворота с тем же SAD-скором, применяем только при уверенном
            // выигрыше (>3%) и |угол|>0.3°, иначе кадр идёт как раньше.
            val angles = FloatArray(frames.size)
            val grays = grays0.toMutableList()
            var anyWarp = false
            for (i in frames.indices) {
                if (i == ref) continue
                val r0 = coarseRadiusFor?.invoke(i)?.coerceIn(2, 8) ?: 6
                val (a, rot) = estimateRotation(grays0[ref], grays0[i], r0)
                angles[i] = a
                grays[i] = rot
                if (kotlin.math.abs(a) > 0.3f) anyWarp = true
            }
            // Доворот полных кадров тем же обратным отображением, что и gray.
            var rotMargin = 0
            val workFrames: List<Bitmap> = if (anyWarp) {
                frames.indices.map { i ->
                    val a = angles[i]
                    if (i == ref || kotlin.math.abs(a) <= 0.3f) frames[i]
                    else {
                        val warped = warpRotate(frames[i], a)
                        if (warped != null) {
                            val rad = Math.toRadians(kotlin.math.abs(a).toDouble())
                            val m = (0.5 * kotlin.math.hypot(frames[i].width.toDouble(), frames[i].height.toDouble()) * kotlin.math.sin(rad)).toInt() + 2
                            if (m > rotMargin) rotMargin = m
                            warped
                        } else frames[i]
                    }
                }
            } else frames
            val shifts = frames.indices.map { i ->
                if (i == ref) 0 to 0
                else findShiftPyramid(grays[ref], grays[i], coarseRadiusFor?.invoke(i)?.coerceIn(2, 8) ?: 6)
            }
            // масштаб к рабочим пикселям: FastGray.of скейлит по longSide (maxSide/longSide),
            // поэтому scale = longSide/160 един для обеих осей (было width/grayW — врало в портрете).
            val longSide = maxOf(frames[ref].width, frames[ref].height).toFloat()
            val scale = longSide / 160f
            val full = frames.indices.map { i ->
                val (dx, dy) = shifts[i]
                ((dx * scale).toInt()) to ((dy * scale).toInt())
            }
            var x0 = 0; var y0 = 0
            var x1 = frames[ref].width; var y1 = frames[ref].height
            for (i in frames.indices) {
                val (dx, dy) = full[i]
                x0 = maxOf(x0, -dx); y0 = maxOf(y0, -dy)
                x1 = minOf(x1, frames[i].width - dx); y1 = minOf(y1, frames[i].height - dy)
            }
            // Довернутые кадры: треугольники углов невалидны — режем запас по краям.
            if (rotMargin > 0) { x0 += rotMargin; y0 += rotMargin; x1 -= rotMargin; y1 -= rotMargin }
            val cw = (x1 - x0) and 0xFFFFFFFE.toInt()
            val ch = (y1 - y0) and 0xFFFFFFFE.toInt()
            if (cw < 100 || ch < 100) throw Exception("drift too large: ${cw}x${ch}")
            val res = frames.indices.map { i ->
                val (dx, dy) = full[i]
                val src = workFrames[i]
                val w = minOf(cw, src.width - 2); val h = minOf(ch, src.height - 2)
                val ox = (x0 + dx).coerceIn(0, (src.width - w).coerceAtLeast(0))
                val oy = (y0 + dy).coerceIn(0, (src.height - h).coerceAtLeast(0))
                Bitmap.createBitmap(src, ox, oy, w.coerceAtLeast(2), h.coerceAtLeast(2))
            }
            // Ректы в координатах исходных кадров (тот же ox/oy, что у кропа выше).
            // Если кадр довернут, его пиксели уже не в исходных координатах —
            // ректы врать не должны: null отключает перенос деталей, кадр целый.
            val warpedAny = workFrames.indices.any { workFrames[it] !== frames[it] }
            val rects = if (warpedAny) null else frames.indices.map { i ->
                val (dx, dy) = full[i]
                val src = frames[i]
                val w = minOf(cw, src.width - 2); val h = minOf(ch, src.height - 2)
                val ox = (x0 + dx).coerceIn(0, (src.width - w).coerceAtLeast(0))
                val oy = (y0 + dy).coerceIn(0, (src.height - h).coerceAtLeast(0))
                android.graphics.Rect(ox, oy, ox + w.coerceAtLeast(2), oy + h.coerceAtLeast(2))
            }
            try { Log.i(TAG, "align ok ${(System.nanoTime() - t0) / 1_000_000}ms shifts=$full angles=${angles.joinToString(",") { "%.2f".format(it) }} margin=$rotMargin") } catch (_: Throwable) {}
            Aligned(res, rects)
        } catch (t: Throwable) {
            try { Log.w(TAG, "v2 failed, fallback to v1", t) } catch (_: Throwable) {}
            // v1 кроп тоже делает, но своих ректов не отдаёт — детали не переносим.
            Aligned(ThmcAlign.align(frames, refIdx, coarseRadiusFor), null)
        }
    }

    /** Скор пары после оптимального сдвига: SAD меньше — лучше. */
    private fun sadAtBestShift(ref: FastGray.Gray, cur: FastGray.Gray, r0: Int): Double {
        val (dx, dy) = findShiftPyramid(ref, cur, r0)
        return sad(ref, cur, mean(ref), mean(cur), dx, dy)
    }

    /**
     * Оценка доворота cur относительно ref перебором углов на gray 160px.
     * Возвращает (угол°, довернутый gray). Приёмка только если скор лучше
     * неповёрнутого больше чем на 3% — иначе (0, cur) без доворота.
     * Чистый перебор здесь осознан: гиро-буфер wz не хранит (roll вокруг
     * оптической оси не измеряется), а знак соответствия датчик↔кадр
     * зависит от ориентации — картинка не врёт.
     */
    private fun estimateRotation(
        ref: FastGray.Gray, cur: FastGray.Gray, r0: Int
    ): Pair<Float, FastGray.Gray> {
        val base = sadAtBestShift(ref, cur, r0)
        var bestA = 0f
        var bestRot = cur
        var bestScore = base
        var a = -3f
        while (a <= 3.01f) {
            if (kotlin.math.abs(a) > 0.01f) {
                val rot = rotateGray(cur, a)
                val s = sadAtBestShift(ref, rot, r0)
                if (s < bestScore) { bestScore = s; bestA = a; bestRot = rot }
            }
            a += 1f
        }
        if (bestA != 0f) {
            var b = bestA - 0.75f
            while (b <= bestA + 0.751f) {
                if (kotlin.math.abs(b) > 0.01f && kotlin.math.abs(b - bestA) > 0.01f) {
                    val rot = rotateGray(cur, b)
                    val s = sadAtBestShift(ref, rot, r0)
                    if (s < bestScore) { bestScore = s; bestA = b; bestRot = rot }
                }
                b += 0.25f
            }
        }
        if (bestA == 0f || bestScore > base * 0.97) return 0f to cur
        return bestA to bestRot
    }

    /**
     * Поворот gray обратным отображением вокруг центра:
     * dst(x,y) = src(cx + cos·dx + sin·dy, cy − sin·dx + cos·dy).
     * warpRotate полного кадра использует ровно ту же формулу (матрица ниже).
     */
    private fun rotateGray(g: FastGray.Gray, aDeg: Float): FastGray.Gray {
        val rad = Math.toRadians(aDeg.toDouble())
        val cos = kotlin.math.cos(rad).toFloat()
        val sin = kotlin.math.sin(rad).toFloat()
        val cx = (g.w - 1) / 2f
        val cy = (g.h - 1) / 2f
        val out = FloatArray(g.w * g.h)
        for (yy in 0 until g.h) {
            val dy = yy - cy
            for (xx in 0 until g.w) {
                val dx = xx - cx
                val sx = (cx + cos * dx + sin * dy).coerceIn(0f, (g.w - 1).toFloat())
                val sy = (cy - sin * dx + cos * dy).coerceIn(0f, (g.h - 1).toFloat())
                val x0 = sx.toInt(); val y0 = sy.toInt()
                val x1 = minOf(x0 + 1, g.w - 1); val y1 = minOf(y0 + 1, g.h - 1)
                val fx = sx - x0; val fy = sy - y0
                val v00 = g.y[y0 * g.w + x0]; val v10 = g.y[y0 * g.w + x1]
                val v01 = g.y[y1 * g.w + x0]; val v11 = g.y[y1 * g.w + x1]
                out[yy * g.w + xx] = (v00 * (1 - fx) + v10 * fx) * (1 - fy) + (v01 * (1 - fx) + v11 * fx) * fy
            }
        }
        return FastGray.Gray(g.w, g.h, out)
    }

    /** Доворот полного кадра OpenCV с той же обратной матрицей, что rotateGray. null при недоступности. */
    private fun warpRotate(src: Bitmap, aDeg: Float): Bitmap? {
        return try {
            com.example.thundercam20.utils.OpencvManager.init()
            if (!com.example.thundercam20.utils.OpencvManager.available) return null
            if (src.config != Bitmap.Config.ARGB_8888) return null
            val rad = Math.toRadians(aDeg.toDouble())
            val cos = kotlin.math.cos(rad)
            val sin = kotlin.math.sin(rad)
            val cx = (src.width - 1) / 2.0
            val cy = (src.height - 1) / 2.0
            val m = org.opencv.core.Mat(2, 3, org.opencv.core.CvType.CV_64F)
            val data = doubleArrayOf(
                cos, sin, cx - cos * cx - sin * cy,
                -sin, cos, cy + sin * cx - cos * cy
            )
            m.put(0, 0, *data)
            val srcMat = org.opencv.core.Mat()
            org.opencv.android.Utils.bitmapToMat(src, srcMat)
            val dstMat = org.opencv.core.Mat()
            org.opencv.imgproc.Imgproc.warpAffine(
                srcMat, dstMat, m,
                org.opencv.core.Size(src.width.toDouble(), src.height.toDouble()),
                org.opencv.imgproc.Imgproc.INTER_LINEAR,
                org.opencv.core.Core.BORDER_REPLICATE,
                org.opencv.core.Scalar(0.0, 0.0, 0.0, 0.0)
            )
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            org.opencv.android.Utils.matToBitmap(dstMat, out)
            srcMat.release(); dstMat.release(); m.release()
            out
        } catch (_: Throwable) { null }
    }

    private fun findShiftPyramid(ref: FastGray.Gray, cur: FastGray.Gray, r0: Int): Pair<Int, Int> {
        // 3 уровня: 40 -> 80 -> 160, окно сужается
        var dx = 0; var dy = 0
        // уровень 0: грубый на 1/4 (boxDown)
        val rSmall = boxDown(ref, 4); val cSmall = boxDown(cur, 4)
        val (gx, gy) = search(rSmall, cSmall, r0.coerceIn(2, 8), 0, 0)
        dx = gx * 4; dy = gy * 4
        // уровень 1-2: уточнение ±2 вокруг (x2 масштаб уже учтен грубым шагом)
        val (fx, fy) = search(ref, cur, 2, dx, dy)
        dx = fx; dy = fy
        // dead-zone ±1 — дрожь SAD на шуме
        if (kotlin.math.abs(dx) <= 1 && kotlin.math.abs(dy) <= 1) {
            val s0 = sad(ref, cur, mean(ref), mean(cur), 0, 0)
            val sb = sad(ref, cur, mean(ref), mean(cur), dx, dy)
            if (s0 <= sb * 1.02) return 0 to 0
        }
        return dx to dy
    }

    private data class G(val w: Int, val h: Int, val y: FloatArray)

    private fun boxDown(g: FastGray.Gray, f: Int): G {
        val w = (g.w / f).coerceAtLeast(1); val h = (g.h / f).coerceAtLeast(1)
        val y = FloatArray(w * h)
        for (yy in 0 until h) for (xx in 0 until w) {
            var s = 0f; var n = 0
            for (dy in 0 until f) for (dx in 0 until f) {
                val sx = xx * f + dx; val sy = yy * f + dy
                if (sx < g.w && sy < g.h) { s += g.y[sy * g.w + sx]; n++ }
            }
            y[yy * w + xx] = if (n > 0) s / n else 0f
        }
        return G(w, h, y)
    }

    private fun mean(g: FastGray.Gray): Float {
        var s = 0.0; for (v in g.y) s += v
        return if (g.y.isEmpty()) 0f else (s / g.y.size).toFloat()
    }

    private fun mean(g: G): Float {
        var s = 0.0; for (v in g.y) s += v
        return if (g.y.isEmpty()) 0f else (s / g.y.size).toFloat()
    }

    private fun search(ref: FastGray.Gray, cur: FastGray.Gray, r: Int, cx: Int, cy: Int): Pair<Int, Int> {
        val rm = mean(ref); val cm = mean(cur)
        var bx = cx; var by = cy; var best = Double.MAX_VALUE
        val maxAbs = (minOf(ref.w, ref.h) * 0.25f).toInt().coerceAtLeast(r)
        var dy = (cy - r).coerceAtLeast(-maxAbs)
        while (dy <= (cy + r).coerceAtMost(maxAbs)) {
            var dx = (cx - r).coerceAtLeast(-maxAbs)
            while (dx <= (cx + r).coerceAtMost(maxAbs)) {
                val s = sad(ref, cur, rm, cm, dx, dy)
                if (s < best) { best = s; bx = dx; by = dy }
                dx++
            }
            dy++
        }
        return bx to by
    }

    private fun search(ref: G, cur: G, r: Int, cx: Int, cy: Int): Pair<Int, Int> {
        val rm = mean(ref); val cm = mean(cur)
        var bx = cx; var by = cy; var best = Double.MAX_VALUE
        val maxAbs = (minOf(ref.w, ref.h) * 0.25f).toInt().coerceAtLeast(r)
        var dy = (cy - r).coerceAtLeast(-maxAbs)
        while (dy <= (cy + r).coerceAtMost(maxAbs)) {
            var dx = (cx - r).coerceAtLeast(-maxAbs)
            while (dx <= (cx + r).coerceAtMost(maxAbs)) {
                val s = sad(ref, cur, rm, cm, dx, dy)
                if (s < best) { best = s; bx = dx; by = dy }
                dx++
            }
            dy++
        }
        return bx to by
    }

    private fun sad(ref: FastGray.Gray, cur: FastGray.Gray, rm: Float, cm: Float, dx: Int, dy: Int): Double {
        var s = 0.0; var n = 0
        val x0 = maxOf(0, -dx); val y0 = maxOf(0, -dy)
        val x1 = minOf(ref.w, cur.w - dx); val y1 = minOf(ref.h, cur.h - dy)
        // early-exit по строкам для скорости: семплируем каждую 2-ю строку на грубом
        for (y in y0 until y1) {
            val ro = y * ref.w; val co = (y + dy) * cur.w
            for (x in x0 until x1) {
                s += kotlin.math.abs((ref.y[ro + x] - rm) - (cur.y[co + x + dx] - cm))
                n++
            }
        }
        return if (n == 0) Double.MAX_VALUE else s / n
    }

    private fun sad(ref: G, cur: G, rm: Float, cm: Float, dx: Int, dy: Int): Double {
        var s = 0.0; var n = 0
        val x0 = maxOf(0, -dx); val y0 = maxOf(0, -dy)
        val x1 = minOf(ref.w, cur.w - dx); val y1 = minOf(ref.h, cur.h - dy)
        for (y in y0 until y1) {
            val ro = y * ref.w; val co = (y + dy) * cur.w
            for (x in x0 until x1) {
                s += kotlin.math.abs((ref.y[ro + x] - rm) - (cur.y[co + x + dx] - cm))
                n++
            }
        }
        return if (n == 0) Double.MAX_VALUE else s / n
    }
}
