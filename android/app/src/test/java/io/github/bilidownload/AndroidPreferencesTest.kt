package io.github.bilidownload

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.*
import org.junit.Test

class AndroidPreferencesTest {
    @Test fun cookieLimitCountsBytesBeforeDecoding() {
        val atLimit = "é".repeat(64 * 1024)
        assertEquals(atLimit, readCookieText(atLimit.byteInputStream()))
        val error = assertThrows(BiliException::class.java) { readCookieText((atLimit + "x").byteInputStream()) }
        assertTrue(error.message.orEmpty().contains("128 KiB"))
    }

    @Test fun darkAmberButtonAndModalScrimsRemainLegible() {
        val amber = radixScheme(true, "amber")
        assertEquals(Color(0xFFFFC53D), amber.primary)
        assertEquals(Color(0xFF211F26), amber.onPrimary)
        assertTrue((amber.primary.luminance() + 0.05f) / (amber.onPrimary.luminance() + 0.05f) > 4.5f)
        for (scale in listOf("amber", "jade", "pink", "blue")) {
            assertEquals(Color.Black, radixScheme(true, scale).scrim)
        }
    }
}
