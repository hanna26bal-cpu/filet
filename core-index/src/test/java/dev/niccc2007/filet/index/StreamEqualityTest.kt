package dev.niccc2007.filet.index

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking

class StreamEqualityTest {
    @Test fun equalStreamsMatch() = runBlocking {
        val bytes = ByteArray(150_000) { (it * 31).toByte() }
        assertTrue(identicalStreams(ByteArrayInputStream(bytes), ByteArrayInputStream(bytes.copyOf())))
    }
    @Test fun differentContentDoesNotMatch() = runBlocking {
        val a = ByteArray(150_000) { (it * 31).toByte() }
        val b = a.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertFalse(identicalStreams(ByteArrayInputStream(a), ByteArrayInputStream(b)))
    }
    @Test fun differentLengthsDoNotMatch() = runBlocking {
        assertFalse(identicalStreams(ByteArrayInputStream(byteArrayOf(1, 2)), ByteArrayInputStream(byteArrayOf(1))))
    }
}
