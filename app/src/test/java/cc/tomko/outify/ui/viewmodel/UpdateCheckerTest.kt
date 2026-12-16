package cc.tomko.outify.ui.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun `finds newer releases of this mod`() {
        assertTrue(UpdateChecker.isNewer("v2.1.0-karaoke.2", "2.1.0-karaoke.1"))
        assertTrue(UpdateChecker.isNewer("v2.1.0-karaoke.10", "2.1.0-karaoke.9"))
        assertTrue(UpdateChecker.isNewer("v2.2.0-karaoke.1", "2.1.0-karaoke.3"))
        assertFalse(UpdateChecker.isNewer("v2.1.0-karaoke.1", "2.1.0-karaoke.1"))
        assertFalse(UpdateChecker.isNewer("v2.1.0-karaoke.1", "2.1.0-karaoke.2"))
        assertFalse(UpdateChecker.isNewer("v2.0.0-karaoke.5", "2.1.0-karaoke.1"))
    }
}
