package io.github.mangi.eta.core

import java.io.ByteArrayInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BoundedInputTest {
    @Test
    fun repeatedShortReadsStopAtLimitAndLeaveNextByteForCaller() {
        val stream = object : ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, minOf(1, length))
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), stream.readAtMostBytes(3))
        assertEquals(4, stream.read())
    }

    @Test
    fun handlesEarlyEndAndZeroLimitWithoutPaddingOrConsumingInput() {
        val stream = byteArrayOf(1, 2).inputStream()
        assertArrayEquals(byteArrayOf(), stream.readAtMostBytes(0))
        assertArrayEquals(byteArrayOf(1, 2), stream.readAtMostBytes(3))
        assertArrayEquals(byteArrayOf(), stream.readAtMostBytes(1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeLength() {
        byteArrayOf().inputStream().readAtMostBytes(-1)
    }
}
