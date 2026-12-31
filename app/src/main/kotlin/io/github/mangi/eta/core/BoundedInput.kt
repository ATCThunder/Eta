package io.github.mangi.eta.core

import java.io.InputStream

/** 与 readNBytes(limit) 一样保留短读结果，不越过上限，也不关闭调用方的流。 */
internal fun InputStream.readAtMostBytes(limit: Int): ByteArray {
    require(limit >= 0)
    val bytes = ByteArray(limit)
    var offset = 0
    while (offset < limit) {
        val count = read(bytes, offset, limit - offset)
        if (count < 0) break
        if (count == 0) {
            val next = read()
            if (next < 0) break
            bytes[offset++] = next.toByte()
        } else {
            offset += count
        }
    }
    return if (offset == limit) bytes else bytes.copyOf(offset)
}
