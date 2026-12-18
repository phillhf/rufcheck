package io.github.phillhf.rufcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class ProtocolTest {

    @Test
    fun stunRequestHasHeader() {
        val r = Stun.bindingRequest()
        assertEquals(20, r.bytes.size)
        val b = ByteBuffer.wrap(r.bytes)
        assertEquals(0x0001, b.short.toInt())
        assertEquals(0, b.short.toInt())
        assertEquals(Stun.MAGIC, b.int)
    }

    @Test
    fun stunXorMappedAddress() {
        // Antwort mit XOR-MAPPED-ADDRESS 192.0.2.1:32853 (Beispiel aus RFC 5769, Abschnitt 2.2)
        val id = ByteArray(12) { (0xb7 + it).toByte() }
        val port = 32853 xor (Stun.MAGIC ushr 16)
        val ip = byteArrayOf(192.toByte(), 0, 2, 1)
        val magic = ByteBuffer.allocate(4).putInt(Stun.MAGIC).array()
        val xip = ByteArray(4) { (ip[it].toInt() xor magic[it].toInt()).toByte() }
        val msg = ByteBuffer.allocate(32)
            .putShort(0x0101).putShort(12).putInt(Stun.MAGIC).put(id)
            .putShort(0x0020).putShort(8).put(0).put(1).putShort(port.toShort()).put(xip)
            .array()
        val m = Stun.parseMapped(msg)
        assertNotNull(m)
        assertEquals("192.0.2.1", m!!.address.hostAddress)
        assertEquals(32853, m.port)
        assertTrue(Stun.responseId(msg)!!.contentEquals(id))
    }

    @Test
    fun stunRejectsGarbage() {
        assertNull(Stun.parseMapped(ByteArray(10)))
        assertNull(Stun.responseId(ByteArray(20)))
    }

    @Test
    fun digestMatchesRfc2617() {
        val header = "Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", " +
            "nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""
        val auth = Sip.authorization(header, "GET", "/dir/index.html", "Mufasa", "Circle Of Life", cnonce = "0a4f113b")!!
        assertTrue(auth, auth.contains("response=\"6629fae49393a05397450978507c4ef1\""))
        assertTrue(auth.contains("opaque=\"5ccc069c403ebaf9f0171e9517f40e41\""))
        assertTrue(auth.contains("qop=auth, nc=00000001"))
    }

    @Test
    fun parsesResponseAndVia() {
        val text = "SIP/2.0 200 OK\r\n" +
            "v: SIP/2.0/UDP 10.0.0.2:40000;branch=z9hG4bKabc;rport=61000;received=203.0.113.7\r\n" +
            "CSeq: 1 OPTIONS\r\nContent-Length: 0\r\n\r\n"
        val r = Sip.parse(text)!!
        assertEquals(200, r.code)
        assertEquals("OK", r.reason)
        assertEquals("203.0.113.7:61000", Sip.seenAs(r))
        assertNull(Sip.parse("HTTP/1.1 200 OK\r\n\r\n"))
    }

    @Test
    fun requestIsWellFormed() {
        val d = Sip.Dialog()
        val m = Sip.request("OPTIONS", "sip:example.org", "sip:a@example.org", "sip:example.org", "tls", "2001:db8::1", 5061, d)
        assertTrue(m.startsWith("OPTIONS sip:example.org SIP/2.0\r\n"))
        assertTrue(m.contains("Via: SIP/2.0/TLS [2001:db8::1]:5061;branch=z9hG4bK"))
        assertTrue(m.endsWith("Content-Length: 0\r\n\r\n"))
    }

    @Test
    fun audioLevels() {
        val silent = ShortArray(100)
        assertEquals(Double.NEGATIVE_INFINITY, AudioCheck.levels(silent, 100).first, 0.0)
        val loud = ShortArray(100) { 16384 }
        assertEquals(-6.0, AudioCheck.levels(loud, 100).first, 0.1)
    }
}
