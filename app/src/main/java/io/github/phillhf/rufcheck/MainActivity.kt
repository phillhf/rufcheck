package io.github.phillhf.rufcheck

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val results = Results()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen(this, results) }
            }
        }
    }
}

private const val PREFS = "einstellungen"

@Composable
private fun Screen(ctx: Context, results: Results) {
    val prefs = remember { ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    var choice by remember { mutableStateOf(runCatching { NetChoice.valueOf(prefs.getString("netz", "AUTO")!!) }.getOrDefault(NetChoice.AUTO)) }
    var server by remember { mutableStateOf(prefs.getString("server", "sip.linphone.org")!!) }
    var user by remember { mutableStateOf(prefs.getString("user", "")!!) }
    var password by remember { mutableStateOf(prefs.getString("password", "")!!) }
    var busy by remember { mutableStateOf<String?>(null) }
    var heard by remember { mutableStateOf<String?>(null) }
    val items by results.items.collectAsState()
    val scope = rememberCoroutineScope()

    fun save() = prefs.edit().putString("netz", choice.name).putString("server", server.trim())
        .putString("user", user.trim()).putString("password", password).apply()

    val audio = remember { AudioCheck(ctx, results) }
    val telecom = remember { TelecomCheck(ctx, results) }

    fun runAudio() {
        busy = "Mikrofon wird vorbereitet …"
        heard = null
        scope.launch {
            results.clearGroup(AudioCheck.G)
            audio.recordAndPlay { busy = it }
            busy = null
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) runAudio() else results.set("audio", AudioCheck.G, "Mikrofon und Lautsprecher", State.FAIL, "Mikrofon-Berechtigung wurde nicht erteilt.")
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Text("RufCheck", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(
            "Prüft, ob Internet-Telefonie (SIP) auf diesem Gerät funktionieren kann. Es wird niemand angerufen.",
            fontSize = 14.sp, color = Color(0xFFB0BEC5),
        )
        Spacer(Modifier.size(12.dp))

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Netz für die Prüfung", fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NetChoice.entries.forEach { c ->
                                FilterChip(selected = choice == c, onClick = { choice = c; save() }, label = { Text(c.label) })
                            }
                        }
                        Spacer(Modifier.size(8.dp))
                        Text("SIP-Server (Standard: sip.linphone.org, ein öffentlicher Testserver)", fontSize = 13.sp)
                        OutlinedTextField(server, { server = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Server") })
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(user, { user = it }, Modifier.weight(1f), singleLine = true, label = { Text("Benutzer (optional)") })
                            OutlinedTextField(
                                password, { password = it }, Modifier.weight(1f), singleLine = true,
                                label = { Text("Passwort (optional)") },
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            )
                        }
                        Text("Benutzer und Passwort bleiben nur auf diesem Gerät. Damit wird zusätzlich eine echte Anmeldung geprüft und gleich wieder abgemeldet.", fontSize = 12.sp, color = Color(0xFF90A4AE))
                    }
                }
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = busy == null, onClick = {
                        save()
                        busy = "Netz wird geprüft …"
                        scope.launch {
                            telecom.features()
                            NetChecks(ctx, results).run(choice, SipSettings(server.trim().ifEmpty { "sip.linphone.org" }, user.trim(), password))
                            busy = null
                        }
                    }) { Text("1. Netz prüfen") }
                    Button(enabled = busy == null, onClick = {
                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) runAudio()
                        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }) { Text("2. Mikrofon und Lautsprecher") }
                    Button(enabled = busy == null, onClick = {
                        busy = "Probeanruf läuft …"
                        heard = null
                        scope.launch {
                            results.clearGroup(TelecomCheck.G)
                            telecom.probeCall(audio)
                            busy = null
                        }
                    }) { Text("3. Probeanruf (Android-Telefonie)") }
                    OutlinedButton(enabled = items.isNotEmpty(), onClick = {
                        val cb = ctx.getSystemService(ClipboardManager::class.java)
                        cb.setPrimaryClip(ClipData.newPlainText("RufCheck", report(items, heard)))
                        results.set("kopiert", "x", "Bericht", State.INFO, "In die Zwischenablage kopiert.")
                    }) { Text("Bericht kopieren") }
                }
            }
            busy?.let { b -> item { Text(b, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFFFD54F)) } }
            items(items, key = { it.key }) { ItemRow(it) }
            if (items.any { it.key == "audio" || it.key == "telecom" } && busy == null) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text("Haben Sie die Wiedergabe bzw. den Ton gut gehört?", fontWeight = FontWeight.SemiBold)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("Ja, gut", "Leise/verzerrt", "Nein").forEach { a ->
                                    FilterChip(selected = heard == a, onClick = { heard = a }, label = { Text(a) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ItemRow(item: Item) {
    val color = when (item.state) {
        State.OK -> Color(0xFF43A047)
        State.WARN -> Color(0xFFFFB300)
        State.FAIL -> Color(0xFFE53935)
        State.RUN -> Color(0xFF29B6F6)
        else -> Color(0xFF78909C)
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Box(Modifier.padding(top = 4.dp).size(14.dp).background(color, CircleShape))
            Spacer(Modifier.width(10.dp))
            Column {
                Text("${item.title} – ${item.state.label}", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                if (item.detail.isNotEmpty()) Text(item.detail, fontSize = 14.sp, color = Color(0xFFCFD8DC))
            }
        }
    }
}

private fun report(items: List<Item>, heard: String?): String {
    val sb = StringBuilder()
    sb.append("RufCheck ${BuildConfig.VERSION_NAME} – ${SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.GERMANY).format(Date())}\n")
    sb.append("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\n")
    items.filter { it.group != "x" }.forEach {
        sb.append("[${it.state.label}] ${it.title}\n")
        if (it.detail.isNotEmpty()) sb.append(it.detail.prependIndent("   ")).append('\n')
    }
    heard?.let { sb.append("\nTon gehört: $it\n") }
    return sb.toString()
}
