package com.tunastream.home

import org.junit.Assert.assertEquals
import org.junit.Test

/** The helper's list of windows, read the way TunaHome reads it. */
class TvControlParseTest {
    @Test fun readsTasksAndSkipsTheRest() {
        val tasks = TvControl.parseTasks(listOf(
            "WARNING: linker: something Android printed first",
            "task 20 com.android.vending 5 960 270 1920 810 true",
            "task 5 com.tunastream.home 1 0 0 1920 1080 false",
            "task x broken line",
            "ok",
        ))
        assertEquals(2, tasks.size)
        assertEquals(20, tasks[0].id)
        assertEquals("com.android.vending", tasks[0].pkg)
        assertEquals(TvControl.WINDOW, tasks[0].mode)
        assertEquals(true, tasks[0].visible)
        assertEquals(TvControl.FULL_SCREEN, tasks[1].mode)
        assertEquals(false, tasks[1].visible)
    }
}
