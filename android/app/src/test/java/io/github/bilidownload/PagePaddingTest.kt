package io.github.bilidownload

import androidx.compose.ui.unit.dp
import io.github.bilidownload.ui.components.pageListPadding
import org.junit.Assert.assertEquals
import org.junit.Test

class PagePaddingTest {
    @Test fun navigationInsetAndMeasuredBarAreEachReservedOnce() {
        assertEquals(144.dp, pageListPadding(48.dp, 84.dp).calculateBottomPadding())
        assertEquals(120.dp, pageListPadding(24.dp, 84.dp).calculateBottomPadding())
        assertEquals(96.dp, pageListPadding(0.dp, 84.dp).calculateBottomPadding())
        assertEquals(112.dp, pageListPadding(0.dp, 100.dp).calculateBottomPadding())
        assertEquals(60.dp, pageListPadding(48.dp, 0.dp).calculateBottomPadding())
    }

    @Test fun lastQueueActionsClearTheScrollButtonInBothOrientations() {
        assertEquals(154.dp, pageListPadding(0.dp, 84.dp, showScrollToTop = true).calculateBottomPadding())
        assertEquals(202.dp, pageListPadding(48.dp, 84.dp, showScrollToTop = true).calculateBottomPadding())
    }

    @Test fun homeQuickFabClearanceExtendsBottomScrollPadding() {
        assertEquals(164.dp, pageListPadding(0.dp, 84.dp, extraBottom = 68.dp).calculateBottomPadding())
        assertEquals(218.dp, pageListPadding(0.dp, 84.dp, extraBottom = 122.dp).calculateBottomPadding())
    }
}
