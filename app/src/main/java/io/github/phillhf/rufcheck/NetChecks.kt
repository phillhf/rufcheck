package io.github.phillhf.rufcheck

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.telephony.TelephonyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.math.abs

data class SipSettings(val server: String, val user: String, val password: String)

/** Alle Netz-Prüfungen der Reihe nach. Nichts davon ruft jemanden an. */
class NetChecks(private val ctx: Context, private val r: Results) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)

    suspend fun run(choice: NetChoice, sip: SipSettings) {
        r.clearGroup(G)
        listNetworks()
        val held = acquire(choice)
        try {
            if (held == null) return
            val link = Link(held.network)
            describe("gewählt", "Gewähltes Netz", held.network)
            withContext(Dispatchers.IO) {
                dns(link, sip.server)
                https(link)
                http(link)
                val stunIp = stun(link)
                publicIpHttp(link, stunIp)
                voiceStream(link)
                val working = sipOptions(link, sip.server)
                register(link, sip, working)
            }
        } finally {
            held?.release?.invoke()
        }
    }

    // ---------- Netze ----------

    private class Held(val network: Network, val release: (() -> Unit)?)

    private fun listNetworks() {
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        @Suppress("DEPRECATION")
        val all = cm.allNetworks
        val lines = all.map { n ->
            val caps = cm.getNetworkCapabilities(n)
            val lp = cm.getLinkProperties(n)
            "• ${transports(caps)} (${lp?.interfaceName ?: "?"})" +
                (if (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true) ", Internet geprüft" else "") +
                (if (n == cm.activeNetwork) ", Standard" else "")
        }
        val op = listOfNotNull(
            tm?.networkOperatorName?.takeIf { it.isNotBlank() }?.let { "Netz: $it" },
            tm?.simOperatorName?.takeIf { it.isNotBlank() }?.let { "SIM: $it" },
        )
        r.set(
            "netze", G, "Vorhandene Netze",
            if (all.isEmpty()) State.FAIL else State.INFO,
            (lines.ifEmpty { listOf("Kein Netz gefunden") } + op).joinToString("\n"),
        )
    }

    private suspend fun acquire(choice: NetChoice): Held? {
        if (choice == NetChoice.AUTO) {
            val n = cm.activeNetwork
            if (n == null) r.set("gewählt", G, "Gewähltes Netz", State.FAIL, "Android hat gerade kein Netz.")
            return n?.let { Held(it, null) }
        }
        val transport = when (choice) {
            NetChoice.CELLULAR -> NetworkCapabilities.TRANSPORT_CELLULAR
            NetChoice.WIFI -> NetworkCapabilities.TRANSPORT_WIFI
            else -> NetworkCapabilities.TRANSPORT_ETHERNET
        }
        r.set("gewählt", G, "Gewähltes Netz", State.RUN, "Fordere „${choice.label}“ an …")
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(transport)
            .build()
        var callback: ConnectivityManager.NetworkCallback? = null
        val net = withTimeoutOrNull(15_000) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(network)
                    }
                }
                callback = cb
                runCatching { cm.requestNetwork(request, cb) }
                    .onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
        val release = { callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }; Unit }
        if (net == null) {
            release()
            r.set(
                "gewählt", G, "Gewähltes Netz", State.FAIL,
                "„${choice.label}“ ist auf diesem Gerät nicht verfügbar.\n" +
                    "Hinweis: Manche Autos hängen die SIM über ein eigenes Steuergerät an, dann sieht Android sie als Ethernet oder gar nicht. Dann „Automatisch“ oder „Nur Ethernet“ versuchen.",
            )
            return null
        }
        return Held(net, release)
    }

    private fun describe(key: String, title: String, n: Network) {
        val caps = cm.getNetworkCapabilities(n)
        val lp: LinkProperties? = cm.getLinkProperties(n)
        val lines = mutableListOf<String>()
        lines += "Art: ${transports(caps)}"
        lp?.interfaceName?.let { lines += "Schnittstelle: $it" }
        lp?.linkAddresses?.takeIf { it.isNotEmpty() }?.let { a -> lines += "Eigene Adressen: " + a.joinToString { it.address.hostAddress ?: "?" } }
        lp?.dnsServers?.takeIf { it.isNotEmpty() }?.let { d -> lines += "DNS-Server: " + d.joinToString { it.hostAddress ?: "?" } }
        lp?.httpProxy?.let { lines += "Proxy eingetragen: ${it.host}:${it.port}" }
        if (lp?.isPrivateDnsActive == true) lines += "Privates DNS aktiv: ${lp.privateDnsServerName ?: "automatisch"}"
        lp?.mtu?.takeIf { it > 0 }?.let { lines += "MTU: $it" }
        if (caps != null) {
            lines += "Internet laut Android: " + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "ja" else "nicht bestätigt"
            lines += "Getaktet (Datenvolumen): " + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) "nein" else "ja"
            lines += "Geschwindigkeit laut Android: ↓ ${caps.linkDownstreamBandwidthKbps / 1000} Mbit/s, ↑ ${caps.linkUpstreamBandwidthKbps / 1000} Mbit/s"
        }
        r.set(key, G, title, State.INFO, lines.joinToString("\n"))
    }

    private fun transports(caps: NetworkCapabilities?): String {
        if (caps == null) return "unbekannt"
        val names = listOf(
            NetworkCapabilities.TRANSPORT_CELLULAR to "Mobilfunk/SIM",
            NetworkCapabilities.TRANSPORT_WIFI to "WLAN",
            NetworkCapabilities.TRANSPORT_ETHERNET to "Ethernet",
            NetworkCapabilities.TRANSPORT_VPN to "VPN",
            NetworkCapabilities.TRANSPORT_BLUETOOTH to "Bluetooth",
        ).filter { caps.hasTransport(it.first) }.map { it.second }
        return names.ifEmpty { listOf("andere") }.joinToString(" + ")
    }

    // ---------- DNS und Web ----------

    private fun dns(link: Link, sipServer: String) {
        val hosts = listOf(sipServer, STUN_GOOGLE.first, STUN_CF.first, "www.google.com").distinct()
        r.set("dns", G, "Namensauflösung (DNS)", State.RUN)
        var bad = 0
        val lines = hosts.map { h ->
            val t = System.nanoTime()
            runCatching { link.resolve(h) }.fold(
                { "$h → ${it.take(2).joinToString { a -> a.hostAddress ?: "?" }} (${ms(t)} ms)" },
                { bad++; "$h → FEHLER ${it.javaClass.simpleName}" },
            )
        }
        r.set("dns", G, "Namensauflösung (DNS)", if (bad == 0) State.OK else if (bad < hosts.size) State.WARN else State.FAIL, lines.joinToString("\n"))
    }

    private fun https(link: Link) {
        r.set("https", G, "Verschlüsselte Webverbindung (HTTPS)", State.RUN)
        val t = System.nanoTime()
        runCatching {
            val c = link.http("https://www.google.com/generate_204")
            try { c.responseCode } finally { c.disconnect() }
        }.fold(
            { code -> r.set("https", G, "Verschlüsselte Webverbindung (HTTPS)", if (code == 204) State.OK else State.WARN, "Antwort $code in ${ms(t)} ms (erwartet 204)") },
            { e -> r.set("https", G, "Verschlüsselte Webverbindung (HTTPS)", State.FAIL, err(e)) },
        )
    }

    /** Unverschlüsselt: Hier sieht man, ob ein Filter oder Proxy dazwischen sitzt. */
    private fun http(link: Link) {
        val title = "Unverschlüsselte Webverbindung (HTTP)"
        r.set("http", G, title, State.RUN)
        val t = System.nanoTime()
        runCatching {
            val c = link.http("http://connectivitycheck.gstatic.com/generate_204")
            try {
                val code = c.responseCode
                val hints = listOf("Via", "X-Cache", "Proxy-Agent", "Server", "Location")
                    .mapNotNull { h -> c.getHeaderField(h)?.let { "$h: $it" } }
                code to hints
            } finally { c.disconnect() }
        }.fold(
            { (code, hints) ->
                val ok = code == 204
                r.set(
                    "http", G, title, if (ok) State.OK else State.WARN,
                    "Antwort $code in ${ms(t)} ms" + (if (ok) "" else " – erwartet 204, da greift vermutlich ein Filter oder Proxy ein") +
                        hints.joinToString("") { "\n$it" },
                )
            },
            { e -> r.set("http", G, title, State.FAIL, err(e)) },
        )
    }

    private fun publicIpHttp(link: Link, stunIp: String?) {
        val title = "Öffentliche Adresse laut Webserver"
        runCatching {
            val c = link.http("https://www.cloudflare.com/cdn-cgi/trace")
            try { c.inputStream.bufferedReader().readText() } finally { c.disconnect() }
        }.fold(
            { text ->
                val kv = text.lines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                val ip = kv["ip"]
                val same = stunIp == null || ip == null || ip == stunIp
                r.set(
                    "webip", G, title, if (same) State.INFO else State.WARN,
                    "Adresse: ${ip ?: "?"}, Land: ${kv["loc"] ?: "?"}" +
                        if (same) "" else "\nWeicht von der UDP-Adresse ($stunIp) ab: Web und UDP laufen über verschiedene Wege (z. B. Proxy).",
                )
            },
            { e -> r.set("webip", G, title, State.WARN, err(e)) },
        )
    }

    // ---------- UDP / STUN ----------

    private fun stunOnce(s: DatagramSocket, server: Pair<String, Int>, link: Link): Pair<Stun.Mapped, Long>? {
        val target = InetSocketAddress(link.resolveOne(server.first), server.second)
        val buf = ByteArray(1500)
        repeat(3) {
            val req = Stun.bindingRequest()
            val t = System.nanoTime()
            s.send(DatagramPacket(req.bytes, req.bytes.size, target))
            val until = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < until) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.soTimeout = 500
                    s.receive(p)
                    val id = Stun.responseId(p.data, p.length) ?: continue
                    if (!id.contentEquals(req.transactionId)) continue
                    val m = Stun.parseMapped(p.data, p.length) ?: continue
                    return m to ms(t)
                } catch (e: SocketTimeoutException) {
                }
            }
        }
        return null
    }

    /** Liefert die öffentliche IP, die STUN gesehen hat. */
    private fun stun(link: Link): String? {
        val title = "UDP-Verbindung (STUN)"
        r.set("stun", G, title, State.RUN)
        return try {
            link.udp().use { s ->
                val a = runCatching { stunOnce(s, STUN_GOOGLE, link) }.getOrNull()
                val b = runCatching { stunOnce(s, STUN_CF, link) }.getOrNull()
                val lines = mutableListOf<String>()
                lines += "Eigener UDP-Anschluss: ${s.localPort}"
                lines += "${STUN_GOOGLE.first}: " + (a?.let { "${it.first.address.hostAddress}:${it.first.port} (${it.second} ms)" } ?: "keine Antwort")
                lines += "${STUN_CF.first}: " + (b?.let { "${it.first.address.hostAddress}:${it.first.port} (${it.second} ms)" } ?: "keine Antwort")
                val state = when {
                    a == null && b == null -> State.FAIL
                    a == null || b == null -> State.WARN
                    else -> State.OK
                }
                if (state == State.FAIL) lines += "UDP kommt nicht durch. Telefonie bräuchte dann TCP/TLS und einen Server, der die Sprache weiterleitet."
                r.set("stun", G, title, state, lines.joinToString("\n"))
                if (a != null && b != null) {
                    val same = a.first.port == b.first.port && a.first.address == b.first.address
                    r.set(
                        "nat", G, "Art der Adressumsetzung (NAT)", if (same) State.OK else State.WARN,
                        if (same) "Gleiche öffentliche Adresse zu beiden Servern: gut für Sprache, direkte Verbindungen sind möglich."
                        else "Jeder Server sieht eine andere Adresse (symmetrisches NAT, typisch im Mobilfunk). Sprache klappt dann zuverlässig nur über einen Weiterleitungs-Server (TURN oder Server des Anbieters).",
                    )
                }
                (a ?: b)?.first?.address?.hostAddress
            }
        } catch (e: Exception) {
            r.set("stun", G, title, State.FAIL, err(e))
            null
        }
    }

    /** 3 Sekunden lang alle 20 ms ein kleines Paket hin und zurück – so wie bei einem Gespräch. */
    private suspend fun voiceStream(link: Link) {
        val title = "Sprachpakete (3 s, alle 20 ms)"
        r.set("strom", G, title, State.RUN)
        try {
            val count = 150
            val sent = HashMap<String, Long>()
            val rtts = ArrayList<Long>()
            link.udp().use { s ->
                val target = InetSocketAddress(link.resolveOne(STUN_CF.first), STUN_CF.second)
                s.soTimeout = 200
                coroutineScope {
                    val receiver = async(Dispatchers.IO) {
                        val buf = ByteArray(1500)
                        val end = System.currentTimeMillis() + count * 20L + 1500
                        while (System.currentTimeMillis() < end && rtts.size < count) {
                            try {
                                val p = DatagramPacket(buf, buf.size)
                                s.receive(p)
                                val id = Stun.responseId(p.data, p.length) ?: continue
                                val t0 = synchronized(sent) { sent.remove(hex(id)) } ?: continue
                                synchronized(rtts) { rtts += (System.nanoTime() - t0) / 1_000_000 }
                            } catch (e: SocketTimeoutException) {
                            }
                        }
                    }
                    repeat(count) {
                        val req = Stun.bindingRequest()
                        synchronized(sent) { sent[hex(req.transactionId)] = System.nanoTime() }
                        runCatching { s.send(DatagramPacket(req.bytes, req.bytes.size, target)) }
                        delay(20)
                    }
                    receiver.await()
                }
            }
            val got = rtts.size
            val loss = (count - got) * 100.0 / count
            if (got == 0) {
                r.set("strom", G, title, State.FAIL, "Kein einziges Paket kam zurück.")
                return
            }
            val sorted = rtts.sorted()
            val median = sorted[sorted.size / 2]
            val p95 = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)]
            val jitter = rtts.zipWithNext { x, y -> abs(y - x) }.average().takeIf { !it.isNaN() } ?: 0.0
            val state = when {
                loss <= 3 && median <= 250 -> State.OK
                loss <= 10 && median <= 500 -> State.WARN
                else -> State.FAIL
            }
            r.set(
                "strom", G, title, state,
                "Zurück: $got von $count (Verlust ${"%.1f".format(loss)} %)\n" +
                    "Laufzeit hin und zurück: Mittel $median ms, 95 % unter $p95 ms, Schwankung ${"%.0f".format(jitter)} ms\n" +
                    "Richtwert für gute Sprache: Verlust unter 3 %, Laufzeit unter 250 ms.",
            )
        } catch (e: Exception) {
            r.set("strom", G, title, State.FAIL, err(e))
        }
    }

    // ---------- SIP ----------

    /** Fragt den SIP-Server auf allen üblichen Wegen an (OPTIONS) und liefert die Wege, die antworten. */
    private fun sipOptions(link: Link, server: String): List<Pair<String, Int>> {
        val working = mutableListOf<Pair<String, Int>>()
        for ((transport, port) in SIP_WAYS) {
            val key = "sip_$transport$port"
            val title = "SIP-Server über ${Sip.via(transport)} $port"
            r.set(key, G, title, State.RUN)
            val t = System.nanoTime()
            try {
                SipChannel(link, server, port, transport).use { ch ->
                    val d = Sip.Dialog()
                    val msg = Sip.request(
                        "OPTIONS", "sip:$server", "sip:rufcheck@$server", "sip:$server",
                        transport, ch.localHost, ch.localPort, d, listOf("Accept: application/sdp"),
                    )
                    val resp = ch.exchange(msg)
                    if (resp == null) {
                        r.set(key, G, title, if (transport == "udp") State.FAIL else State.WARN, "Keine Antwort nach ${ms(t)} ms.")
                    } else {
                        working += transport to port
                        r.set(
                            key, G, title, State.OK,
                            "Antwort „${resp.statusLine}“ in ${ms(t)} ms" + (Sip.seenAs(resp)?.let { "\nServer sieht uns als $it" } ?: ""),
                        )
                    }
                }
            } catch (e: Exception) {
                r.set(key, G, title, State.WARN, err(e))
            }
        }
        r.set(
            "sip_fazit", G, "SIP insgesamt",
            if (working.isEmpty()) State.FAIL else State.OK,
            if (working.isEmpty()) "Der SIP-Server ist auf keinem Weg erreichbar."
            else "Erreichbar über: " + working.joinToString { "${Sip.via(it.first)} ${it.second}" },
        )
        return working
    }

    private fun register(link: Link, s: SipSettings, ways: List<Pair<String, Int>>) {
        if (s.user.isBlank() || s.password.isBlank()) {
            r.set("reg", G, "Anmeldung mit eigenem Konto", State.SKIP, "Kein Benutzer/Passwort eingetragen. Optional, die Prüfung oben reicht für die Erreichbarkeit.")
            return
        }
        if (ways.isEmpty()) {
            r.set("reg", G, "Anmeldung mit eigenem Konto", State.SKIP, "Server nicht erreichbar.")
            return
        }
        for ((transport, port) in ways) {
            val key = "reg_$transport$port"
            val title = "Anmeldung über ${Sip.via(transport)} $port"
            r.set(key, G, title, State.RUN)
            try {
                SipChannel(link, s.server, port, transport).use { ch ->
                    val d = Sip.Dialog()
                    val first = registerOnce(ch, s, d, 60)
                    if (first == null) {
                        r.set(key, G, title, State.FAIL, "Keine Antwort.")
                        return@use
                    }
                    val ok = first.code in 200..299
                    val text = when {
                        ok -> "Angemeldet („${first.statusLine}“)." + (Sip.seenAs(first)?.let { "\nServer sieht uns als $it" } ?: "")
                        first.code == 401 || first.code == 407 || first.code == 403 -> "Abgelehnt („${first.statusLine}“): Benutzer oder Passwort prüfen."
                        else -> "Antwort „${first.statusLine}“."
                    }
                    r.set(key, G, title, if (ok) State.OK else State.FAIL, text)
                    // Gleich wieder abmelden, damit keine Anrufe hier landen
                    if (ok) runCatching { registerOnce(ch, s, d, 0) }
                }
            } catch (e: Exception) {
                r.set(key, G, title, State.FAIL, err(e))
            }
        }
    }

    private fun registerOnce(ch: SipChannel, s: SipSettings, d: Sip.Dialog, expires: Int): Sip.Response? {
        val uri = "sip:${s.server}"
        val aor = "sip:${s.user}@${s.server}"
        val contact = "Contact: <sip:${s.user}@${Sip.hostPart(ch.localHost)}:${ch.localPort};transport=${ch.transport}>"
        fun msg(auth: String?) = Sip.request(
            "REGISTER", uri, aor, aor, ch.transport, ch.localHost, ch.localPort, d,
            listOfNotNull(contact, "Expires: $expires", auth),
        )
        var resp = ch.exchange(msg(null)) ?: return null
        if (resp.code == 401 || resp.code == 407) {
            val challenge = resp.header(if (resp.code == 401) "WWW-Authenticate" else "Proxy-Authenticate") ?: return resp
            val auth = Sip.authorization(challenge, "REGISTER", uri, s.user, s.password) ?: return resp
            d.cseq++
            resp = ch.exchange(msg((if (resp.code == 401) "Authorization: " else "Proxy-Authorization: ") + auth)) ?: return null
        }
        d.cseq++
        return resp
    }

    companion object {
        const val G = "netz"
        val STUN_GOOGLE = "stun.l.google.com" to 19302
        val STUN_CF = "stun.cloudflare.com" to 3478
        val SIP_WAYS = listOf("udp" to 5060, "tcp" to 5060, "tls" to 5061, "tls" to 443)

        fun ms(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun err(e: Throwable): String = "${e.javaClass.simpleName}: ${e.message ?: "ohne Meldung"}"
    }
}
