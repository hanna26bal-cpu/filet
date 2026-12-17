package dev.niccc2007.filet.apk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class ApkFactsBoundsTest {
    @Test fun acceptsEntryAtLimit() {
        val bytes = ByteArray(128) { it.toByte() }
        assertArrayEquals(bytes, readBounded(ByteArrayInputStream(bytes), 128))
    }
    @Test fun rejectsEntryOverLimit() {
        val bytes = ByteArray(129) { it.toByte() }
        assertNull(readBounded(ByteArrayInputStream(bytes), 128))
    }
    @Test fun acceptsEmptyEntryWithZeroLimit() {
        assertArrayEquals(ByteArray(0), readBounded(ByteArrayInputStream(ByteArray(0)), 0))
    }
    @Test fun rejectsNonemptyEntryWithZeroLimit() {
        assertNull(readBounded(ByteArrayInputStream(byteArrayOf(1)), 0))
    }
}
