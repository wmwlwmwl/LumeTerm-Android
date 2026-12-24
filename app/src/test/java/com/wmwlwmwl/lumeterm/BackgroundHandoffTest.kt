package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackgroundHandoffTest {
    @Test
    fun handoffMovesHistoryThenRoutesLiveOutputToFront() {
        val buffer = TranscriptBuffer()
        // 读线程在交接前拿到旧回调，交接后仍在用它
        val oldCallback = { bytes: ByteArray -> buffer.onOutput(bytes) }
        oldCallback(byteArrayOf(1))
        oldCallback(byteArrayOf(2))

        val history = ArrayList<ByteArray>()
        val live = ArrayList<ByteArray>()
        buffer.handoff({ history.addAll(it) }, { live.add(it) })

        assertEquals(listOf<Byte>(1, 2), history.map { it[0] })
        assertTrue(buffer.chunks.isEmpty(), "交接后历史必须清空，否则下次残留旧输出")
        assertEquals(0, buffer.totalBytes)
        oldCallback(byteArrayOf(3))
        assertEquals(listOf<Byte>(3), live.map { it[0] })
        assertTrue(buffer.chunks.isEmpty(), "交接后不能再写历史，否则新输出被历史覆盖")
        assertEquals(0, buffer.totalBytes, "交接后不能再写历史，否则新输出被历史覆盖")
    }

    @Test
    fun transcriptDropsOldestChunksBeyondByteLimit() {
        val buffer = TranscriptBuffer()
        repeat(3) { i -> buffer.onOutput(ByteArray(1024 * 1024) { i.toByte() }) }
        assertEquals(listOf<Byte>(1, 2), buffer.chunks.map { it[0] })
        assertEquals(2 * 1024 * 1024, buffer.totalBytes)
    }

    @Test
    fun replaceAllResetsByteCount() {
        val buffer = TranscriptBuffer()
        buffer.add(ByteArray(1000))
        buffer.replaceAll(listOf(ByteArray(10), ByteArray(20)))
        assertEquals(listOf(10, 20), buffer.chunks.map { it.size })
        assertEquals(30, buffer.totalBytes)
    }
}
