package com.wmwlwmwl.lumeterm

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.Toast
import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TextStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.termux.terminal.TerminalOutput
import com.termux.view.TerminalRenderer
import kotlin.math.hypot
import kotlin.math.max

/** 单轮最多写进模拟器的字节数：约几毫秒解析量，积压时分轮处理，中间能响应输入 */
private const val DRAIN_LIMIT_BYTES = 64 * 1024

class TermuxTerminalSurface(context: Context) : View(context) {
    private var textSizePx = 20
    private var renderer = TerminalRenderer(textSizePx, Typeface.MONOSPACE)
    private val output = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) = onInput(String(data, offset, count))
        override fun titleChanged(oldTitle: String?, newTitle: String?) = Unit
        override fun onCopyTextToClipboard(text: String?) = Unit
        override fun onPasteTextFromClipboard() = Unit
        override fun onBell() = Unit
        override fun onColorsChanged() = invalidate()
    }
    private val client = LuminTerminalSessionClient { invalidate() }

    var onInput: (String) -> Unit = {}
    var onResize: (Int, Int) -> Unit = { _, _ -> }
    var onTap: () -> Unit = {}
    var onSaveTranscript: (String, String) -> Unit = { _, _ -> }
    var sessionHost: String = "terminal"
    var isSessionReady: Boolean = false
    private var emulator: TerminalEmulator? = null
    private var topRow = 0
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private enum class SelectionBarAction { COPY, PASTE, SELECT_ALL, MORE }
    private var selectionMode = false
    private var selection: TerminalSelection? = null
    private var selectionAnchor: TerminalCell? = null
    private var draggingHandle: SelectionHandle? = null
    private var selectionDragMoved = false
    private var pendingOutsideSelection = false
    private var pendingInsideTap = false
    private var barPressedAction: SelectionBarAction? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var autoScrollRunnable: Runnable? = null
    private var longPressRunnable: Runnable? = null
    private var longPressWord: TerminalSelection? = null
    private var handleFixedCell: TerminalCell? = null
    private var handleOffset: TerminalCell? = null
    private var selectionScreen: TerminalBuffer? = null
    private val selectionBarRects = HashMap<SelectionBarAction, RectF>()
    /** 选择文本对话框打开时：冻结自动滚到底，且对话框只用打开瞬间的快照 */
    private var selectTextDialogOpen = false
    /** 原生 AlertDialog 会钉住 View/Context；页面销毁前必须全部 dismiss */
    private val activeDialogs = ArrayList<AlertDialog>()
    private val pending = ArrayList<ByteArray>()
    /** 待应用的行列：键盘动画期间只记不重排，见 onSizeChanged */
    private var pendingResize: Pair<Int, Int>? = null
    /** WINCH 后全屏程序会先清屏再分批重画；短暂抑制中间帧，只显示完成后的帧。 */
    private var resizeRedrawPending = false
    /** 抑制重画时保留的上一帧；不能只 return，否则 View 会先被系统清成背景色。 */
    private var resizeSnapshot: Bitmap? = null
    /** 复用上一块快照：键盘动画结束后尺寸不变时不必每帧新建/回收整屏 Bitmap */
    private var snapshotPool: Bitmap? = null
    private var resizeStartedAtMs = 0L
    private var resizeOutputBytes = 0
    private var resizeOutputChunks = 0
    private fun releaseResize(reason: String) {
        val elapsed = if (resizeStartedAtMs == 0L) 0L else System.currentTimeMillis() - resizeStartedAtMs
        AppLog.d("Term", "resize redraw release reason=$reason elapsed=${elapsed}ms outputBytes=$resizeOutputBytes chunks=$resizeOutputChunks")
        resizeRedrawPending = false
        snapshotPool = resizeSnapshot
        resizeSnapshot = null
        resizeStartedAtMs = 0L
        resizeOutputBytes = 0
        resizeOutputChunks = 0
        removeCallbacks(drawAfterResize)
        removeCallbacks(forceResizeRelease)
        invalidate()
    }
    private val drawAfterResize = Runnable { releaseResize("quiet") }
    private val forceResizeRelease = Runnable { releaseResize("timeout") }
    private val applyResize = Runnable {
        val target = pendingResize
        pendingResize = null
        val current = emulator
        if (target != null && current != null) {
            val (columns, rows) = target
            if (current.mColumns != columns || current.mRows != rows) {
                // 先把当前完整画面保存下来。仅在 onDraw 里 return 会留下系统清屏后的黑帧，
                // 所以看起来仍会闪；保存上一帧才能真正做到无缝替换。
                if (width > 0 && height > 0) {
                    val snapshot = (snapshotPool ?: resizeSnapshot)?.takeIf { !it.isRecycled && it.width == width && it.height == height }
                        ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    val snapshotCanvas = Canvas(snapshot)
                    snapshotCanvas.drawColor(surfaceBackgroundColor)
                    renderer.render(current, snapshotCanvas, topRow, -1, -1, -1, -1)
                    resizeSnapshot = snapshot
                }
                if (selectionMode) exitSelectionMode()
                resizeRedrawPending = true
                resizeStartedAtMs = System.currentTimeMillis()
                resizeOutputBytes = 0
                resizeOutputChunks = 0
                AppLog.d("Term", "resize redraw hold ${current.mColumns}x${current.mRows}->${columns}x$rows")
                removeCallbacks(drawAfterResize)
                removeCallbacks(forceResizeRelease)
                // 远端 WINCH 由 SSH 层异步发送，网络/线程调度可能晚于本地 resize；
                // 初始阶段不能按“无输出”立即释放，否则会在 WINCH 到达前闪回旧图。
                postDelayed(drawAfterResize, 600)
                postDelayed(forceResizeRelease, 1200)
                current.resize(columns, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing)
                clampTopRow(current)
                linksDirty = true
                onResize(columns, rows)
            }
        }
    }
    private val tapSlopPx = 24f * resources.displayMetrics.density
    // Defaults match LuminDarkPalette terminal tokens until setSurfaceColors() runs.
    private var surfaceBackgroundColor: Int = Color.rgb(10, 14, 20)
    private var defaultForegroundColor: Int = Color.rgb(234, 240, 247)
    private var defaultCursorColor: Int = Color.rgb(77, 158, 255)
    private val selectionPaint = Paint().apply { color = Color.argb(120, 46, 125, 91) }
    private val selectionHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 140, 106) }
    private val selectionBarBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(250, 245, 245, 245) }
    private val selectionBarTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(30, 30, 30)
        textAlign = Paint.Align.CENTER
        textSize = 12f * resources.displayMetrics.density
    }
    // 链接高亮：只画细下划线，不铺底（铺底会挡字）
    private val linkUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(77, 158, 255)
        strokeWidth = 1.25f * resources.displayMetrics.density
        style = Paint.Style.STROKE
    }
    /** 链接扫描结果缓存：输出/滚动/改尺寸/改字号才失效，onDraw 每帧不再重算 */
    private data class CachedLink(val visRow: Int, val col0: Int, val col1: Int)
    private val cachedLinks = ArrayList<CachedLink>()
    private var linksDirty = true

    init {
        isFocusable = false
        isFocusableInTouchMode = false
    }

    fun setSurfaceColors(background: Int, foreground: Int, cursor: Int) {
        surfaceBackgroundColor = background
        defaultForegroundColor = foreground
        defaultCursorColor = cursor
        applyDefaultColors()
        invalidate()
    }

    private fun trackDialog(dialog: AlertDialog): AlertDialog {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        return dialog
    }

    /** Compose 页面 dispose / 会话切换时调用，避免原生对话框泄漏 Activity */
    fun dismissUiDialogs() {
        selectTextDialogOpen = false
        exitSelectionMode()
        activeDialogs.toList().forEach { runCatching { it.dismiss() } }
        activeDialogs.clear()
    }

    private fun applyDefaultColors() {
        val colors = emulator?.mColors?.mCurrentColors ?: return
        colors[TextStyle.COLOR_INDEX_BACKGROUND] = surfaceBackgroundColor
        colors[TextStyle.COLOR_INDEX_FOREGROUND] = defaultForegroundColor
        colors[TextStyle.COLOR_INDEX_CURSOR] = defaultCursorColor
    }

    /** 用户字号档位 1–30，按 density 转像素（上限 96），保证 13–30 可继续放大。 */
    fun setFontSize(fontSize: Int) {
        val level = fontSize.coerceIn(1, 30)
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val nextSizePx = (level * density).toInt().coerceIn(1, 96)
        // AndroidView 的 update 每次重组都会调这里（终端一有输出就重组）。字号没变还往下走，
        // 会撤掉 onSizeChanged 的防抖并按动画中途的 height 立即重排 —— 键盘动画期间画面因此抖。
        if (nextSizePx == textSizePx && emulator != null) return
        textSizePx = nextSizePx
        renderer = TerminalRenderer(textSizePx, Typeface.MONOSPACE)
        val current = emulator
        if (current == null) {
            requestLayout()
        } else {
            if (selectionMode) exitSelectionMode()
            // 改字号是单次操作（非动画），立即生效更跟手；
            // 但要丢掉待处理的防抖，否则旧行列会把这次覆盖回去
            removeCallbacks(applyResize)
            pendingResize = null
            val columns = max(20, (width / renderer.fontWidth).toInt())
            val rows = max(5, height / renderer.fontLineSpacing)
            current.resize(columns, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing)
            clampTopRow(current)
            linksDirty = true
            onResize(columns, rows)
            invalidate()
        }
    }

    fun append(data: ByteArray) {
        enqueue(data)
    }

    /**
     * 主线程：立即写入模拟器（未初始化时进 pending）。历史补放走这里，
     * 保证随后的清屏/复制/导出看到完整缓冲，不因队列未消费而丢内容或重显。
     */
    fun appendImmediate(batch: Collection<ByteArray>) {
        writeBatch(batch)
    }

    /** 读线程侧：攒批直到主线程取走。只在队列由空变非空时 post 一次，避免每 32KB 一块刷爆主线程。 */
    private val inbound = ArrayDeque<ByteArray>()
    private val inboundLock = Any()
    private var drainScheduled = false
    private val drainRunnable = Runnable { drainPendingNow(DRAIN_LIMIT_BYTES) }

    /**
     * 把已入队未提交的块写进模拟器。limitBytes 为单轮上限：积压时按上限分轮，轮间让出主线程，
     * 否则远端持续高速输出时触摸/返回/Ctrl-C 要等整批解析完。菜单操作传默认值，一次排空。
     */
    private fun drainPendingNow(limitBytes: Int = Int.MAX_VALUE) {
        val batch: ArrayList<ByteArray>
        val more: Boolean
        synchronized(inboundLock) {
            batch = ArrayList() // 不按 inbound.size 预分配：分轮时每轮都按全部积压量分配，总量随积压量平方增长
            var bytes = 0
            while (inbound.isNotEmpty() && bytes < limitBytes) {
                val chunk = inbound.removeFirst()
                batch.add(chunk)
                bytes += chunk.size
            }
            more = inbound.isNotEmpty()
            drainScheduled = more
        }
        if (batch.isNotEmpty()) writeBatch(batch)
        if (more) post(drainRunnable)
    }

    private fun clampTopRow(current: TerminalEmulator) {
        val activeRows = current.screen.activeTranscriptRows
        topRow = topRow.coerceIn(-activeRows, 0)
    }

    private fun writeBatch(batch: Collection<ByteArray>) {
        val current = emulator
        if (current == null) {
            pending.addAll(batch)
            return
        }
        val activeRowsBefore = current.screen.activeTranscriptRows
        for (data in batch) {
            current.append(data, data.size)
            if (resizeRedrawPending) {
                resizeOutputBytes += data.size
                resizeOutputChunks++
            }
        }
        val activeRowsAfter = current.screen.activeTranscriptRows
        linksDirty = true
        val scrollDelta = current.getScrollCounter()
        if (scrollDelta != 0) current.clearScrollCounter()
        if (selectionMode && selectionScreen !== current.screen) {
            exitSelectionMode()
        }
        val activeSelection = selection
        if (selectionMode && activeSelection != null && scrollDelta != 0) {
            val fullScrollRows = activeRowsAfter - activeRowsBefore
            if (fullScrollRows <= 0 || fullScrollRows != scrollDelta) {
                // DECSTBM 局部滚动或历史已满时无法确认全屏位移，取消选区避免复制错行
                exitSelectionMode()
            } else {
                val minRow = -activeRowsAfter
                val maxRow = current.mRows - 1
                val shifted = activeSelection.shiftedRows(-scrollDelta)
                val shiftedAnchor = selectionAnchor?.let { it.copy(row = it.row - scrollDelta) }
                val shiftedWord = longPressWord?.shiftedRows(-scrollDelta)
                val shiftedFixed = handleFixedCell?.let { it.copy(row = it.row - scrollDelta) }
                val invalid = !shifted.isWithinRows(minRow, maxRow) ||
                    (shiftedAnchor != null && shiftedAnchor.row !in minRow..maxRow) ||
                    (shiftedWord != null && !shiftedWord.isWithinRows(minRow, maxRow)) ||
                    (shiftedFixed != null && shiftedFixed.row !in minRow..maxRow)
                if (invalid) {
                    exitSelectionMode()
                } else {
                    selection = shifted
                    selectionAnchor = shiftedAnchor
                    longPressWord = shiftedWord
                    handleFixedCell = shiftedFixed
                    topRow = (topRow - scrollDelta).coerceIn(minRow, 0)
                }
            }
        } else if (!selectionMode && !selectTextDialogOpen) {
            topRow = 0
        }
        clampTopRow(current)
        val currentSelection = selection
        if (selectionMode && currentSelection != null) {
            val minRow = -current.screen.activeTranscriptRows
            val maxRow = current.mRows - 1
            val invalid = !currentSelection.isWithinRows(minRow, maxRow) ||
                (selectionAnchor?.row?.let { it !in minRow..maxRow } == true) ||
                (longPressWord?.isWithinRows(minRow, maxRow) == false) ||
                (handleFixedCell?.row?.let { it !in minRow..maxRow } == true)
            if (invalid) exitSelectionMode()
        }
        if (resizeRedrawPending) {
            // 初始等待 600ms；之后每批输出后再等 150ms。
            // 600ms 覆盖 SSH WINCH 异步发送的延迟，避免远端尚未收到 WINCH 就提前显示旧缓冲区。
            removeCallbacks(drawAfterResize)
            postDelayed(drawAfterResize, 150)
        } else {
            postInvalidate()
        }
    }

    private fun enqueue(data: ByteArray) {
        val shouldPost = synchronized(inboundLock) {
            inbound.addLast(data)
            if (drainScheduled) false else {
                drainScheduled = true
                true
            }
        }
        if (shouldPost) post(drainRunnable)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val columns = max(20, (w / renderer.fontWidth).toInt())
        val rows = max(5, h / renderer.fontLineSpacing)
        val current = emulator
        if (current == null) {
            emulator = TerminalEmulator(output, columns, rows, renderer.fontWidth.toInt(), renderer.fontLineSpacing, 4000, client)
            applyDefaultColors()
            pending.forEach { emulator?.append(it, it.size) }
            pending.clear()
            onResize(columns, rows)
            return
        }
        if (current.mColumns == columns && current.mRows == rows) {
            // 已经是目标尺寸：连带撤掉在途的旧任务，否则它会把缓冲区改回错的行列
            removeCallbacks(applyResize)
            pendingResize = null
            return
        }
        // 键盘动画每帧都会走到这里（实测一轮 14 次）。逐帧 resize 会把备用屏幕（nano 等）
        // 的内容反复重排揉花，故动画期间不动缓冲区，等尺寸稳定后只重排一次并通知远端。
        pendingResize = columns to rows
        removeCallbacks(applyResize)
        // 帧间隔实测 15–66ms，100ms 足够合成一轮动画
        postDelayed(applyResize, 100)
    }

    override fun onDetachedFromWindow() {
        stopAutoScroll()
        cancelPendingLongPress()
        selectionMode = false
        selectionScreen = null
        selectionBarRects.clear()
        removeCallbacks(applyResize)
        removeCallbacks(drawAfterResize)
        removeCallbacks(forceResizeRelease)
        pendingResize = null
        resizeRedrawPending = false
        resizeSnapshot?.recycle()
        resizeSnapshot = null
        snapshotPool?.recycle()
        snapshotPool = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        if (resizeRedrawPending) {
            resizeSnapshot?.let { canvas.drawBitmap(it, 0f, 0f, null) }
            return
        }
        canvas.drawColor(surfaceBackgroundColor)
        val current = emulator ?: return
        clampTopRow(current)
        renderer.render(current, canvas, topRow, -1, -1, -1, -1)
        drawLinkHighlights(canvas, current)
        drawSelection(canvas)
        drawSelectionHandles(canvas)
        drawSelectionBar(canvas)
    }

    /**
     * 当前输入逻辑行起始（含 wrap 的上键历史）。该行及之后不识别链接，
     * 只有已经滚到输出区的内容才可点/高亮。
     */
    private fun inputStartRow(emulator: TerminalEmulator): Int {
        val screen = emulator.screen
        var row = emulator.cursorRow
        while (row > 0) {
            // 上一行若换行续写，则仍属当前输入
            if (!screen.getLineWrap(row - 1)) break
            row--
        }
        return row
    }

    private fun lineTextAt(screen: com.termux.terminal.TerminalBuffer, cols: Int, row: Int): String =
        screen.getSelectedText(0, row, cols - 1, row, false, false).orEmpty()

    private fun logicalParts(
        screen: com.termux.terminal.TerminalBuffer,
        cols: Int,
        hintRow: Int,
        minRow: Int,
        maxRow: Int,
    ): LogicalLineParts = expandLogicalLine(
        startHintRow = hintRow,
        maxRow = maxRow,
        minRow = minRow,
        isWrapAt = { r -> screen.getLineWrap(r) },
        lineText = { r -> lineTextAt(screen, cols, r) },
    )

    /**
     * 可见行扫描 URL，只画下划线（不铺底）。
     * wrap 续行拼成逻辑行再匹配，换行 URL 完整高亮/可点。
     */
    private fun drawLinkHighlights(canvas: Canvas, emulator: TerminalEmulator) {
        val fontWidth = renderer.fontWidth
        val step = renderer.fontLineSpacing.toFloat()
        if (step <= 0f) return
        if (linksDirty) {
            linksDirty = false
            cachedLinks.clear()
            val screen = emulator.screen
            val cols = emulator.mColumns
            val rows = emulator.mRows
            val skipFrom = inputStartRow(emulator)
            val minRow = topRow
            val maxRow = topRow + rows - 1
            val drawn = HashSet<String>()
            var i = 0
            while (i < rows) {
                val row = topRow + i
                if (row >= skipFrom) break
                // 续行交给逻辑行起点处理，避免重复
                if (row > minRow && screen.getLineWrap(row - 1)) {
                    i++
                    continue
                }
                val parts = logicalParts(screen, cols, row, minRow, maxOf(maxRow, skipFrom - 1))
                val spans = findTerminalUrlSpans(parts.joined)
                for (span in spans) {
                    val id = "${parts.startRow}:${span.start}-${span.end}:${span.url}"
                    if (!drawn.add(id)) continue
                    // 按逻辑行分段画每条物理行的下划线
                    var cursor = 0
                    parts.texts.forEachIndexed { segIdx, text ->
                        val segStart = cursor
                        val segEnd = cursor + text.length
                        cursor = segEnd
                        if (span.end <= segStart || span.start >= segEnd) return@forEachIndexed
                        val physRow = parts.startRow + segIdx
                        val vis = physRow - topRow
                        if (vis < 0 || vis >= rows || physRow >= skipFrom) return@forEachIndexed
                        // span 是字符串下标；中文等宽字符占 2 列，必须映射到终端列再乘 fontWidth
                        val localStart = (span.start - segStart).coerceAtLeast(0)
                        val localEnd = (span.end - segStart).coerceAtMost(text.length)
                        if (localEnd <= localStart) return@forEachIndexed
                        val col0 = stringIndexToColumn(text, localStart)
                        val col1 = stringIndexToColumn(text, localEnd)
                        if (col1 > col0) cachedLinks.add(CachedLink(vis, col0, col1))
                    }
                }
                i += parts.texts.size.coerceAtLeast(1)
            }
        }
        val gap = (3.5f * resources.displayMetrics.density).coerceAtMost(step * 0.3f)
        for (link in cachedLinks) {
            val underlineY = (link.visRow + 1) * step + gap
            canvas.drawLine(link.col0 * fontWidth, underlineY, link.col1 * fontWidth, underlineY, linkUnderlinePaint)
        }
    }

    private fun drawSelection(canvas: Canvas) {
        val current = emulator ?: return
        val selected = selection?.normalized() ?: return
        val step = renderer.fontLineSpacing.toFloat()
        val fontWidth = renderer.fontWidth
        if (step <= 0f || fontWidth <= 0f) return
        for (range in selected.highlightRanges(current.mColumns)) {
            val visRow = range.row - topRow
            if (visRow < 0 || visRow >= current.mRows) continue
            val y = visRow * step
            canvas.drawRect(range.startCol * fontWidth, y, range.endColExclusive * fontWidth, y + step, selectionPaint)
        }
    }

    private fun drawSelectionHandles(canvas: Canvas) {
        val selected = selection?.normalized() ?: return
        val radius = 7f * resources.displayMetrics.density
        val start = handleCenter(selected.start, isEnd = false)
        val end = handleCenter(selected.end, isEnd = true)
        canvas.drawCircle(start.first, start.second, radius, selectionHandlePaint)
        canvas.drawCircle(end.first, end.second, radius, selectionHandlePaint)
    }

    private fun handleCenter(cell: TerminalCell, isEnd: Boolean): Pair<Float, Float> {
        val current = emulator ?: return 0f to 0f
        val step = renderer.fontLineSpacing.toFloat()
        val fontWidth = renderer.fontWidth
        val visRow = (cell.row - topRow).coerceIn(0, max(0, current.mRows - 1))
        val x = if (isEnd) (cell.col + 1) * fontWidth else cell.col * fontWidth
        val y = if (isEnd) (visRow + 1) * step else visRow * step
        return x.coerceIn(0f, width.toFloat()) to y.coerceIn(0f, height.toFloat())
    }

    private fun drawSelectionBar(canvas: Canvas) {
        selectionBarRects.clear()
        if (!selectionMode) return
        val density = resources.displayMetrics.density
        val selected = selection?.normalized() ?: return
        val toolbarHeight = 44f * density
        val gap = 12f * density
        val margin = 8f * density
        val widths = listOf(64f, 64f, 84f, 44f)
        val toolbarWidth = (widths.sum() + 16f) * density
        val start = handleCenter(selected.start, isEnd = false)
        val end = handleCenter(selected.end, isEnd = true)
        var top = minOf(start.second, end.second) - toolbarHeight - gap
        if (top < margin) top = maxOf(start.second, end.second) + gap
        top = top.coerceIn(margin, (height - toolbarHeight - margin).coerceAtLeast(margin))
        val left = ((width - toolbarWidth) / 2f).coerceIn(margin, (width - toolbarWidth - margin).coerceAtLeast(margin))
        val toolbarRect = RectF(left, top, left + toolbarWidth, top + toolbarHeight)
        canvas.drawRoundRect(toolbarRect, 10f * density, 10f * density, selectionBarBgPaint)
        val baseline = top + toolbarHeight / 2f - (selectionBarTextPaint.ascent() + selectionBarTextPaint.descent()) / 2f
        val actions = listOf(
            SelectionBarAction.COPY to R.string.copy,
            SelectionBarAction.PASTE to R.string.paste,
            SelectionBarAction.SELECT_ALL to R.string.terminal_select_all,
            SelectionBarAction.MORE to R.string.more,
        )
        var x = left + 8f * density
        actions.forEachIndexed { index, (action, labelId) ->
            val widthPx = widths[index] * density
            val rect = RectF(x, top, x + widthPx, top + toolbarHeight)
            selectionBarRects[action] = rect
            canvas.drawText(context.getString(labelId), rect.centerX(), baseline, selectionBarTextPaint)
            x += widthPx
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER -> onInput("\r")
            KeyEvent.KEYCODE_DEL -> onInput("\u007F")
            KeyEvent.KEYCODE_DPAD_UP -> onInput("\u001B[A")
            KeyEvent.KEYCODE_DPAD_DOWN -> onInput("\u001B[B")
            KeyEvent.KEYCODE_DPAD_LEFT -> onInput("\u001B[D")
            KeyEvent.KEYCODE_DPAD_RIGHT -> onInput("\u001B[C")
            else -> event.unicodeChar.takeIf { it != 0 }?.toChar()?.toString()?.let(onInput) ?: return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun performLongClick(): Boolean {
        if (!isSessionReady) return false
        super.performLongClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val items = intArrayOf(
            R.string.copy_whole_session,
            R.string.paste,
            R.string.save_transcript,
            R.string.share_transcript,
            R.string.keep_screen_on,
            R.string.clear,
        )
        trackDialog(
            AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.terminal))
                .setItems(items.map(context::getString).toTypedArray()) { _, which ->
                    when (which) {
                        0 -> showCopyWholeSessionDialog(clipboard)
                        1 -> {
                            val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (text.isNotEmpty()) onInput(text)
                        }
                        2 -> saveTranscriptToFile()
                        3 -> shareTranscript()
                        4 -> keepScreenOn = !keepScreenOn
                        5 -> clearTerminalScreen()
                    }
                }
                .show()
        )
        return true
    }

    private fun clearTerminalScreen() {
        val current = emulator ?: return
        if (selectionMode) exitSelectionMode()
        drainPendingNow()
        current.screen.clearTranscript()
        val clearSequence = "\u001B[H\u001B[2J\u001B[3J".toByteArray()
        current.append(clearSequence, clearSequence.size)
        topRow = 0
        linksDirty = true
        invalidate()
    }

    private fun saveTranscriptToFile() {
        drainPendingNow()
        val text = emulator?.screen?.getTranscriptText().orEmpty()
        val timestamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())
        val fileName = "${sessionHost}_${timestamp}.txt"
        onSaveTranscript(fileName, text)
    }

    /**
     * 复制整个会话：高度贴内容；宽尽量贴屏；字号略小于终端，避免框比终端窄时过早折行。
     */
    private fun showCopyWholeSessionDialog(clipboard: ClipboardManager?) {
        drainPendingNow()
        val snapshot = emulator?.screen?.getTranscriptText().orEmpty()
        selectTextDialogOpen = true

        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val screenH = resources.displayMetrics.heightPixels
        val screenW = resources.displayMetrics.widthPixels
        // 左右只留 8dp，尽量接近终端可视宽
        val dialogW = (screenW - (8 * density).toInt()).coerceAtLeast(1)
        val padH = (6 * density).toInt()
        val padTop = (6 * density).toInt()
        val chromeH = (120 * density).toInt()
        val contentMax = (screenH - chromeH - (12 * density).toInt()).coerceAtLeast((screenH * 0.6f).toInt())
        // 框比终端窄一点时，同字号会更早折行 → 略缩小字号，让每行更接近终端观感
        val dialogTextPx = (textSizePx * 0.88f).coerceAtLeast(12f)
        // 底部多留约 1 行高，避免滚到末尾时最后一行贴边/被裁切
        val padBottom = (dialogTextPx + 8f * density).toInt()

        val editText = EditText(context).apply {
            setText(snapshot)
            setSelectAllOnFocus(false)
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dialogTextPx)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(padH, padTop, padH, padBottom)
            isVerticalScrollBarEnabled = false
            minLines = 1
            maxLines = Integer.MAX_VALUE
            minimumHeight = 0
            setMinHeight(0)
            includeFontPadding = false
            setHorizontallyScrolling(false)
            val end = text?.length ?: 0
            if (end > 0) setSelection(end)
        }

        val scroll = android.widget.ScrollView(context).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = true
            setPadding(0, 0, 0, 0)
            addView(
                editText,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
            addView(
                scroll,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.select_text))
            .setView(container)
            .setNegativeButton(context.getString(R.string.cancel), null)
            .setPositiveButton(context.getString(R.string.copy)) { _, _ ->
                val selected = editText.selectionStart.takeIf { it >= 0 }?.let { start ->
                    val end = editText.selectionEnd
                    if (end > start) editText.text.substring(start, end) else null
                }
                clipboard?.setPrimaryClip(
                    ClipData.newPlainText("terminal", selected ?: editText.text.toString()),
                )
            }
            .create()

        fun scrollToEnd() {
            val child = scroll.getChildAt(0) ?: return
            val y = (child.height - scroll.height + scroll.paddingBottom).coerceAtLeast(0)
            scroll.scrollTo(0, y)
        }

        fun fitHeightOnce(thenScrollEnd: Boolean) {
            val width = scroll.width.takeIf { it > 0 } ?: dialogW
            editText.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(width.coerceAtLeast(1), android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
            )
            val needed = editText.measuredHeight.coerceAtMost(contentMax).coerceAtLeast(1)
            val lp = scroll.layoutParams
            if (lp.height != needed) {
                lp.height = needed
                scroll.layoutParams = lp
            }
            if (thenScrollEnd) {
                // 高度应用后再滚到底，避免 fullScroll 时高度还是旧的
                scroll.post { scrollToEnd() }
            }
        }

        val fitAgain = Runnable { fitHeightOnce(thenScrollEnd = true) }
        val scrollEnd = Runnable { scrollToEnd() }

        trackDialog(dialog)
        dialog.setOnDismissListener {
            selectTextDialogOpen = false
            activeDialogs.remove(dialog)
            scroll.removeCallbacks(fitAgain)
            scroll.removeCallbacks(scrollEnd)
        }
        dialog.show()
        dialog.window?.setLayout(dialogW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        // 去掉 Material 默认 customView 左右大间距，否则有效内容区又窄一截
        (container.parent as? android.view.View)?.setPadding(0, 0, 0, 0)
        dialog.findViewById<android.view.View>(android.R.id.custom)?.setPadding(0, 0, 0, 0)
        (dialog.findViewById<android.view.View>(android.R.id.custom)?.parent as? android.view.View)
            ?.setPadding(0, 0, 0, 0)

        scroll.post { fitHeightOnce(thenScrollEnd = true) }
        scroll.postDelayed(fitAgain, 48)
        scroll.postDelayed(scrollEnd, 100)
    }

    private fun shareTranscript() {
        drainPendingNow()
        val text = emulator?.screen?.getTranscriptText() ?: ""
        context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                },
                context.getString(R.string.share_transcript),
            )
        )
    }

    private fun scheduleLongPress() {
        cancelPendingLongPress()
        val runnable = Runnable {
            longPressRunnable = null
            if (!isSessionReady || selectionMode) return@Runnable
            val current = emulator ?: return@Runnable
            val cell = positionFromTouch(downX, downY)
            val word = wordSelectionAtCell(cell) ?: TerminalSelection(cell, cell)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            selectionMode = true
            selection = word
            selectionScreen = current.screen
            selectionAnchor = null
            draggingHandle = null
            selectionDragMoved = true
            pendingOutsideSelection = false
            pendingInsideTap = false
            barPressedAction = null
            longPressWord = word
            current.clearScrollCounter()
            invalidate()
        }
        longPressRunnable = runnable
        postDelayed(runnable, 500)
    }

    private fun cancelPendingLongPress() {
        longPressRunnable?.let { removeCallbacks(it) }
        longPressRunnable = null
    }

    private fun positionFromTouch(event: MotionEvent): TerminalCell = positionFromTouch(event.x, event.y)

    private fun positionFromTouchRaw(x: Float, y: Float): TerminalCell {
        val fontWidth = renderer.fontWidth.coerceAtLeast(1f)
        val step = renderer.fontLineSpacing.toFloat().coerceAtLeast(1f)
        return TerminalCell((x / fontWidth).toInt(), topRow + (y / step).toInt())
    }

    private fun positionFromTouch(x: Float, y: Float): TerminalCell {
        val current = emulator ?: return TerminalCell(0, 0)
        val raw = positionFromTouchRaw(x, y)
        val col = raw.col.coerceIn(0, max(0, current.mColumns - 1))
        val row = raw.row.coerceIn(topRow, topRow + max(0, current.mRows - 1))
        return TerminalCell(col, row)
    }

    private fun handleCellFromTouch(event: MotionEvent): TerminalCell = handleCellFromTouch(event.x, event.y)

    private fun handleCellFromTouch(x: Float, y: Float): TerminalCell {
        val current = emulator ?: return TerminalCell(0, 0)
        val raw = positionFromTouchRaw(x, y)
        val offset = handleOffset ?: TerminalCell(0, 0)
        val col = (raw.col + offset.col).coerceIn(0, max(0, current.mColumns - 1))
        val row = (raw.row + offset.row).coerceIn(topRow, topRow + max(0, current.mRows - 1))
        return TerminalCell(col, row)
    }

    private fun selectionBarActionAt(x: Float, y: Float): SelectionBarAction? =
        selectionBarRects.entries.firstOrNull { it.value.contains(x, y) }?.key

    private fun wordSelectionAtCell(cell: TerminalCell): TerminalSelection? {
        val current = emulator ?: return null
        val line = lineTextAt(current.screen, current.mColumns, cell.row)
        return wordSelectionAt(line, cell.col, cell.row, current.mColumns)
    }

    private fun updateSelectionHandle(cell: TerminalCell) {
        val current = selection ?: return
        val ordered = current.normalized()
        val fixed = handleFixedCell ?: if (draggingHandle == SelectionHandle.START) ordered.end else ordered.start
        selection = when (draggingHandle) {
            SelectionHandle.START -> TerminalSelection(cell, fixed)
            SelectionHandle.END -> TerminalSelection(fixed, cell)
            null -> current
        }
    }

    private fun hitSelectionHandle(event: MotionEvent): SelectionHandle? {
        val current = selection ?: return null
        val fontWidth = renderer.fontWidth.coerceAtLeast(1f)
        val step = renderer.fontLineSpacing.toFloat().coerceAtLeast(1f)
        val touchCol = (event.x / fontWidth).toInt()
        val touchRow = topRow + (event.y / step).toInt()
        val hitRadius = 20f * resources.displayMetrics.density
        val ordered = current.normalized()
        val start = handleCenter(ordered.start, isEnd = false)
        val end = handleCenter(ordered.end, isEnd = true)
        val startHit = hypot(event.x - start.first, event.y - start.second) <= hitRadius
        val endHit = hypot(event.x - end.first, event.y - end.second) <= hitRadius
        if (startHit || endHit) {
            return if (startHit && !endHit) SelectionHandle.START else SelectionHandle.END
        }
        val colTolerance = max(1, (hitRadius / fontWidth).toInt())
        val rowTolerance = max(1, (hitRadius / step).toInt())
        return selectionHandleAt(current, touchCol, touchRow, colTolerance, rowTolerance)
    }

    private fun startAutoScrollIfNeeded() {
        if (autoScrollRunnable != null) return
        val runnable = object : Runnable {
            override fun run() {
                if (!selectionMode || (draggingHandle == null && selectionAnchor == null)) {
                    autoScrollRunnable = null
                    return
                }
                val current = emulator ?: run { autoScrollRunnable = null; return }
                val edge = 28f * resources.displayMetrics.density
                val activeRows = current.screen.activeTranscriptRows
                val delta = when {
                    lastTouchY < edge && topRow > -activeRows -> -1
                    lastTouchY > height - edge && topRow < 0 -> 1
                    else -> 0
                }
                if (delta != 0) {
                    topRow = (topRow + delta).coerceIn(-activeRows, 0)
                    linksDirty = true
                    if (draggingHandle != null) {
                        updateSelectionHandle(handleCellFromTouch(lastTouchX, lastTouchY))
                    } else {
                        val cell = positionFromTouch(lastTouchX, lastTouchY)
                        selectionAnchor?.let { selection = TerminalSelection(it, cell) }
                    }
                    invalidate()
                }
                postDelayed(this, 50)
            }
        }
        autoScrollRunnable = runnable
        postDelayed(runnable, 50)
    }

    private fun stopAutoScroll() {
        autoScrollRunnable?.let { removeCallbacks(it) }
        autoScrollRunnable = null
    }

    private fun copySelection() {
        val current = emulator ?: return
        val selected = selection?.normalized() ?: return
        val text = current.screen.getSelectedText(
            selected.start.col,
            selected.start.row,
            selected.end.col,
            selected.end.row,
        ).orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(context, context.getString(R.string.terminal_nothing_selected), Toast.LENGTH_SHORT).show()
            return
        }
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("terminal", text))
        Toast.makeText(context, context.getString(R.string.terminal_copied_chars, text.length), Toast.LENGTH_SHORT).show()
        exitSelectionMode()
    }

    private fun pasteFromClipboard() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isNotEmpty()) onInput(text)
        exitSelectionMode()
    }

    private fun selectAllVisible() {
        val current = emulator ?: return
        selection = TerminalSelection(
            TerminalCell(0, topRow),
            TerminalCell(max(0, current.mColumns - 1), topRow + max(0, current.mRows - 1)),
        )
        selectionScreen = current.screen
        selectionAnchor = null
        draggingHandle = null
        invalidate()
    }

    private fun performSelectionBarAction(action: SelectionBarAction) {
        when (action) {
            SelectionBarAction.COPY -> copySelection()
            SelectionBarAction.PASTE -> pasteFromClipboard()
            SelectionBarAction.SELECT_ALL -> selectAllVisible()
            SelectionBarAction.MORE -> {
                exitSelectionMode()
                performLongClick()
            }
        }
    }

    private fun exitSelectionMode() {
        stopAutoScroll()
        cancelPendingLongPress()
        longPressWord = null
        selectionMode = false
        selection = null
        selectionScreen = null
        selectionAnchor = null
        draggingHandle = null
        handleFixedCell = null
        handleOffset = null
        selectionDragMoved = false
        pendingOutsideSelection = false
        pendingInsideTap = false
        barPressedAction = null
        selectionBarRects.clear()
        invalidate()
    }

    fun cancelSelection(): Boolean {
        if (!selectionMode) return false
        exitSelectionMode()
        return true
    }

    /**
     * 短按点在链接附近：弹出复制 / 打开；否则 false 走原 onTap（调键盘）。
     * 按像素矩形命中（非字符下标），上下左右留手指容差；DOWN/UP 任一命中即可。
     */
    private fun handleLinkTap(event: MotionEvent): Boolean {
        val current = emulator ?: run {
            AppLog.d("Link", "tap miss: no emulator")
            return false
        }
        // DOWN 与 UP 都试：抬手微移时仍可能落在链接上
        val hit = findLinkNear(current, event.x, event.y)
            ?: findLinkNear(current, downX, downY)
        if (hit == null) {
            AppLog.d("Link", "tap miss: no near link x=${event.x} y=${event.y}")
            return false
        }
        AppLog.i("Link", "tap hit url=${hit.url} dist=${hit.dist}")
        showLinkActionDialog(hit.url)
        return true
    }

    private data class LinkHit(val url: String, val dist: Float)

    /**
     * 可见区链接段 → 像素包围盒，取离触点最近且在容差内的 URL。
     * 垂直容差约 0.55 行高，水平约 10dp，方便点细下划线。
     */
    private fun findLinkNear(emulator: TerminalEmulator, x: Float, y: Float): LinkHit? {
        val screen = emulator.screen
        val cols = emulator.mColumns
        val rows = emulator.mRows
        val fontWidth = renderer.fontWidth
        val step = renderer.fontLineSpacing.toFloat()
        if (step <= 0f || fontWidth <= 0f) return null
        val density = resources.displayMetrics.density
        val padX = 10f * density
        val padY = (step * 0.55f).coerceAtLeast(10f * density)
        val skipFrom = inputStartRow(emulator)
        val minRow = topRow
        val maxRow = topRow + rows - 1
        var best: LinkHit? = null
        val seen = HashSet<String>()
        var i = 0
        while (i < rows) {
            val row = topRow + i
            if (row >= skipFrom) break
            if (row > minRow && runCatching { screen.getLineWrap(row - 1) }.getOrDefault(false)) {
                i++
                continue
            }
            val parts = logicalParts(screen, cols, row, minRow, maxOf(maxRow, skipFrom - 1))
            val spans = findTerminalUrlSpans(parts.joined)
            for (span in spans) {
                val id = "${parts.startRow}:${span.start}-${span.end}:${span.url}"
                if (!seen.add(id)) continue
                var cursor = 0
                parts.texts.forEachIndexed { segIdx, text ->
                    val segStart = cursor
                    val segEnd = cursor + text.length
                    cursor = segEnd
                    if (span.end <= segStart || span.start >= segEnd) return@forEachIndexed
                    val physRow = parts.startRow + segIdx
                    val vis = physRow - topRow
                    if (vis < 0 || vis >= rows || physRow >= skipFrom) return@forEachIndexed
                    val localStart = (span.start - segStart).coerceAtLeast(0)
                    val localEnd = (span.end - segStart).coerceAtMost(text.length)
                    if (localEnd <= localStart) return@forEachIndexed
                    val col0 = stringIndexToColumn(text, localStart)
                    val col1 = stringIndexToColumn(text, localEnd)
                    if (col1 <= col0) return@forEachIndexed
                    val left = col0 * fontWidth - padX
                    val right = col1 * fontWidth + padX
                    val top = vis * step - padY
                    val bottom = (vis + 1) * step + padY
                    val dx = when {
                        x < left -> left - x
                        x > right -> x - right
                        else -> 0f
                    }
                    val dy = when {
                        y < top -> top - y
                        y > bottom -> y - bottom
                        else -> 0f
                    }
                    // 在扩展盒内：取曼哈顿距离最近（盒内为 0）
                    if (dx == 0f && dy == 0f) {
                        val cand = LinkHit(span.url, 0f)
                        if (best == null || cand.dist < best!!.dist) best = cand
                    }
                }
            }
            i += parts.texts.size.coerceAtLeast(1)
        }
        return best
    }

    private fun showLinkActionDialog(url: String) {
        val items = arrayOf(
            context.getString(R.string.copy),
            context.getString(R.string.open_link),
        )
        trackDialog(
            AlertDialog.Builder(context)
                .setTitle(url)
                .setItems(items) { _, which ->
                    when (which) {
                        0 -> {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("url", url))
                            Toast.makeText(context, context.getString(R.string.link_copied), Toast.LENGTH_SHORT).show()
                        }
                        1 -> openUrl(url)
                    }
                }
                .setNegativeButton(context.getString(R.string.cancel), null)
                .show()
        )
    }

    private fun openUrl(url: String) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(R.string.open_link_failed), Toast.LENGTH_SHORT).show()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun handleSelectionTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                longPressWord = null
                val barAction = selectionBarActionAt(event.x, event.y)
                if (barAction != null) {
                    barPressedAction = barAction
                    invalidate()
                    return true
                }
                barPressedAction = null
                val cell = positionFromTouch(event)
                val handle = hitSelectionHandle(event)
                if (handle != null) {
                    val ordered = selection?.normalized() ?: return true
                    val endpoint = if (handle == SelectionHandle.START) ordered.start else ordered.end
                    val raw = positionFromTouchRaw(event.x, event.y)
                    handleFixedCell = if (handle == SelectionHandle.START) ordered.end else ordered.start
                    handleOffset = TerminalCell(endpoint.col - raw.col, endpoint.row - raw.row)
                    draggingHandle = handle
                    selectionAnchor = null
                    selectionDragMoved = true
                    pendingOutsideSelection = false
                    pendingInsideTap = false
                    startAutoScrollIfNeeded()
                    return true
                }
                val current = selection
                if (current != null) {
                    if (current.contains(cell, emulator?.mColumns ?: 0)) {
                        pendingInsideTap = true
                        pendingOutsideSelection = false
                    } else {
                        pendingOutsideSelection = true
                        pendingInsideTap = false
                    }
                } else {
                    pendingOutsideSelection = false
                    pendingInsideTap = false
                }
                selectionAnchor = cell
                selectionDragMoved = false
                draggingHandle = null
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                lastTouchX = event.x
                lastTouchY = event.y
                if (barPressedAction != null) {
                    if (selectionBarActionAt(event.x, event.y) != barPressedAction) barPressedAction = null
                    return true
                }
                val cell = positionFromTouch(event)
                val word = longPressWord
                if (word != null && draggingHandle == null) {
                    val ordered = word.normalized()
                    val outside = cell.row < ordered.start.row || cell.row > ordered.end.row ||
                        cell.col < ordered.start.col || cell.col > ordered.end.col
                    if (outside) {
                        val anchor = if (cell.row < ordered.start.row || (cell.row == ordered.start.row && cell.col < ordered.start.col)) {
                            ordered.end
                        } else {
                            ordered.start
                        }
                        selectionAnchor = anchor
                        selection = TerminalSelection(anchor, cell)
                        longPressWord = null
                        startAutoScrollIfNeeded()
                        invalidate()
                    }
                    return true
                }
                if (draggingHandle != null) {
                    updateSelectionHandle(handleCellFromTouch(event))
                    selectionDragMoved = true
                    startAutoScrollIfNeeded()
                    invalidate()
                    return true
                }
                val anchor = selectionAnchor ?: return true
                if (!selectionDragMoved && hypot(event.x - downX, event.y - downY) > tapSlopPx) {
                    selectionDragMoved = true
                    pendingOutsideSelection = false
                    pendingInsideTap = false
                }
                if (selectionDragMoved) {
                    selection = TerminalSelection(anchor, cell)
                    startAutoScrollIfNeeded()
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                lastTouchX = event.x
                lastTouchY = event.y
                val barAction = barPressedAction
                barPressedAction = null
                if (barAction != null) {
                    if (selectionBarActionAt(event.x, event.y) == barAction) performSelectionBarAction(barAction)
                    invalidate()
                    return true
                }
                stopAutoScroll()
                val cell = positionFromTouch(event)
                if (longPressWord != null) {
                    longPressWord = null
                    invalidate()
                    return true
                }
                if (draggingHandle != null) {
                    updateSelectionHandle(handleCellFromTouch(event))
                    draggingHandle = null
                    handleFixedCell = null
                    handleOffset = null
                    invalidate()
                    return true
                }
                val anchor = selectionAnchor
                if (anchor != null) {
                    if (selectionDragMoved) {
                        selection = TerminalSelection(anchor, cell)
                    } else if (pendingOutsideSelection) {
                        exitSelectionMode()
                        return true
                    } else if (!pendingInsideTap) {
                        selection = wordSelectionAtCell(cell) ?: TerminalSelection(cell, cell)
                    }
                    selectionAnchor = null
                    selectionDragMoved = false
                    pendingOutsideSelection = false
                    pendingInsideTap = false
                    invalidate()
                    return true
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                stopAutoScroll()
                longPressWord = null
                selectionAnchor = null
                draggingHandle = null
                handleFixedCell = null
                handleOffset = null
                selectionDragMoved = false
                pendingOutsideSelection = false
                pendingInsideTap = false
                barPressedAction = null
                invalidate()
                return true
            }
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (selectionMode) return handleSelectionTouch(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                scheduleLongPress()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(event.x - downX, event.y - downY) > tapSlopPx) cancelPendingLongPress()
                val deltaRows = ((event.y - lastY) / renderer.fontLineSpacing).toInt()
                if (deltaRows != 0) {
                    val activeRows = emulator?.screen?.activeTranscriptRows ?: 0
                    topRow = (topRow - deltaRows).coerceIn(-activeRows, 0)
                    lastY = event.y
                    linksDirty = true
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                cancelPendingLongPress()
                // 链接命中再放宽移动阈值（点细下划线时手指常微抖）
                val linkSlop = tapSlopPx * 2.2f
                val movedFar = hypot(event.x - downX, event.y - downY) > linkSlop
                val movedTap = hypot(event.x - downX, event.y - downY) > tapSlopPx
                if (!movedFar && handleLinkTap(event)) {
                    // 点到链接：已弹窗
                } else if (!movedTap) {
                    performClick()
                    onTap()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelPendingLongPress()
                return true
            }
        }
        return true
    }
}
