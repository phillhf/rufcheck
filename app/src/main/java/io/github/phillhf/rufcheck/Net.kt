package io.github.phillhf.rufcheck

import android.net.Network
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Alle Verbindungen laufen über das gewählte Netz (z. B. nur die SIM), auch wenn WLAN da ist.
 * network == null: das Netz, das Android gerade von sich aus nimmt.
 */
class Link(val network: Network?) {

    fun resolve(host: String): List<InetAddress> =
        (network?.getAllByName(host) ?: InetAddress.getAllByName(host)).toList()

    /** Bevorzugt IPv4: Viele SIP-Server und NAT-Strecken kommen damit besser zurecht. */
    fun resolveOne(host: String): InetAddress {
        val all = resolve(host)
        return all.firstOrNull { it.address.size == 4 } ?: all.first()
    }

    fun udp(): DatagramSocket {
        val s = DatagramSocket(null)
        s.reuseAddress = true
        s.bind(InetSocketAddress(0))
        network?.bindSocket(s)
        return s
    }

    fun tcp(host: String, port: Int, timeoutMs: Int = 5000): Socket {
        val addr = resolveOne(host)
        val s = Socket()
        network?.bindSocket(s)
        s.connect(InetSocketAddress(addr, port), timeoutMs)
        s.soTimeout = timeoutMs
        return s
    }

    /** TLS mit Prüfung von Zertifikat und Rechnernamen. */
    fun tls(host: String, port: Int, timeoutMs: Int = 6000): SSLSocket {
        val raw = tcp(host, port, timeoutMs)
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
        s.soTimeout = timeoutMs
        s.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.session)) {
            s.close()
            throw javax.net.ssl.SSLPeerUnverifiedException("Zertifikat passt nicht zu $host")
        }
        return s
    }

    fun http(url: String, timeoutMs: Int = 8000): HttpURLConnection {
        val u = URL(url)
        val c = (network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.instanceFollowRedirects = false
        c.useCaches = false
        return c
    }
}

/** Ein SIP-Gespräch mit einem Server über UDP, TCP oder TLS. */
class SipChannel(private val link: Link, val host: String, val port: Int, val transport: String) : Closeable {
    private var udp: DatagramSocket? = null
    private var stream: Socket? = null
    private var target: InetSocketAddress? = null

    val localHost: String
    val localPort: Int

    init {
        when (transport) {
            "udp" -> {
                val s = link.udp()
                s.soTimeout = 1000
                target = InetSocketAddress(link.resolveOne(host), port)
                s.connect(target)
                udp = s
                localHost = s.localAddress?.hostAddress?.takeUnless { it == "0.0.0.0" || it == "::" } ?: "0.0.0.0"
                localPort = s.localPort
            }
            "tls" -> {
                val s = link.tls(host, port)
                stream = s
                localHost = s.localAddress.hostAddress ?: "0.0.0.0"
                localPort = s.localPort
            }
            else -> {
                val s = link.tcp(host, port)
                stream = s
                localHost = s.localAddress.hostAddress ?: "0.0.0.0"
                localPort = s.localPort
            }
        }
    }

    /** Sendet eine Anfrage und wartet auf die erste endgültige Antwort (100 Trying wird übersprungen). */
    fun exchange(message: String, timeoutMs: Long = 4000): Sip.Response? {
        val bytes = message.toByteArray()
        val deadline = System.currentTimeMillis() + timeoutMs
        val u = udp
        if (u != null) {
            var nextSend = 0L
            var interval = 500L
            val buf = ByteArray(8192)
            while (System.currentTimeMillis() < deadline) {
                // UDP-Wiederholung wie im SIP-Standard (Timer A)
                if (System.currentTimeMillis() >= nextSend) {
                    u.send(DatagramPacket(bytes, bytes.size))
                    nextSend = System.currentTimeMillis() + interval
                    interval = minOf(interval * 2, 2000)
                }
                try {
                    val p = DatagramPacket(buf, buf.size)
                    u.receive(p)
                    val r = Sip.parse(String(p.data, 0, p.length)) ?: continue
                    if (r.code >= 200) return r
                    nextSend = Long.MAX_VALUE // Server hat geantwortet, nicht mehr wiederholen
                } catch (e: SocketTimeoutException) {
                }
            }
            return null
        }
        val s = stream ?: return null
        s.getOutputStream().apply { write(bytes); flush() }
        val input = s.getInputStream()
        while (System.currentTimeMillis() < deadline) {
            s.soTimeout = maxOf(1, (deadline - System.currentTimeMillis()).toInt())
            val text = try { readMessage(input) } catch (e: SocketTimeoutException) { return null } ?: return null
            val r = Sip.parse(text) ?: continue
            if (r.code >= 200) return r
        }
        return null
    }

    private fun readMessage(input: InputStream): String? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 65536) return null
        }
        val text = head.toString(Charsets.UTF_8.name())
        val len = Regex("(?im)^(content-length|l)\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(2)?.toInt() ?: 0
        var left = len
        while (left > 0) {
            val n = input.skip(left.toLong()).toInt()
            if (n <= 0) { if (input.read() < 0) break; left-- } else left -= n
        }
        return text
    }

    override fun close() {
        runCatching { udp?.close() }
        runCatching { stream?.close() }
    }
}
