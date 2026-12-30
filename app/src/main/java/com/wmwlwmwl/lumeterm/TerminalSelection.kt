package com.wmwlwmwl.lumeterm

import kotlin.math.abs

data class TerminalCell(val col: Int, val row: Int)

data class SelectionRowRange(val row: Int, val startCol: Int, val endColExclusive: Int)

enum class SelectionHandle { START, END }

data class TerminalSelection(val start: TerminalCell, val end: TerminalCell) {
    fun normalized(): TerminalSelection {
        val startFirst = start.row < end.row || (start.row == end.row && start.col <= end.col)
        return if (startFirst) this else TerminalSelection(end, start)
    }

    fun shiftedRows(delta: Int): TerminalSelection =
        TerminalSelection(start.copy(row = start.row + delta), end.copy(row = end.row + delta))

    fun clamped(cols: Int, minRow: Int, maxRow: Int): TerminalSelection {
        if (cols <= 0 || minRow > maxRow) return this
        fun clamp(cell: TerminalCell) = TerminalCell(
            cell.col.coerceIn(0, cols - 1),
            cell.row.coerceIn(minRow, maxRow),
        )
        return TerminalSelection(clamp(start), clamp(end))
    }

    fun highlightRanges(cols: Int): List<SelectionRowRange> {
        if (cols <= 0) return emptyList()
        val ordered = normalized()
        val ranges = ArrayList<SelectionRowRange>()
        for (row in ordered.start.row..ordered.end.row) {
            val startCol = (if (row == ordered.start.row) ordered.start.col else 0).coerceIn(0, cols - 1)
            val endCol = (if (row == ordered.end.row) ordered.end.col else cols - 1).coerceIn(0, cols - 1)
            if (endCol >= startCol) ranges.add(SelectionRowRange(row, startCol, endCol + 1))
        }
        return ranges
    }

    fun isWithinRows(minRow: Int, maxRow: Int): Boolean {
        val ordered = normalized()
        return ordered.start.row >= minRow && ordered.end.row <= maxRow
    }

    fun contains(cell: TerminalCell, cols: Int): Boolean {
        if (cols <= 0) return false
        val ordered = normalized()
        if (cell.row < ordered.start.row || cell.row > ordered.end.row) return false
        val startCol = if (cell.row == ordered.start.row) ordered.start.col else 0
        val endCol = if (cell.row == ordered.end.row) ordered.end.col else cols - 1
        return cell.col in startCol..endCol
    }
}

/**
 * 手指所在位置的单词范围（空格分隔）；空白或超出文本时返回 null，由调用方退化为单格选择。
 * 返回的列是终端列，宽字符按占用列计算。
 */
fun wordSelectionAt(lineText: String, col: Int, row: Int, cols: Int): TerminalSelection? {
    if (cols <= 0 || lineText.isEmpty()) return null
    val clampedCol = col.coerceIn(0, cols - 1)
    val index = columnToStringIndex(lineText, clampedCol).coerceIn(0, lineText.length - 1)
    if (lineText[index].isWhitespace()) return null
    var start = index
    while (start > 0 && !lineText[start - 1].isWhitespace()) start--
    var end = index + 1
    while (end < lineText.length && !lineText[end].isWhitespace()) end++
    val startCol = stringIndexToColumn(lineText, start).coerceIn(0, cols - 1)
    val endCol = (stringIndexToColumn(lineText, end) - 1).coerceIn(startCol, cols - 1)
    return TerminalSelection(TerminalCell(startCol, row), TerminalCell(endCol, row))
}

fun selectionHandleAt(
    selection: TerminalSelection,
    col: Int,
    row: Int,
    colTolerance: Int = 1,
    rowTolerance: Int = 1,
): SelectionHandle? {
    val ordered = selection.normalized()
    val startHit = abs(col - ordered.start.col) <= colTolerance && abs(row - ordered.start.row) <= rowTolerance
    val endHit = abs(col - ordered.end.col) <= colTolerance && abs(row - ordered.end.row) <= rowTolerance
    return when {
        startHit && !endHit -> SelectionHandle.START
        endHit && !startHit -> SelectionHandle.END
        startHit && endHit -> SelectionHandle.END
        else -> null
    }
}
