package de.blinkt.openvpn.fragments

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.draw.clip
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import de.blinkt.openvpn.R
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.Connection
import de.blinkt.openvpn.core.VpnStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.*
import java.util.Locale

internal object Servers {
    private val countries by lazy {
        Locale.getISOCountries().map { Locale("", it).getDisplayCountry(Locale.ENGLISH) to it }
            .plus(listOf("USA" to "US","UK" to "GB","United States" to "US","Turkey" to "TR"))
            .sortedByDescending { it.first.length }
    }
    fun country(name: String): String? {
        val words = " " + name.replace(Regex("[^\\p{L}]+"), " ") + " "
        return countries.firstOrNull { words.contains(" ${it.first} ", ignoreCase = true) }?.second
    }
    fun flag(name: String): String {
        val code = country(name) ?: return ""
        return code.map { String(Character.toChars(0x1f1e6 + (it - 'A'))) }.joinToString("") + " "
    }
    fun endpoint(p: VpnProfile) = p.mConnections?.firstOrNull { it.mEnabled }
    fun tcp(p: VpnProfile): Pair<String, Int>? {
        val c = endpoint(p) ?: return null
        val port = c.mServerPort?.toIntOrNull() ?: return null
        if (port !in 1..65535 || c.mUseUdp || c.mProxyType != Connection.ProxyType.NONE ||
            c.mServerName.isNullOrBlank() || c.mUseCustomConfig) return null
        return c.mServerName to port
    }
    fun duration(seconds: Long) = String.format(Locale.ROOT,"%02d:%02d:%02d",
        seconds / 3600, seconds / 60 % 60, seconds % 60)
}

class ServerModel : ViewModel() {
    val delays = MutableStateFlow<Map<String, Long>>(emptyMap())
    val checking = MutableStateFlow(false)
    var measured by mutableStateOf(false)
        private set
    var pending: String? = null
    private var job: Job? = null

    fun check(profiles: List<VpnProfile>) {
        if (checking.value || VpnStatus.isVPNActive()) return
        val targets = profiles.mapNotNull { p -> Servers.tcp(p)?.let { p.getUUIDString() to it } }
        measured = false
        checking.value = true
        delays.value = emptyMap()
        job = viewModelScope.launch {
            try {
                val limit = Semaphore(4)
                coroutineScope {
                    targets.forEach { (id, target) ->
                        launch {
                            val result = limit.withPermit {
                                withContext(Dispatchers.IO) {
                                    if (VpnStatus.isVPNActive()) return@withContext null
                                    try {
                                        val addr = InetSocketAddress(target.first, target.second)
                                        if (addr.isUnresolved || VpnStatus.isVPNActive()) return@withContext null
                                        Socket(java.net.Proxy.NO_PROXY).use {
                                            val start = SystemClock.elapsedRealtime()
                                            it.connect(addr, 1800)
                                            (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                                        }
                                    } catch (_: java.io.IOException) { null }
                                    catch (_: SecurityException) { null }
                                }
                            }
                            if (result != null) delays.value = delays.value + (id to result)
                        }
                    }
                }
                measured = true
            } finally { checking.value = false }
        }
    }
    fun cancel() { job?.cancel() }
}

@Composable internal fun Directory(profiles: List<VpnProfile>, model: ServerModel,
    prefs: SharedPreferences, active: Boolean, select: (VpnProfile) -> Unit, edit: (VpnProfile) -> Unit) {
    val delays by model.delays.collectAsState()
    val checking by model.checking.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var favorites by remember { mutableStateOf(prefs.getStringSet("stars", emptySet()).orEmpty().toSet()) }
    val muted = colorResource(R.color.home_secondary)
    val blue = colorResource(R.color.home_blue)
    val shown = remember(profiles, query, filter, favorites, delays) {
        val found = profiles.filter { p ->
            (filter != 1 || p.getUUIDString() in favorites) &&
                (p.name.contains(query.trim(), true) ||
                    Servers.endpoint(p)?.mServerName?.contains(query.trim(), true) == true)
        }
        when (filter) {
            2 -> found.sortedByDescending { it.mLastUsed }
            3 -> found.sortedBy { delays[it.getUUIDString()] ?: Long.MAX_VALUE }
            else -> found
        }
    }
    ConnectionTheme {
        LazyColumn(modifier = Modifier.fillMaxSize().imePadding().wrapContentWidth()
            .widthIn(max = 640.dp).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp)) {
            item {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    leadingIcon = { Icon(painterResource(R.drawable.home_search), null) },
                    trailingIcon = if (query.isEmpty()) null else ({
                        IconButton({ query = "" }) {
                            Icon(painterResource(R.drawable.home_clear), stringResource(R.string.clear_query))
                        }
                    }), label = { Text(stringResource(R.string.find_server)) })
                Spacer(Modifier.height(4.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(R.string.s_all,R.string.s_starred,R.string.s_recent,R.string.s_fast).forEachIndexed { i, id ->
                        FilterChip(filter == i, { filter = i }, { Text(stringResource(id)) })
                    }
                }
                if (filter == 3) {
                    Text(stringResource(R.string.latency_hint), color = muted, style = MaterialTheme.typography.bodySmall)
                    if (model.measured && delays.isEmpty()) Text(stringResource(R.string.speed_empty), color = muted)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { model.check(profiles) }, enabled = !active && !checking) {
                            Text(stringResource(if (checking) R.string.measuring else R.string.measure))
                        }
                        val best = shown.firstOrNull()?.takeIf { delays.containsKey(it.getUUIDString()) }
                        if (!checking && best != null && !active) TextButton(onClick = { select(best) }) {
                            Text(stringResource(R.string.use_fast))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                if (shown.isEmpty()) Column(Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.none_found), color = muted)
                    TextButton(onClick = { query = ""; filter = 0 }) { Text(stringResource(R.string.clear_filters)) }
                }
            }
            itemsIndexed(shown, key = { _, profile -> profile.getUUIDString() }) { index, p ->
                val id = p.getUUIDString()
                val favorite = id in favorites
                val favoriteLabel = stringResource(R.string.favorite_label, p.name)
                val endpoint = Servers.endpoint(p)
                val ms = delays[id]
                val shape = MaterialTheme.shapes.large.copy(
                    topStart = androidx.compose.foundation.shape.CornerSize(if (index == 0) 16.dp else 0.dp),
                    topEnd = androidx.compose.foundation.shape.CornerSize(if (index == 0) 16.dp else 0.dp),
                    bottomStart = androidx.compose.foundation.shape.CornerSize(if (index == shown.lastIndex) 16.dp else 0.dp),
                    bottomEnd = androidx.compose.foundation.shape.CornerSize(if (index == shown.lastIndex) 16.dp else 0.dp))
                Column(Modifier.clip(shape).background(MaterialTheme.colorScheme.surface)) {
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 16.dp))
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(role = Role.Button) { select(p) }.heightIn(min = 64.dp)
                            .padding(vertical = 12.dp), verticalArrangement = Arrangement.Center) {
                            Text(remember(p.name) { Servers.flag(p.name) } + p.name, fontWeight = FontWeight.SemiBold)
                            Text(when {
                                active && id == VpnStatus.getLastConnectedVPNProfile() -> stringResource(R.string.active_server)
                                ms != null -> "$ms ms"
                                endpoint == null -> stringResource(R.string.home_profile)
                                else -> endpoint.mServerName.orEmpty()
                            }, color = if (ms == null) muted else colorResource(R.color.home_success), style = MaterialTheme.typography.bodySmall)
                        }
                        IconToggleButton(favorite, { on ->
                            favorites = if (on) favorites + id else favorites - id
                            prefs.edit().putStringSet("stars", favorites).apply()
                        }, Modifier.size(48.dp)) {
                            Icon(painterResource(if (favorite) R.drawable.home_star_filled else R.drawable.home_star),
                                favoriteLabel, tint = if (favorite) blue else muted)
                        }
                        IconButton({ edit(p) }, Modifier.size(48.dp)) {
                            Icon(painterResource(R.drawable.home_settings), stringResource(R.string.profile_edit_named, p.name), tint = muted)
                        }
                    }
                }
            }
        }
    }
}
