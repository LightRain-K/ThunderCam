package app.grapheneos.camera.thmc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThmcPsfTest {

    @Test fun straight_horizontal_path_makes_horizontal_kernel() {
        // 0.01 рад * 1000px = 10px смаза по горизонтали.
        val k = ThmcPsf.buildKernel(listOf(0.0 to 0.0, 0.005 to 0.0, 0.01 to 0.0), 1000f)
        assertNotNull(k)
        k!!
        assertEquals(1f, k.sum(), 1e-4f)
        assertTrue("ширина ~10px+паддинг", k.w in 11..14)
        assertTrue("высота минимальна", k.h <= 4)
        // Центр масс по x — в середине ядра.
        var cm = 0.0; var tot = 0.0
        for (y in 0 until k.h) for (x in 0 until k.w) {
            cm += x * k[x, y]; tot += k[x, y]
        }
        assertEquals((k.w - 1) / 2.0, cm / tot, 0.6)
    }

    @Test fun still_path_is_delta_kernel() {
        val k = ThmcPsf.buildKernel(listOf(0.0 to 0.0, 0.0 to 0.0, 0.0001 to 0.0), 1000f)
        assertNotNull(k)
        assertEquals(1f, k!!.sum(), 1e-4f)
        assertTrue(k.w <= 4 && k.h <= 4)
    }

    @Test fun huge_motion_rejected() {
        // 0.05 рад * 1000 = 50px — за капом 15.
        assertNull(ThmcPsf.buildKernel(listOf(0.0 to 0.0, 0.05 to 0.0), 1000f))
    }

    @Test fun bad_inputs_rejected() {
        assertNull(ThmcPsf.buildKernel(emptyList(), 1000f))
        assertNull(ThmcPsf.buildKernel(listOf(0.0 to 0.0), 1000f))
        assertNull(ThmcPsf.buildKernel(listOf(0.0 to 0.0, 0.01 to 0.0), 0f))
    }

    @Test fun blur_length_matches_path_extent() {
        val l = ThmcPsf.blurLengthPx(listOf(0.0 to 0.0, 0.003 to 0.004), 1000f)
        assertEquals(5f, l, 0.01f)
    }
}
