package io.github.phillhf.rufcheck

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class State(val label: String) {
    WAIT("offen"), RUN("läuft"), OK("OK"), WARN("Achtung"), FAIL("Fehler"), INFO("Info"), SKIP("übersprungen")
}

data class Item(val key: String, val group: String, val title: String, val state: State, val detail: String = "")

enum class NetChoice(val label: String) {
    AUTO("Automatisch"), CELLULAR("Nur SIM (Mobilfunk)"), WIFI("Nur WLAN"), ETHERNET("Nur Ethernet")
}

/** Ergebnisliste, die Oberfläche und Bericht gemeinsam lesen. */
class Results {
    val items = MutableStateFlow<List<Item>>(emptyList())

    fun set(item: Item) = items.update { list ->
        val i = list.indexOfFirst { it.key == item.key }
        if (i < 0) list + item else list.toMutableList().also { it[i] = item }
    }

    fun set(key: String, group: String, title: String, state: State, detail: String = "") =
        set(Item(key, group, title, state, detail))

    fun clearGroup(group: String) = items.update { list -> list.filterNot { it.group == group } }
}
