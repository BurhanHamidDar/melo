// Mp4MetadataTagger.kt

package com.mochyy.mochymusic.playback

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Lightweight ISO-BMFF (.m4a / .mp4) metadata tagger that embeds iTunes-standard
 * atoms (title, artist, album, year, encoder, and JPEG cover artwork) directly into
 * `moov/udta/meta/ilst` without requiring external native libraries.
 *
 * Updates `stco` and `co64` chunk offset tables whenever `moov` precedes `mdat` so
 * playback remains sample-accurate across every Android file manager and music player.
 */
internal object Mp4MetadataTagger {

    data class Tags(
        val title: String,
        val artist: String,
        val album: String? = null,
        val year: Int? = null,
        val coverJpeg: ByteArray? = null,
    )

    private data class BoxRef(
        val type: String,
        val offset: Long,
        val headerSize: Int,
        val size: Long,
    )

    private val ContainerBoxes = setOf("moov", "trak", "mdia", "minf", "stbl")

    /**
     * Writes a tagged copy of [input] to [output]. Returns true on success; returns false
     * if [input] has an unsupported layout so callers can safely keep the original file.
     */
    fun tag(input: File, output: File, tags: Tags): Boolean {
        if (!input.exists() || input.length() < 16L) return false
        return runCatching {
            val fileLength = input.length()
            val topBoxes = RandomAccessFile(input, "r").use { raf ->
                parseTopLevelBoxes(raf, fileLength)
            } ?: return false

            val moov = topBoxes.firstOrNull { it.type == "moov" } ?: return false
            // Bail out if random-access index (mfra) uses absolute moof offsets after moov
            if (topBoxes.any { it.type == "mfra" }) return false
            // Guard against unexpectedly huge moov boxes in memory
            if (moov.size > 32L * 1024L * 1024L) return false

            val oldMoovBytes = ByteArray(moov.size.toInt())
            RandomAccessFile(input, "r").use { raf ->
                raf.seek(moov.offset)
                raf.readFully(oldMoovBytes)
            }

            val newUdta = buildUdtaBox(tags)
            val newMoovUnshifted = rebuildMoovWithUdta(oldMoovBytes, moov.headerSize, newUdta) ?: return false
            val delta = newMoovUnshifted.size.toLong() - moov.size

            val hasMdatAfterMoov = topBoxes.any { it.type == "mdat" && it.offset > moov.offset }
            val finalMoov = if (hasMdatAfterMoov && delta != 0L) {
                if (!shiftChunkOffsets(newMoovUnshifted, 8, newMoovUnshifted.size, delta)) {
                    return false
                }
                newMoovUnshifted
            } else {
                newMoovUnshifted
            }

            RandomAccessFile(input, "r").use { raf ->
                output.outputStream().buffered(256 * 1024).use { out ->
                    // Copy everything before moov
                    copyRange(raf, out, 0L, moov.offset)
                    // Write rebuilt moov
                    out.write(finalMoov)
                    // Copy everything after old moov
                    val afterOffset = moov.offset + moov.size
                    copyRange(raf, out, afterOffset, fileLength - afterOffset)
                }
            }
            output.length() == fileLength + delta
        }.getOrElse {
            output.delete()
            false
        }
    }

    private fun parseTopLevelBoxes(raf: RandomAccessFile, fileLength: Long): List<BoxRef>? {
        val boxes = ArrayList<BoxRef>()
        var pos = 0L
        val header = ByteArray(16)
        while (pos + 8L <= fileLength) {
            raf.seek(pos)
            raf.readFully(header, 0, 8)
            val size32 = readUInt32(header, 0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            val (boxSize, headerSize) = when (size32) {
                0L -> (fileLength - pos) to 8
                1L -> {
                    if (pos + 16L > fileLength) return null
                    raf.readFully(header, 8, 8)
                    val size64 = readInt64(header, 8)
                    if (size64 < 16L) return null
                    size64 to 16
                }
                else -> {
                    if (size32 < 8L) return null
                    size32 to 8
                }
            }
            if (pos + boxSize > fileLength) return null
            boxes += BoxRef(type = type, offset = pos, headerSize = headerSize, size = boxSize)
            pos += boxSize
        }
        return if (pos == fileLength) boxes else null
    }

    private fun rebuildMoovWithUdta(oldMoov: ByteArray, moovHeaderSize: Int, newUdta: ByteArray): ByteArray? {
        val body = ByteArrayOutputStream(oldMoov.size + newUdta.size)
        var pos = moovHeaderSize
        val end = oldMoov.size
        while (pos + 8 <= end) {
            val size32 = readUInt32(oldMoov, pos)
            val type = String(oldMoov, pos + 4, 4, Charsets.ISO_8859_1)
            val boxSize = when (size32) {
                0L -> (end - pos).toLong()
                1L -> {
                    if (pos + 16 > end) return null
                    readInt64(oldMoov, pos + 8)
                }
                else -> size32
            }
            if (boxSize < 8L || pos + boxSize > end) return null
            if (type != "udta") {
                body.write(oldMoov, pos, boxSize.toInt())
            }
            pos += boxSize.toInt()
        }
        if (pos != end) return null
        body.write(newUdta)
        return wrapBox("moov", body.toByteArray())
    }

    private fun shiftChunkOffsets(buf: ByteArray, start: Int, end: Int, delta: Long): Boolean {
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readUInt32(buf, pos)
            val type = String(buf, pos + 4, 4, Charsets.ISO_8859_1)
            val (boxSize, headerSize) = when (size32) {
                0L -> (end - pos).toLong() to 8
                1L -> {
                    if (pos + 16 > end) return false
                    readInt64(buf, pos + 8) to 16
                }
                else -> size32 to 8
            }
            if (boxSize < headerSize || pos + boxSize > end) return false
            val boxEnd = pos + boxSize.toInt()
            val payloadStart = pos + headerSize

            when (type) {
                "stco" -> {
                    if (payloadStart + 8 > boxEnd) return false
                    val count = readUInt32(buf, payloadStart + 4).toInt()
                    var entryPos = payloadStart + 8
                    if (entryPos + count.toLong() * 4L > boxEnd) return false
                    repeat(count) {
                        val oldOff = readUInt32(buf, entryPos)
                        val newOff = oldOff + delta
                        if (newOff < 0L || newOff > 0xFFFFFFFFL) return false
                        writeUInt32(buf, entryPos, newOff)
                        entryPos += 4
                    }
                }
                "co64" -> {
                    if (payloadStart + 8 > boxEnd) return false
                    val count = readUInt32(buf, payloadStart + 4).toInt()
                    var entryPos = payloadStart + 8
                    if (entryPos + count.toLong() * 8L > boxEnd) return false
                    repeat(count) {
                        val oldOff = readInt64(buf, entryPos)
                        val newOff = oldOff + delta
                        if (newOff < 0L) return false
                        writeInt64(buf, entryPos, newOff)
                        entryPos += 8
                    }
                }
                in ContainerBoxes -> {
                    if (!shiftChunkOffsets(buf, payloadStart, boxEnd, delta)) return false
                }
            }
            pos = boxEnd
        }
        return true
    }

    private fun buildUdtaBox(tags: Tags): ByteArray {
        val ilstBody = ByteArrayOutputStream()
        if (tags.title.isNotBlank()) {
            ilstBody.write(buildTextAtom("\u00A9nam", tags.title))
        }
        if (tags.artist.isNotBlank()) {
            ilstBody.write(buildTextAtom("\u00A9ART", tags.artist))
        }
        if (!tags.album.isNullOrBlank()) {
            ilstBody.write(buildTextAtom("\u00A9alb", tags.album))
        }
        if (tags.year != null && tags.year > 0) {
            ilstBody.write(buildTextAtom("\u00A9day", tags.year.toString()))
        }
        ilstBody.write(buildTextAtom("\u00A9too", "Melo"))
        tags.coverJpeg?.takeIf { it.isNotEmpty() }?.let { jpeg ->
            ilstBody.write(buildBinaryAtom("covr", dataType = 13, payload = jpeg))
        }

        val ilst = wrapBox("ilst", ilstBody.toByteArray())
        val hdlr = buildMdirHdlrBox()

        val metaBody = ByteArrayOutputStream(4 + hdlr.size + ilst.size)
        // FullBox version (1 byte) + flags (3 bytes)
        metaBody.write(ByteArray(4))
        metaBody.write(hdlr)
        metaBody.write(ilst)
        val meta = wrapBox("meta", metaBody.toByteArray())

        return wrapBox("udta", meta)
    }

    private fun buildMdirHdlrBox(): ByteArray {
        val out = ByteArrayOutputStream(25)
        out.write(ByteArray(4)) // version + flags
        out.write(ByteArray(4)) // pre_defined
        out.write("mdir".toByteArray(Charsets.ISO_8859_1))
        out.write("appl".toByteArray(Charsets.ISO_8859_1))
        out.write(ByteArray(8)) // reserved
        out.write(0) // empty C-string name
        return wrapBox("hdlr", out.toByteArray())
    }

    private fun buildTextAtom(atomType: String, value: String): ByteArray =
        buildBinaryAtom(atomType, dataType = 1, payload = value.toByteArray(Charsets.UTF_8))

    private fun buildBinaryAtom(atomType: String, dataType: Int, payload: ByteArray): ByteArray {
        val dataBody = ByteArrayOutputStream(8 + payload.size)
        val header = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        header.putInt(dataType) // type indicator (1 = UTF-8, 13 = JPEG)
        header.putInt(0) // locale
        dataBody.write(header.array())
        dataBody.write(payload)
        val dataBox = wrapBox("data", dataBody.toByteArray())
        return wrapBox(atomType, dataBox)
    }

    private fun wrapBox(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        val out = ByteArray(total)
        writeUInt32(out, 0, total.toLong())
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(typeBytes, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun copyRange(raf: RandomAccessFile, out: java.io.OutputStream, offset: Long, length: Long) {
        if (length <= 0L) return
        raf.seek(offset)
        val buffer = ByteArray(256 * 1024)
        var remaining = length
        while (remaining > 0L) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun readUInt32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    private fun writeUInt32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readInt64(buf: ByteArray, offset: Int): Long =
        ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.BIG_ENDIAN).long

    private fun writeInt64(buf: ByteArray, offset: Int, value: Long) {
        ByteBuffer.wrap(buf, offset, 8).order(ByteOrder.BIG_ENDIAN).putLong(value)
    }
}
