package app.grapheneos.camera.thmc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThmcNightTest {

    @Test fun dark_preview_is_night() {
        assertTrue(ThmcNight.isNight(0.10f))
        assertTrue(ThmcNight.isNight(0.16f))
        assertTrue(ThmcNight.isNight(0.19f))
        // Магазин/комната (0.25–0.45) — это НЕ ночь: серия там только мешала,
        // пользователь ждал секунды и получал кадр не лучше стока.
        assertFalse(ThmcNight.isNight(0.25f))
        assertFalse(ThmcNight.isNight(0.34f))
        assertFalse(ThmcNight.isNight(0.47f))
        assertFalse(ThmcNight.isNight(0.50f))
        assertFalse(ThmcNight.isNight(-1f)) // неизвестно — не ночь
        assertFalse(ThmcNight.isNight(0.0f))
    }

    @Test fun darker_scene_means_more_frames_capped_at_6() {
        // Бурст 4–6 коротких кадров (150мс): сумма света как раньше, смаз меньше.
        assertEquals(6, ThmcNight.planNight(0.05f).frames)
        assertEquals(5, ThmcNight.planNight(0.11f).frames)
        assertEquals(4, ThmcNight.planNight(0.15f).frames)
        assertEquals(4, ThmcNight.planNight(0.19f).frames)
    }

    @Test fun median_of_window() {
        repeat(5) { ThmcTrackState.pushPreviewL(0.8f) }
        assertEquals(0.8f, ThmcTrackState.medianPreviewL(), 0.001f)
    }

    @Test fun night_gating_pure_branches() {
        assertFalse(ThmcNight.shouldRunNight(0.60f)) // не ночь
        assertFalse(ThmcNight.shouldRunNight(-1f)) // неизвестно
        assertTrue(ThmcNight.shouldRunNight(0.05f)) // глубокая тьма — сразу
    }
}
