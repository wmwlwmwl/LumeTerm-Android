package com.wmwlwmwl.lumeterm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BackgroundHandoffTest {
    @Test
    fun handoffMovesHistoryThenRoutesLiveOutputToFront() {
        val transcript = ArrayList<ByteArray>()
        val buffer = TranscriptBuffer(transcript)
        // 读线程在交接前拿到旧回调，交接后仍在用它
        val oldCallback = { bytes: ByteArray -> buffer.onOutput(bytes) }
        oldCallback(byteArrayOf(1))
        oldCallback(byteArrayOf(2))

        val history = ArrayList<ByteArray>()
        val live = ArrayList<ByteArray>()
        buffer.handoff({ history.addAll(it) }, { live.add(it) })

        assertEquals(listOf<Byte>(1, 2), history.map { it[0] })
        assertTrue(transcript.isEmpty())
        oldCallback(byteArrayOf(3))
        assertEquals(listOf<Byte>(3), live.map { it[0] })
        assertTrue(transcript.isEmpty(), "交接后不能再写 transcript，否则新输出被历史覆盖")
    }

    @Test
    fun transcriptDropsOldestChunksBeyondByteLimit() {
        val buffer = TranscriptBuffer(ArrayList())
        val chunk = ByteArray(1024 * 1024)
        repeat(3) { buffer.onOutput(chunk) }
        assertEquals(2, buffer.transcript.size)
    }
}
