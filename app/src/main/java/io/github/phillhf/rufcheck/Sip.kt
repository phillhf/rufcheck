package io.github.phillhf.rufcheck

import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Nur so viel SIP (RFC 3261), wie zum Prüfen nötig ist: OPTIONS und REGISTER bauen,
 * Antworten lesen und die Digest-Anmeldung (RFC 2617) berechnen.
 */
object Sip {
    private val random = SecureRandom()

    fun token(len: Int = 10): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..len).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    /** Transport-Name, wie er in Via und Contact steht. */
    fun via(transport: String) = when (transport) {
        "tls" -> "TLS"
        "tcp" -> "TCP"
        else -> "UDP"
    }

    class Dialog(
        val callId: String = token(16),
        val fromTag: String = token(8),
        var cseq: Int = 1,
    )

    fun request(
        method: String,
        uri: String,
        from: String,
        to: String,
        transport: String,
        localHost: String,
        localPort: Int,
        dialog: Dialog,
        extra: List<String> = emptyList(),
    ): String {
        val sb = StringBuilder()
        sb.append("$method $uri SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/${via(transport)} ${hostPart(localHost)}:$localPort;branch=z9hG4bK${token(12)};rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        sb.append("From: <$from>;tag=${dialog.fromTag}\r\n")
        sb.append("To: <$to>\r\n")
        sb.append("Call-ID: ${dialog.callId}\r\n")
        sb.append("CSeq: ${dialog.cseq} $method\r\n")
        extra.forEach { sb.append(it).append("\r\n") }
        sb.append("User-Agent: RufCheck\r\n")
        sb.append("Content-Length: 0\r\n\r\n")
        return sb.toString()
    }

    fun hostPart(host: String) = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    class Response(val code: Int, val reason: String, val headers: List<Pair<String, String>>) {
        fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, true) || it.first == short(name) }?.second
        private fun short(name: String) = when (name.lowercase()) {
            "via" -> "v"; "contact" -> "m"; "call-id" -> "i"; "content-length" -> "l"
            else -> name
        }
        val statusLine get() = "$code $reason"
    }

    /** Liest die Kopfzeilen einer Antwort; null, wenn es keine SIP-Antwort ist. */
    fun parse(text: String): Response? {
        val lines = text.split("\r\n", "\n")
        val first = lines.firstOrNull() ?: return null
        val m = Regex("^SIP/2\\.0\\s+(\\d{3})\\s*(.*)$").find(first.trim()) ?: return null
        val headers = mutableListOf<Pair<String, String>>()
        for (l in lines.drop(1)) {
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0) headers += l.substring(0, i).trim() to l.substring(i + 1).trim()
        }
        return Response(m.groupValues[1].toInt(), m.groupValues[2], headers)
    }

    /** Adresse, unter der der Server uns sieht (received/rport aus der Via-Zeile). */
    fun seenAs(resp: Response): String? {
        val via = resp.header("Via") ?: return null
        val received = Regex(";received=([^;\\s]+)").find(via)?.groupValues?.get(1)
        val rport = Regex(";rport=(\\d+)").find(via)?.groupValues?.get(1)
        if (received == null && rport == null) return null
        return listOfNotNull(received, rport).joinToString(":")
    }

    fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Werte aus WWW-Authenticate / Proxy-Authenticate: Digest realm="…", nonce="…", … */
    fun challenge(header: String): Map<String, String> {
        val body = header.trim().removePrefix("Digest").trim()
        val out = mutableMapOf<String, String>()
        Regex("(\\w+)\\s*=\\s*(\"([^\"]*)\"|[^,\\s]+)").findAll(body).forEach {
            val v = it.groupValues[3].ifEmpty { it.groupValues[2].trim('"') }
            out[it.groupValues[1].lowercase()] = v
        }
        return out
    }

    /** Fertige Authorization-Zeile (nur MD5, qop=auth oder ohne qop). */
    fun authorization(
        header: String,
        method: String,
        uri: String,
        user: String,
        password: String,
        cnonce: String = token(8),
        nc: String = "00000001",
    ): String? {
        val c = challenge(header)
        val realm = c["realm"] ?: return null
        val nonce = c["nonce"] ?: return null
        val algorithm = c["algorithm"] ?: "MD5"
        if (!algorithm.equals("MD5", true)) return null
        val ha1 = md5("$user:$realm:$password")
        val ha2 = md5("$method:$uri")
        val qop = c["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val response = if (qop != null) md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else md5("$ha1:$nonce:$ha2")
        val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$response\", algorithm=MD5")
        c["opaque"]?.let { sb.append(", opaque=\"$it\"") }
        if (qop != null) sb.append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
        return sb.toString()
    }
}
