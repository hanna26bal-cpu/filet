package dev.niccc2007.filet.index

import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Compare complete streams without assuming that reads return matching chunk sizes. */
internal suspend fun identicalStreams(left: InputStream, right: InputStream): Boolean {
    val a = ByteArray(64 * 1024)
    val b = ByteArray(64 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val na = readChunk(left, a)
        val nb = readChunk(right, b)
        if (na != nb) return false
        if (na == 0) return true
        for (i in 0 until na) if (a[i] != b[i]) return false
    }
}

private fun readChunk(input: InputStream, buffer: ByteArray): Int {
    var count = 0
    while (count < buffer.size) {
        val n = input.read(buffer, count, buffer.size - count)
        if (n < 0) break
        if (n == 0) {
            val one = input.read()
            if (one < 0) break
            buffer[count++] = one.toByte()
        } else count += n
    }
    return count
}
