package io.github.phillhf.rufcheck

import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Kleinste Teilmenge von STUN (RFC 5389): Binding-Anfrage bauen und die Antwort lesen.
 * Damit sieht man, ob UDP durchkommt und unter welcher öffentlichen Adresse das Gerät erscheint.
 */
object Stun {
    const val MAGIC = 0x2112A442
    private val random = SecureRandom()

    class Request(val transactionId: ByteArray, val bytes: ByteArray)

    data class Mapped(val address: InetAddress, val port: Int)

    fun bindingRequest(): Request {
        val id = ByteArray(12).also(random::nextBytes)
        val buf = ByteBuffer.allocate(20)
        buf.putShort(0x0001)          // Binding Request
        buf.putShort(0)               // keine Attribute
        buf.putInt(MAGIC)
        buf.put(id)
        return Request(id, buf.array())
    }

    /** Liefert die Transaktions-ID einer Binding-Antwort, sonst null. */
    fun responseId(data: ByteArray, length: Int = data.size): ByteArray? {
        if (length < 20) return null
        val buf = ByteBuffer.wrap(data, 0, length)
        if (buf.short.toInt() and 0xFFFF != 0x0101) return null
        buf.short
        if (buf.int != MAGIC) return null
        return ByteArray(12).also { buf.get(it) }
    }

    /** Öffentliche Adresse aus XOR-MAPPED-ADDRESS (oder ersatzweise MAPPED-ADDRESS). */
    fun parseMapped(data: ByteArray, length: Int = data.size): Mapped? {
        val id = responseId(data, length) ?: return null
        val buf = ByteBuffer.wrap(data, 0, length)
        buf.position(2)
        val msgLen = buf.short.toInt() and 0xFFFF
        val end = minOf(length, 20 + msgLen)
        buf.position(20)
        var plain: Mapped? = null
        while (buf.position() + 4 <= end) {
            val type = buf.short.toInt() and 0xFFFF
            val len = buf.short.toInt() and 0xFFFF
            val start = buf.position()
            if (start + len > end) break
            if ((type == 0x0020 || type == 0x0001) && len >= 8) {
                buf.get()
                val family = buf.get().toInt()
                var port = buf.short.toInt() and 0xFFFF
                val addr = ByteArray(if (family == 2) 16 else 4)
                buf.get(addr)
                if (type == 0x0020) {
                    port = port xor (MAGIC ushr 16)
                    val key = ByteBuffer.allocate(16).putInt(MAGIC).put(id).array()
                    for (i in addr.indices) addr[i] = (addr[i].toInt() xor key[i].toInt()).toByte()
                    return Mapped(InetAddress.getByAddress(addr), port)
                }
                plain = Mapped(InetAddress.getByAddress(addr), port)
            }
            // Attribute sind auf 4 Byte aufgefüllt
            buf.position(start + ((len + 3) / 4) * 4)
        }
        return plain
    }
}
