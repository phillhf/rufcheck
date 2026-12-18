package io.github.phillhf.rufcheck

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mikrofon und Lautsprecher so, wie eine Telefonie-App sie nutzt:
 * Sprach-Modus, Quelle VOICE_COMMUNICATION, Wiedergabe als Gesprächston.
 */
class AudioCheck(private val ctx: Context, private val r: Results) {
    private val am = ctx.getSystemService(AudioManager::class.java)

    fun devices() {
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS).map { "${type(it.type)} „${it.productName}“" }.distinct()
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { "${type(it.type)} „${it.productName}“" }.distinct()
        r.set(
            "geräte", G, "Audio-Geräte",
            if (ins.isEmpty()) State.WARN else State.INFO,
            "Eingänge: " + ins.ifEmpty { listOf("keine") }.joinToString(", ") +
                "\nAusgänge: " + outs.ifEmpty { listOf("keine") }.joinToString(", ") +
                "\nEchounterdrückung: " + (if (AcousticEchoCanceler.isAvailable()) "vorhanden" else "nicht vorhanden") +
                ", Rauschunterdrückung: " + if (NoiseSuppressor.isAvailable()) "vorhanden" else "nicht vorhanden",
        )
    }

    /** Nimmt [seconds] Sekunden auf und spielt sie danach wieder ab. */
    @SuppressLint("MissingPermission")
    suspend fun recordAndPlay(seconds: Int = 4, onPhase: (String) -> Unit) = withContext(Dispatchers.IO) {
        val title = "Mikrofon und Lautsprecher"
        devices()
        val rate = 16000
        val oldMode = am.mode
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setAudioAttributes(attrs).build()
        val focusResult = am.requestAudioFocus(focus)
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        try {
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) {
                r.set("audio", G, title, State.FAIL, "Aufnahme mit 16 kHz wird nicht unterstützt.")
                return@withContext
            }
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, rate))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                r.set("audio", G, title, State.FAIL, "Das Mikrofon lässt sich nicht öffnen (von einer anderen App oder vom Auto belegt?).")
                return@withContext
            }
            val pcm = ShortArray(rate * seconds)
            onPhase("Bitte jetzt $seconds Sekunden sprechen …")
            rec.startRecording()
            var pos = 0
            while (pos < pcm.size) {
                val n = rec.read(pcm, pos, minOf(1600, pcm.size - pos))
                if (n <= 0) break
                pos += n
            }
            val input = rec.routedDevice?.let { "${type(it.type)} „${it.productName}“" } ?: "unbekannt"
            rec.stop()
            rec.release()

            val (peak, rms) = levels(pcm, pos)
            onPhase("Wiedergabe der Aufnahme …")
            val output = play(pcm, pos, rate, attrs)

            val state = when {
                pos == 0 -> State.FAIL
                peak == Double.NEGATIVE_INFINITY -> State.FAIL
                peak > -35 -> State.OK
                else -> State.WARN
            }
            val verdict = when (state) {
                State.OK -> "Sprache erkannt."
                State.WARN -> "Nur sehr leise – wurde gesprochen? Sonst ist das Mikrofon evtl. gesperrt oder liefert nur Rauschen."
                else -> "Nur Stille (lauter Nullen): Das Auto gibt das Mikrofon an Apps offenbar nicht weiter."
            }
            r.set(
                "audio", G, title, state,
                "$verdict\nAufgenommen: ${pos / rate.toDouble()} s über $input\n" +
                    "Pegel: Spitze ${db(peak)}, Mittel ${db(rms)}\nWiedergabe über: $output\n" +
                    "Audio-Fokus: " + if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "erhalten" else "nicht erhalten",
            )
        } catch (e: Exception) {
            r.set("audio", G, title, State.FAIL, NetChecks.err(e))
        } finally {
            am.mode = oldMode
            am.abandonAudioFocusRequest(focus)
        }
    }

    /** Spielt einen kurzen Ton als Gesprächston; liefert das Ausgabegerät. */
    fun tone(millis: Int, attrs: AudioAttributes): String {
        val rate = 16000
        val n = rate * millis / 1000
        val pcm = ShortArray(n) { i -> (sin(2 * PI * 440 * i / rate) * 8000).toInt().toShort() }
        return play(pcm, n, rate, attrs)
    }

    private fun play(pcm: ShortArray, len: Int, rate: Int, attrs: AudioAttributes): String {
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(max(len, 1) * 2)
            .build()
        return try {
            track.write(pcm, 0, max(len, 1))
            track.play()
            Thread.sleep(len * 1000L / rate + 300)
            track.routedDevice?.let { "${type(it.type)} „${it.productName}“" } ?: "unbekannt"
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    companion object {
        const val G = "audio"

        fun levels(pcm: ShortArray, len: Int): Pair<Double, Double> {
            if (len <= 0) return Double.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY
            var peak = 0
            var sum = 0.0
            for (i in 0 until len) {
                val v = abs(pcm[i].toInt())
                if (v > peak) peak = v
                sum += v.toDouble() * v
            }
            fun dbfs(x: Double) = if (x <= 0) Double.NEGATIVE_INFINITY else 20 * log10(x / 32768.0)
            return dbfs(peak.toDouble()) to dbfs(sqrt(sum / len))
        }

        fun db(v: Double) = if (v == Double.NEGATIVE_INFINITY) "Stille" else "%.0f dB".format(v)

        fun type(t: Int) = when (t) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Eingebautes Mikrofon"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Lautsprecher"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Hörmuschel"
            AudioDeviceInfo.TYPE_BUS -> "Auto-Audiokanal"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth (Telefon)"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth (Musik)"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Kopfhörer"
            AudioDeviceInfo.TYPE_TELEPHONY -> "Telefonleitung"
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "Intern"
            else -> "Typ $t"
        }
    }
}
