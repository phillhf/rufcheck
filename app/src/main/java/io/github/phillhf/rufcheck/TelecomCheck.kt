package io.github.phillhf.rufcheck

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Prüft die Telefon-Schnittstelle von Android (Telecom), über die eine echte Telefonie-App
 * ihre Gespräche anmelden würde. Der Probeanruf geht an niemanden: Er bleibt in dieser App.
 */
class TelecomCheck(private val ctx: Context, private val r: Results) {
    private val tm = ctx.getSystemService(TelecomManager::class.java)
    private val handle = PhoneAccountHandle(ComponentName(ctx, ProbeConnectionService::class.java), "rufcheck")

    fun features() {
        val pm = ctx.packageManager
        fun has(f: String) = if (pm.hasSystemFeature(f)) "ja" else "nein"
        r.set(
            "system", G, "Gerät und Android",
            State.INFO,
            "Gerät: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE})\n" +
                "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})\n" +
                "Auto-Android: ${has(PackageManager.FEATURE_AUTOMOTIVE)}, Mikrofon: ${has(PackageManager.FEATURE_MICROPHONE)}, " +
                "Telefonie: ${has(PackageManager.FEATURE_TELEPHONY)}, Telecom: ${has("android.software.telecom")}, " +
                "ConnectionService: ${has(PackageManager.FEATURE_CONNECTION_SERVICE)}",
        )
    }

    /** Konto anmelden, Probeanruf starten, kurz Ton abspielen, auflegen, Konto wieder entfernen. */
    @SuppressLint("MissingPermission")
    suspend fun probeCall(audio: AudioCheck) = withContext(Dispatchers.Main) {
        val title = "Probeanruf über Android-Telefonie"
        features()
        if (tm == null) {
            r.set("telecom", G, title, State.FAIL, "Android-Telefonie (Telecom) gibt es auf diesem Gerät nicht. Eine Telefonie-App müsste ohne sie auskommen (geht, aber ohne Einbindung ins Auto).")
            return@withContext
        }
        val lines = mutableListOf<String>()
        try {
            val account = PhoneAccount.builder(handle, "RufCheck")
                .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                .build()
            tm.registerPhoneAccount(account)
            lines += "Konto angemeldet."
            val permitted = runCatching { tm.isOutgoingCallPermitted(handle) }.getOrNull()
            lines += "Ausgehende Anrufe erlaubt: " + when (permitted) { true -> "ja"; false -> "nein (anderer Anruf aktiv?)"; null -> "unbekannt" }

            ProbeBus.reset()
            val extras = Bundle().apply { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle) }
            tm.placeCall(Uri.fromParts(PhoneAccount.SCHEME_SIP, "probe@rufcheck.invalid", null), extras)
            val conn = withTimeoutOrNull(6000) { ProbeBus.created.await() }
            if (conn == null) {
                lines += if (ProbeBus.failed) "Android hat den Anruf abgelehnt." else "Android hat den Anruf nicht angenommen (keine Rückmeldung in 6 s)."
                r.set("telecom", G, title, State.FAIL, lines.joinToString("\n"))
                return@withContext
            }
            lines += "Anruf von Android angenommen und aktiv."
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val out = withContext(Dispatchers.IO) { audio.tone(1500, attrs) }
            lines += "Testton (1,5 s) lief über: $out"
            lines += "Audio-Weg laut Telecom: " + (conn.callAudioState?.let { route(it.route) } ?: "unbekannt")
            conn.hangUp()
            lines += "Aufgelegt."
            r.set("telecom", G, title, State.OK, lines.joinToString("\n") + "\nHaben Sie den Ton gehört? Unten antworten.")
        } catch (e: Exception) {
            lines += NetChecks.err(e)
            r.set("telecom", G, title, State.FAIL, lines.joinToString("\n"))
        } finally {
            ProbeBus.current?.hangUp()
            runCatching { tm.unregisterPhoneAccount(handle) }
        }
    }

    companion object {
        const val G = "telecom"

        @Suppress("DEPRECATION")
        fun route(r: Int) = listOf(
            CallAudioState.ROUTE_SPEAKER to "Lautsprecher",
            CallAudioState.ROUTE_EARPIECE to "Hörmuschel",
            CallAudioState.ROUTE_BLUETOOTH to "Bluetooth",
            CallAudioState.ROUTE_WIRED_HEADSET to "Kopfhörer",
        ).let { if (android.os.Build.VERSION.SDK_INT >= 34) it + (CallAudioState.ROUTE_STREAMING to "Streaming") else it }.filter { r and it.first != 0 }.joinToString { it.second }.ifEmpty { "Weg $r" }
    }
}

/** Verbindung zwischen dem System-Dienst und der Prüfung. */
object ProbeBus {
    @Volatile var created = CompletableDeferred<ProbeConnection>()
    @Volatile var failed = false
    @Volatile var current: ProbeConnection? = null

    fun reset() {
        created = CompletableDeferred()
        failed = false
        current = null
    }
}

class ProbeConnection : Connection() {
    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        audioModeIsVoip = true
    }

    fun hangUp() {
        if (state != STATE_DISCONNECTED) {
            setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
            destroy()
        }
        if (ProbeBus.current === this) ProbeBus.current = null
    }

    override fun onDisconnect() = hangUp()
    override fun onAbort() = hangUp()
}

class ProbeConnectionService : ConnectionService() {
    override fun onCreateOutgoingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection {
        val c = ProbeConnection()
        c.setAddress(request?.address, TelecomManager.PRESENTATION_ALLOWED)
        c.setInitialized()
        c.setActive()
        ProbeBus.current = c
        ProbeBus.created.complete(c)
        return c
    }

    override fun onCreateOutgoingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) {
        ProbeBus.failed = true
    }
}
