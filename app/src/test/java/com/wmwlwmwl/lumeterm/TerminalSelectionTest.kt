package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalSelectionTest {
    @Test
    fun normalizesReversedSelection() {
        val reversed = TerminalSelection(TerminalCell(5, 3), TerminalCell(2, 1))
        val normalized = reversed.normalized()
        assertEquals(TerminalCell(2, 1), normalized.start)
        assertEquals(TerminalCell(5, 3), normalized.end)
    }

    @Test
    fun highlightsExactColumnsAcrossRows() {
        val selection = TerminalSelection(TerminalCell(3, 1), TerminalCell(2, 3))
        assertEquals(
            listOf(
                SelectionRowRange(1, 3, 10),
                SelectionRowRange(2, 0, 10),
                SelectionRowRange(3, 0, 3),
            ),
            selection.highlightRanges(10),
        )
    }

    @Test
    fun highlightsSingleCellAndClampsToColumns() {
        val selection = TerminalSelection(TerminalCell(2, 4), TerminalCell(2, 4))
        assertEquals(listOf(SelectionRowRange(4, 2, 3)), selection.highlightRanges(5))
        val outOfRange = TerminalSelection(TerminalCell(-2, 0), TerminalCell(99, 0))
        assertEquals(listOf(SelectionRowRange(0, 0, 5)), outOfRange.highlightRanges(5))
    }

    @Test
    fun shiftsRowsWithScroll() {
        val selection = TerminalSelection(TerminalCell(1, 2), TerminalCell(4, 5))
        val shifted = selection.shiftedRows(-2)
        assertEquals(TerminalCell(1, 0), shifted.start)
        assertEquals(TerminalCell(4, 3), shifted.end)
    }

    @Test
    fun clampsSelectionToVisibleBounds() {
        val selection = TerminalSelection(TerminalCell(-3, -5), TerminalCell(99, 20))
        val clamped = selection.clamped(cols = 10, minRow = -2, maxRow = 8)
        assertEquals(TerminalCell(0, -2), clamped.start)
        assertEquals(TerminalCell(9, 8), clamped.end)
    }

    @Test
    fun checksNormalizedRowBounds() {
        val reversed = TerminalSelection(TerminalCell(5, 3), TerminalCell(2, 1))
        assertTrue(reversed.isWithinRows(1, 3))
        assertFalse(reversed.isWithinRows(2, 3))
        assertFalse(reversed.isWithinRows(1, 2))
    }

    @Test
    fun containsChecksRowAndColumnRanges() {
        val selection = TerminalSelection(TerminalCell(3, 1), TerminalCell(2, 3))
        assertTrue(selection.contains(TerminalCell(3, 1), 10))
        assertFalse(selection.contains(TerminalCell(2, 1), 10))
        assertTrue(selection.contains(TerminalCell(0, 2), 10))
        assertTrue(selection.contains(TerminalCell(2, 3), 10))
        assertFalse(selection.contains(TerminalCell(3, 3), 10))
    }

    @Test
    fun selectsWordUnderFinger() {
        val selection = wordSelectionAt("abc def", col = 5, row = 2, cols = 10)
        assertEquals(TerminalSelection(TerminalCell(4, 2), TerminalCell(6, 2)), selection)
    }

    @Test
    fun selectsWideCharactersByTerminalColumns() {
        val selection = wordSelectionAt("你好 world", col = 1, row = 0, cols = 20)
        assertEquals(TerminalSelection(TerminalCell(0, 0), TerminalCell(3, 0)), selection)
    }

    @Test
    fun returnsNullForWhitespaceOrEmptyLine() {
        assertNull(wordSelectionAt("abc def", col = 3, row = 0, cols = 10))
        assertNull(wordSelectionAt("", col = 0, row = 0, cols = 10))
    }

    @Test
    fun skipsZeroWidthCombiningMarkAfterPreviousCell() {
        assertNull(wordSelectionAt("a\u0301 b", col = 1, row = 0, cols = 10))
        assertNull(wordSelectionAt("a b", col = 1, row = 0, cols = 10))
        assertEquals(
            TerminalSelection(TerminalCell(2, 0), TerminalCell(2, 0)),
            wordSelectionAt("a\u0301 b", col = 2, row = 0, cols = 10),
        )
    }

    @Test
    fun selectsLastWordWhenTouchingPastLineEnd() {
        val selection = wordSelectionAt("abc", col = 9, row = 0, cols = 10)
        assertEquals(TerminalSelection(TerminalCell(0, 0), TerminalCell(2, 0)), selection)
    }

    @Test
    fun hitsStartAndEndHandles() {
        val selection = TerminalSelection(TerminalCell(1, 2), TerminalCell(5, 2))
        assertEquals(SelectionHandle.START, selectionHandleAt(selection, 1, 2))
        assertEquals(SelectionHandle.END, selectionHandleAt(selection, 5, 2))
        assertNull(selectionHandleAt(selection, 3, 2))
        assertEquals(SelectionHandle.END, selectionHandleAt(TerminalSelection(TerminalCell(2, 2), TerminalCell(2, 2)), 2, 2))
    }
}
