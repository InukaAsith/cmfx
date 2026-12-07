package tools.fmc.companion.hubkit

import java.io.ByteArrayOutputStream

/** WhatsApp's voice notes: Ogg Opus (iOS HubKit OggOpus.swift). MediaCodec encodes Opus packets; [ogg] puts them in
 *  pages (RFC 7845: OpusHead, OpusTags, then the audio, granule positions in 48 kHz samples). */
object OggOpus {
    const val frames = 960
    const val preSkip = 312

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
    private fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    private fun le64(v: Long) = le32(v) + le32(v ushr 32)

    fun ogg(packets: List<ByteArray>, inputRate: Int, length: Int, serial: Long = 0x434D4658L): ByteArray {
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 1) + le16(preSkip) + le32(inputRate.toLong()) + le16(0) + byteArrayOf(0)
        val vendor = "CMFX".toByteArray()
        val tags = "OpusTags".toByteArray() + le32(vendor.size.toLong()) + vendor + le32(0)
        val out = ByteArrayOutputStream()
        var seq = 0L
        fun page(ps: List<ByteArray>, flags: Int, granule: Long) {
            val table = ByteArrayOutputStream()
            for (p in ps) { repeat(p.size / 255) { table.write(255) }; table.write(p.size % 255) }
            val t = table.toByteArray()
            val pg = ByteArrayOutputStream()
            pg.write("OggS".toByteArray()); pg.write(0); pg.write(flags)
            pg.write(le64(granule)); pg.write(le32(serial)); pg.write(le32(seq)); pg.write(le32(0))
            pg.write(t.size); pg.write(t)
            for (p in ps) pg.write(p)
            val b = pg.toByteArray()
            le32(crc32(b)).copyInto(b, 22)
            out.write(b)
            seq++
        }
        page(listOf(head), 2, 0)
        page(listOf(tags), 0, 0)
        var granule = preSkip.toLong()
        var i = 0
        while (i < packets.size) {
            val batch = mutableListOf<ByteArray>()
            var lacing = 0
            while (i < packets.size && lacing + packets[i].size / 255 + 1 <= 255 && batch.size < 50) {
                lacing += packets[i].size / 255 + 1
                batch += packets[i]; i++
            }
            granule += batch.size * frames
            val last = i == packets.size
            page(batch, if (last) 4 else 0, if (last) (preSkip + length).toLong() else granule)
        }
        return out.toByteArray()
    }

    /** Ogg's CRC-32: polynomial 0x04C11DB7, not reflected, from 0. */
    fun crc32(d: ByteArray): Long {
        var crc = 0L
        for (b in d) {
            crc = crc xor ((b.toLong() and 0xFF) shl 24)
            repeat(8) { crc = if (crc and 0x80000000L != 0L) ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL else (crc shl 1) and 0xFFFFFFFFL }
        }
        return crc
    }
}
