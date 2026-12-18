# RufCheck

Prüft, ob Internet-Telefonie (SIP) auf einem Android-Gerät funktionieren kann – gedacht vor allem für Autos mit eingebautem Android (Android Automotive), um zu sehen, ob die Auto-SIM, das Mikrofon und die Lautsprecher dafür taugen. Es wird niemand angerufen.

Open Source (Apache 2.0). Es werden nur offene Bausteine verwendet: Kotlin, AndroidX, Jetpack Compose. SIP und STUN sind in der App selbst umgesetzt, nur so weit, wie es zum Prüfen nötig ist.

## Was geprüft wird

| Knopf | Prüfung | Woran man es erkennt |
|---|---|---|
| 1. Netz prüfen | Vorhandene Netze, gewähltes Netz (Automatisch, nur SIM, nur WLAN, nur Ethernet) | Welche Verbindung Android sieht und nutzt |
| | DNS, HTTPS, HTTP | Ob Filter oder Proxy dazwischen sitzen |
| | UDP über STUN (Google, Cloudflare) | Ob UDP durchkommt, öffentliche Adresse, Art des NAT |
| | Sprachpakete: 3 s lang alle 20 ms | Verlust, Laufzeit, Schwankung – wie bei einem Gespräch |
| | SIP-Server über UDP 5060, TCP 5060, TLS 5061, TLS 443 | Welche Wege zum Telefonie-Server offen sind |
| | Optional: Anmeldung mit eigenem SIP-Konto | Echte Anmeldung, danach sofort Abmeldung |
| 2. Mikrofon und Lautsprecher | 4 s Aufnahme im Sprach-Modus, danach Wiedergabe | Ob Apps das Mikrofon bekommen und der Ton aus den Lautsprechern kommt |
| 3. Probeanruf | Anruf über die Telefon-Schnittstelle von Android (Telecom), der in der App bleibt | Ob das Gerät Telefonie-Apps einbindet |

„Bericht kopieren“ legt alle Ergebnisse als Text in die Zwischenablage.

Standard-Server ist `sip.linphone.org`, ein öffentlicher SIP-Dienst, der auf allen vier Wegen antwortet. Ein eigener Server (z. B. der des Telefonie-Anbieters) lässt sich eintragen. Benutzer und Passwort bleiben nur auf dem Gerät.

## Installation

- **Handy:** APK aus dem neuesten [Release](../../releases) installieren.
- **Auto (Android Automotive):** über die Play Console als interner Test im Auto-Bereich, AAB aus dem Release (`…-NUR-PLAY-STORE.aab`).

## Bauen

```
./gradlew testDebugUnitTest assembleDebug
```

Releases baut GitHub Actions (`Release` von Hand starten). Der Upload-Schlüssel liegt nur in den Secrets der Umgebung `release`.

## Aufbau

| Datei | Inhalt |
|---|---|
| `Stun.kt` | STUN-Anfrage bauen, Antwort lesen (RFC 5389) |
| `Sip.kt` | SIP-Nachrichten, Antworten, Digest-Anmeldung (RFC 3261, RFC 2617) |
| `Net.kt` | Verbindungen über ein bestimmtes Netz, SIP über UDP/TCP/TLS |
| `NetChecks.kt` | Alle Netz-Prüfungen |
| `AudioCheck.kt` | Mikrofon und Lautsprecher |
| `TelecomCheck.kt` | Probeanruf über Android-Telecom |
| `MainActivity.kt` | Oberfläche |
