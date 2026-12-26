package org.viptv.app.downloads

internal suspend fun declaredFileEnd(ranges: ByteRanges): Long? = try {
    val head = ranges.read(0, 16)
    when {
        head.size >= 4 && head.unsigned(0, 4) == EBML_HEADER -> matroskaFileEnd(ranges)
        head.size >= 8 && head.text(4, 4) in MP4_STARTS -> mp4FileEnd(ranges)
        else -> null
    }
} catch (_: Exception) { null }

private const val EBML_HEADER = 0x1A45DFA3L
private const val SEGMENT = 0x18538067L
private const val MAX_ELEMENTS = 256
private const val MAX_ELEMENT_BYTES = 1L shl 42

private class EndUnreadable : Exception()

private class EndElement(val id: Long, val start: Long, val size: Long?) {
    val end: Long get() = start + (size ?: throw EndUnreadable())
}

private fun ByteArray.unsigned(from: Int, count: Int): Long =
    (from until from + count).fold(0L) { value, index -> (value shl 8) or (this[index].toLong() and 0xff) }

private fun ByteArray.text(from: Int, count: Int): String = decodeToString(from, from + count).substringBefore('\u0000')

private fun vintLength(bytes: ByteArray, at: Int, limit: Int): Int {
    if (at >= bytes.size) throw EndUnreadable()
    val length = (bytes[at].toInt() and 0xff).countLeadingZeroBits() - 23
    if (length !in 1..limit || at + length > bytes.size) throw EndUnreadable()
    return length
}

private fun endElement(bytes: ByteArray, from: Int, base: Long): EndElement {
    val idLength = vintLength(bytes, from, 4)
    val sizeAt = from + idLength
    val sizeLength = vintLength(bytes, sizeAt, 8)
    if (sizeAt + sizeLength > bytes.size) throw EndUnreadable()
    val mask = (1L shl (7 * sizeLength)) - 1
    val size = bytes.unsigned(sizeAt, sizeLength) and mask
    return EndElement(bytes.unsigned(from, idLength), base + sizeAt + sizeLength, size.takeIf { it != mask })
}

private suspend fun endElementAt(ranges: ByteRanges, offset: Long): EndElement = endElement(ranges.read(offset, 16), 0, offset)

private suspend fun matroskaFileEnd(ranges: ByteRanges): Long? {
    val header = endElementAt(ranges, 0)
    if (header.id != EBML_HEADER) return null
    val segment = endElementAt(ranges, header.end)
    if (segment.id != SEGMENT) return null
    val size = segment.size ?: return null
    if (size <= 0 || size > MAX_ELEMENT_BYTES) return null
    return segment.start + size
}

private val MP4_STARTS = setOf("ftyp", "moov", "wide", "free", "skip", "mdat")

private suspend fun mp4FileEnd(ranges: ByteRanges): Long? {
    var offset = 0L
    var end: Long? = null
    var moov = false
    repeat(MAX_ELEMENTS) {
        val head = ranges.read(offset, 16)
        if (head.size < 8) return end.takeIf { moov }
        val size32 = head.unsigned(0, 4)
        val type = head.text(4, 4)
        val headerBytes = if (size32 == 1L) 16 else 8
        if (head.size < headerBytes) return null
        val size = when (size32) {
            0L -> return null
            1L -> head.unsigned(8, 8)
            else -> size32
        }
        if (size < headerBytes) return null
        val next = offset + size
        if (next < offset || next > MAX_ELEMENT_BYTES) return null
        if (type == "moov") moov = true
        end = next
        offset = next
    }
    return end.takeIf { moov }
}
