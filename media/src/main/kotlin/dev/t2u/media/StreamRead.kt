// SPDX-License-Identifier: GPL-3.0-only
// Original Kotlin code for DialUP (Android port of Tube2U[PnP]).
package dev.t2u.media

import java.io.InputStream

/**
 * Reads until [max] bytes are read or the stream ends, and returns what was read. It does the work of
 * InputStream.readNBytes, which Android below API 33 does not have and which nothing checks for in the JVM modules.
 */
fun InputStream.readUpTo(max: Int): ByteArray {
    val buffer = ByteArray(max)
    var read = 0
    while (read < max) {
        val n = read(buffer, read, max - read)
        if (n < 0) break
        read += n
    }
    return if (read == max) buffer else buffer.copyOf(read)
}
