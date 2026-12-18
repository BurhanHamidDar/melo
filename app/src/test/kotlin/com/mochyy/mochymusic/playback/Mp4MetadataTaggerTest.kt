package com.mochyy.mochymusic.playback

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Mp4MetadataTaggerTest {

    @Test
    fun tagsMoovBeforeMdatAndShiftsStcoOffsets() {
        val mdatPayload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val ftyp = box("ftyp", "M4A ".toByteArray() + ByteArray(4))
        // Placeholder stco with 1 chunk offset; we patch it once we know exact mdat offset
        val mvhd = box("mvhd", ByteArray(12))
        val stcoPlaceholder = buildStco(intArrayOf(0))
        val stbl = box("stbl", stcoPlaceholder)
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        val moovSize = 8 + mvhd.size + trak.size
        val originalMdatDataOffset = ftyp.size + moovSize + 8

        val stcoReal = buildStco(intArrayOf(originalMdatDataOffset))
        val moov = box("moov", mvhd + box("trak", box("mdia", box("minf", box("stbl", stcoReal)))))
        val mdat = box("mdat", mdatPayload)

        val input = File.createTempFile("test_in_", ".m4a")
        val output = File.createTempFile("test_out_", ".m4a")
        try {
            input.writeBytes(ftyp + moov + mdat)
            val cover = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
            val ok = Mp4MetadataTagger.tag(
                input,
                output,
                Mp4MetadataTagger.Tags(
                    title = "Midnight Rain",
                    artist = "Melo Artist",
                    album = "Melo Album",
                    year = 2026,
                    coverJpeg = cover,
                ),
            )
            assertTrue("Expected tagging to succeed", ok)
            val bytes = output.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertTrue("Missing title tag", text.contains("Midnight Rain"))
            assertTrue("Missing artist tag", text.contains("Melo Artist"))
            assertTrue("Missing album tag", text.contains("Melo Album"))
            assertTrue("Missing year tag", text.contains("2026"))
            assertTrue("Missing covr atom", text.contains("covr"))

            // Verify shifted stco points directly to the mdat payload bytes
            val stcoIndex = indexOfAscii(bytes, "stco")
            assertTrue("stco box not found", stcoIndex > 0)
            val shiftedOffset = ByteBuffer.wrap(bytes, stcoIndex + 12, 4).order(ByteOrder.BIG_ENDIAN).int
            val actualSlice = bytes.copyOfRange(shiftedOffset, shiftedOffset + mdatPayload.size)
            assertArrayEquals("Shifted stco offset must point to exact mdat payload", mdatPayload, actualSlice)
        } finally {
            input.delete()
            output.delete()
        }
    }

    @Test
    fun tagsMoovAfterMdatWithoutAlteringStcoOffsets() {
        val mdatPayload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val ftyp = box("ftyp", "M4A ".toByteArray() + ByteArray(4))
        val mdat = box("mdat", mdatPayload)
        val mdatDataOffset = ftyp.size + 8
        val stco = buildStco(intArrayOf(mdatDataOffset))
        val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", stco)))))

        val input = File.createTempFile("test_in2_", ".m4a")
        val output = File.createTempFile("test_out2_", ".m4a")
        try {
            input.writeBytes(ftyp + mdat + moov)
            val ok = Mp4MetadataTagger.tag(
                input,
                output,
                Mp4MetadataTagger.Tags(title = "Test Song", artist = "Test Artist"),
            )
            assertTrue(ok)
            val bytes = output.readBytes()
            val stcoIndex = indexOfAscii(bytes, "stco")
            val storedOffset = ByteBuffer.wrap(bytes, stcoIndex + 12, 4).order(ByteOrder.BIG_ENDIAN).int
            assertEquals("stco offset should remain unchanged when moov is after mdat", mdatDataOffset, storedOffset)
        } finally {
            input.delete()
            output.delete()
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        val hdr = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        hdr.putInt(8 + payload.size)
        hdr.put(type.toByteArray(Charsets.ISO_8859_1))
        out.write(hdr.array())
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildStco(offsets: IntArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + offsets.size * 4).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(0) // version + flags
        buf.putInt(offsets.size)
        offsets.forEach { buf.putInt(it) }
        return box("stco", buf.array())
    }

    private fun indexOfAscii(data: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.ISO_8859_1)
        outer@ for (i in 0..data.size - n.size) {
            for (j in n.indices) {
                if (data[i + j] != n[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
