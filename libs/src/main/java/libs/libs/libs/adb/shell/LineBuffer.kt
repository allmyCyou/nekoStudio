package libs.libs.libs.adb.shell

/**
 * 低开销高效字节流按行切分缓冲区
 */
internal class LineBuffer(
    private val onLine: suspend (ByteArray) -> Unit
) {
    private var buffer = ByteArray(8192)
    private var size = 0

    suspend fun append(src: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        ensureCapacity(size + length)
        System.arraycopy(src, offset, buffer, size, length)
        size += length

        var searchStart = 0
        var i = 0
        while (i < size) {
            if (buffer[i] == '\n'.code.toByte()) {
                var lineEnd = i
                if (lineEnd > searchStart && buffer[lineEnd - 1] == '\r'.code.toByte()) {
                    lineEnd--
                }
                val lineLen = lineEnd - searchStart
                val lineBytes = ByteArray(lineLen)
                if (lineLen > 0) {
                    System.arraycopy(buffer, searchStart, lineBytes, 0, lineLen)
                }
                onLine(lineBytes)
                searchStart = i + 1
            }
            i++
        }

        if (searchStart > 0) {
            val remaining = size - searchStart
            if (remaining > 0) {
                System.arraycopy(buffer, searchStart, buffer, 0, remaining)
            }
            size = remaining
        }
    }

    suspend fun flush() {
        if (size > 0) {
            var lineEnd = size
            if (lineEnd > 0 && buffer[lineEnd - 1] == '\r'.code.toByte()) {
                lineEnd--
            }
            val lineBytes = ByteArray(lineEnd)
            if (lineEnd > 0) {
                System.arraycopy(buffer, 0, lineBytes, 0, lineEnd)
            }
            onLine(lineBytes)
            size = 0
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (buffer.size < needed) {
            var newCap = buffer.size * 2
            while (newCap < needed) newCap *= 2
            val newBuf = ByteArray(newCap)
            if (size > 0) {
                System.arraycopy(buffer, 0, newBuf, 0, size)
            }
            buffer = newBuf
        }
    }
}
