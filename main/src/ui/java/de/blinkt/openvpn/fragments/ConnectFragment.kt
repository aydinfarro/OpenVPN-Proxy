package de.blinkt.openvpn.fragments

import android.content.*
import android.os.*
import android.view.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import de.blinkt.openvpn.LaunchVPN
import de.blinkt.openvpn.R
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.proxy.AdFilter
import de.blinkt.openvpn.activities.*
import de.blinkt.openvpn.core.*

internal data class Options(
    val proxy: Boolean = false, val extra: Boolean = false,
    val socks: Boolean = true, val http: Boolean = true,
    val socksPort: String = "10808", val httpPort: String = "10809",
    val filter: AdFilter = AdFilter.OFF
) {
    val ports get() = proxy || extra
    fun bundle() = Bundle().apply {
        putString("adFilter", filter.name)
        putBoolean("proxyOnly", proxy)
        putBoolean("enabled", ports)
        putBoolean("socks", socks)
        putBoolean("http", http)
        putInt("socksPort", socksPort.toIntOrNull() ?: -1)
        putInt("httpPort", httpPort.toIntOrNull() ?: -1)
    }
    companion object {
        fun read(b: Bundle) = Options(b.getBoolean("proxyOnly"),
            b.getBoolean("enabled") && !b.getBoolean("proxyOnly"),
            b.getBoolean("socks", true), b.getBoolean("http", true),
            b.getInt("socksPort", 10808).toString(), b.getInt("httpPort", 10809).toString(),
            AdFilter.valueOf(b.getString("adFilter", AdFilter.OFF.name)))
    }
}

/** Android owns profile authentication and the service lifecycle. No secrets in UI state. */
class ConnectFragment : Fragment() {
    private var service: IOpenVPNServiceInternal? = null
    private var bound = false
    private var status by mutableStateOf<Bundle?>(null)
    private var options by mutableStateOf(Options())
    private var profiles by mutableStateOf(emptyList<VpnProfile>())
    private var selected by mutableStateOf<VpnProfile?>(null)
    private var ask by mutableStateOf(false)
    private val prefs get() = requireContext().getSharedPreferences("connection_ui", 0)
    private val importer = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) startActivity(Intent(requireContext(), ConfigConverter::class.java)
            .setAction(ConfigConverter.IMPORT_PROFILE).setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
    private val serverModel get() = androidx.lifecycle.ViewModelProvider(requireActivity())[ServerModel::class.java]
    private val events = object : VpnStatus.StateListener {
        override fun setConnectedVPN(uuid: String?) {}
        override fun updateState(state: String?, message: String?, res: Int, level: ConnectionStatus?, intent: Intent?) {
            view?.post { if (isResumed && status?.getString("level") != level?.name) startPolling() }
        }
    }
    private var polling: Job? = null
    private var saving by mutableStateOf(false)
    private var uploadRate by mutableLongStateOf(0L)
    private var downloadRate by mutableLongStateOf(0L)

    private fun startPolling() {
        polling?.cancel()
        val remote = service ?: return
        if (!isResumed || view == null || saving) return
        polling = viewLifecycleOwner.lifecycleScope.launch {
            var sampledAt = 0L
            while (isActive) {
                val fresh = try {
                    withContext(Dispatchers.IO) { remote.localProxyStatus }
                } catch (_: RemoteException) {
                    status = null
                    delay(1000)
                    continue
                } ?: break
                val previous = status
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - sampledAt
                fun speed(key: String): Long {
                    if (sampledAt == 0L || elapsed <= 0 || previous?.getString("status") != "running" ||
                        fresh.getString("status") != "running") return 0
                    return (fresh.getLong(key) - previous.getLong(key)).coerceAtLeast(0) * 1000 / elapsed
                }
                uploadRate = if (fresh.getBoolean("proxyOnly")) speed("uploaded") else fresh.getLong("upRate")
                downloadRate = if (fresh.getBoolean("proxyOnly")) speed("downloaded") else fresh.getLong("downRate")
                sampledAt = now
                if (previous == null || fresh.getBoolean("vpnActive") && !previous.getBoolean("vpnActive"))
                    options = Options.read(fresh)
                if (previous == null || previous.size() != fresh.size() ||
                    fresh.keySet().any { previous[it] != fresh[it] }) status = fresh
                if (fresh.getBoolean("vpnActive")) {
                    val id = VpnStatus.getLastConnectedVPNProfile()
                    if (id != null && id != selected?.getUUIDString())
                        profiles.find { it.getUUIDString() == id }?.let(::select)
                }
                delay(if (fresh.getBoolean("vpnActive")) 1000L else 10000L)
            }
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IOpenVPNServiceInternal.Stub.asInterface(binder)
            startPolling()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            polling?.cancel()
            service = null
            status = null
        }
    }
    override fun onStart() {
        super.onStart()
        bound = requireContext().bindService(Intent(requireContext(), OpenVPNService::class.java)
            .setAction(OpenVPNService.START_SERVICE), connection, Context.BIND_AUTO_CREATE)
    }
    override fun onStop() {
        polling?.cancel()
        if (bound) requireContext().unbindService(connection)
        bound = false
        service = null
        status = null
        super.onStop()
    }
    override fun onPause() {
        polling?.cancel()
        VpnStatus.removeStateListener(events)
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        profiles = ProfileManager.getInstance(requireContext()).profiles.sortedBy { it.name.lowercase() }
        VpnStatus.addStateListener(events)
        val request = serverModel.pending
        serverModel.pending = null
        val id = request ?: selected?.getUUIDString() ?: prefs.getString("profile", "")
        val current = profiles.find { it.getUUIDString() == id } ?: profiles.maxByOrNull { it.mLastUsed }
        if (selected?.getUUIDString() != current?.getUUIDString()) select(current) else selected = current
        startPolling()
    }
    private fun select(profile: VpnProfile?) {
        selected = profile
        ask = profile?.isUserPWAuth == true && prefs.getBoolean("ask_" + profile.getUUIDString(), false)
    }
    private fun toast(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()
    private fun save(connect: Boolean) {
        val profile = selected ?: return
        val remote = service ?: return toast(getString(R.string.proxy_service_unavailable))
        if (saving) return
        saving = true
        polling?.cancel()
        val requested = options.bundle()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) { remote.configureLocalProxy(requested) }
                } catch (_: RemoteException) { null }
                if (!isResumed || remote !== service) return@launch
                if (result == null) toast(getString(R.string.proxy_service_unavailable))
                else finishSave(profile, connect, result)
            } finally {
                saving = false
                startPolling()
            }
        }
    }
    private fun finishSave(profile: VpnProfile, connect: Boolean, result: Bundle) {
        result.getString("validationError")?.let { return toast(it) }
        status = result
        options = Options.read(result)
        prefs.edit().putString("profile", profile.getUUIDString())
            .putBoolean("ask_" + profile.getUUIDString(), ask).apply()
        if (!connect) toast(getString(R.string.proxy_saved))
        else if (!result.getBoolean("vpnActive"))
            startActivity(Intent(requireContext(), LaunchVPN::class.java).setAction(Intent.ACTION_MAIN)
                .putExtra(LaunchVPN.EXTRA_KEY, profile.getUUIDString())
                .putExtra(LaunchVPN.EXTRA_ASK_LOGIN, ask)
                .putExtra(OpenVPNService.EXTRA_START_REASON, "Connect"))
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?) =
        ComposeView(requireContext()).apply {
            id = R.id.connect_compose
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                val palette = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
                MaterialTheme(colorScheme = palette.copy(primary = colorResource(R.color.home_blue),
                    surface = colorResource(R.color.home_surface), onSurface = colorResource(R.color.home_ink))) {
                    Dashboard()
                }
            }
        }

    @Composable private fun Dashboard() {
        val info = status ?: Bundle.EMPTY
        val active = info.getBoolean("vpnActive")
        val empty = selected == null && !active
        val level = info.getString("level")
        val proxyProblem = options.proxy && level == "LEVEL_CONNECTED" && info.getString("status") != "running"
        val online = level == "LEVEL_CONNECTED" && !proxyProblem
        val title = when {
            empty -> R.string.home_start
            proxyProblem && info.getString("status") == "error" -> R.string.proxy_error
            proxyProblem -> R.string.proxy_waiting
            online && options.proxy -> R.string.proxy_ready
            online -> R.string.vpn_online
            level == "LEVEL_AUTH_FAILED" -> R.string.mode_auth_failed
            level == "LEVEL_NONETWORK" -> R.string.state_nonetwork
            level == "LEVEL_VPNPAUSED" -> R.string.state_userpause
            level == "LEVEL_WAITING_FOR_USER_INPUT" -> R.string.mode_input
            level == "LEVEL_CONNECTING_NO_SERVER_REPLY_YET" -> R.string.state_wait
            active -> R.string.state_connecting
            else -> R.string.mode_idle
        }
        var expanded by rememberSaveable { mutableStateOf(false) }
        val delays by serverModel.delays.collectAsState()
        val secondary = colorResource(R.color.home_secondary)
        val ink = colorResource(R.color.home_ink)
        val accent = colorResource(when {
            online -> R.color.home_success
            level == "LEVEL_AUTH_FAILED" || info.getString("status") == "error" -> R.color.home_danger
            else -> R.color.home_blue
        })
        Column(Modifier.fillMaxSize().background(colorResource(R.color.home_canvas))
            .verticalScroll(rememberScrollState()).imePadding().wrapContentWidth()
            .widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(title), color = if (online) accent else ink,
                fontWeight = FontWeight.Bold, fontSize = 23.sp)
            val view = androidx.compose.ui.platform.LocalView.current
            val fill by androidx.compose.animation.animateColorAsState(
                if (online) Color(0xff087458) else colorResource(R.color.home_start), label = "connection")
            val circle = androidx.compose.foundation.shape.CircleShape
            Box(Modifier.size(188.dp).background(fill.copy(alpha = 0.09f), circle),
                contentAlignment = Alignment.Center) {
                if (active && !online && (Build.VERSION.SDK_INT < 26 || android.animation.ValueAnimator.areAnimatorsEnabled()))
                    CircularProgressIndicator(Modifier.size(178.dp), color = accent, strokeWidth = 3.dp)
                Column(Modifier.size(158.dp).clip(circle).background(fill)
                    .clickable(role = Role.Button, enabled = !saving && (empty || status != null)) {
                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        when {
                            active -> startActivity(Intent(requireContext(), DisconnectVPN::class.java))
                            empty -> importer.launch(arrayOf("*/*"))
                            else -> save(true)
                        }
                    }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Image(painterResource(if (empty) R.drawable.home_profiles else R.drawable.home_power),
                        null, Modifier.size(48.dp), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(Color.White))
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(if (active) R.string.mode_disconnect else if (empty) R.string.mode_import else R.string.mode_connect),
                        color = Color.White, fontWeight = FontWeight.SemiBold,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
            if (online) {
                SessionClock(info.getLong("started"))
                Surface(shape = RoundedCornerShape(18.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp)) {
                        Rate(R.string.home_download, downloadRate)
                        Rate(R.string.home_upload, uploadRate)
                    }
                }
                if (!options.proxy || info.getBoolean("http")) key(info.getLong("started")) { ExitCheck(info) }
            } else Text(stringResource(when {
                empty -> R.string.home_import_help
                options.proxy -> R.string.mode_proxy_help
                else -> R.string.mode_vpn_help
            }), color = secondary, style = MaterialTheme.typography.bodyMedium)
            if (!empty) {
                Row(Modifier.fillMaxWidth().selectableGroup().background(colorResource(R.color.home_track), RoundedCornerShape(16.dp)).padding(4.dp)) {
                    listOf(false, true).forEach { proxy ->
                        val chosen = options.proxy == proxy
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .background(if (chosen) colorResource(R.color.home_segment) else Color.Transparent)
                            .selectable(chosen, enabled = !active && !saving, role = Role.RadioButton,
                                onClick = { options = options.copy(proxy = proxy,
                                    filter = if (!proxy && options.filter == AdFilter.LOCAL) AdFilter.OFF else options.filter) }).heightIn(min = 48.dp),
                            contentAlignment = Alignment.Center) {
                            Text(stringResource(if (proxy) R.string.mode_proxy else R.string.mode_vpn),
                                color = if (chosen) MaterialTheme.colorScheme.primary else secondary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (active) Text(stringResource(R.string.mode_locked), color = secondary,
                    style = MaterialTheme.typography.bodySmall)
                selected?.let { profile ->
                    Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.clickable(enabled = !active && !saving) { (activity as? MainActivity)?.showServers() }.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            BadgeIcon(R.drawable.home_profiles)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.home_profile), color = secondary, fontSize = 13.sp)
                                Text(remember(profile.name) { Servers.flag(profile.name) } + profile.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            delays[profile.getUUIDString()]?.let { Text("$it ms", color = secondary) }
                            if (!active) Icon(painterResource(R.drawable.home_down), null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            if (empty) Surface(shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(stringResource(R.string.proxy_heading), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    ModeIntro(R.drawable.home_connect, R.string.mode_vpn, R.string.mode_vpn_help)
                    HorizontalDivider(color = colorResource(R.color.home_divider))
                    ModeIntro(R.drawable.home_activity, R.string.mode_proxy, R.string.mode_proxy_help)
                }
            }
            if (!empty && status == null) Text(stringResource(R.string.proxy_service_unavailable), color = secondary)
            if (!empty) FilterCard(active, info)
            if (!empty && (options.ports || info.getString("status") == "running")) Endpoints(info)
            if (!empty) Surface(shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BadgeIcon(R.drawable.home_settings)
                        Text(stringResource(R.string.home_options), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                        Icon(painterResource(if (expanded) R.drawable.home_up else R.drawable.home_down), null, tint = MaterialTheme.colorScheme.primary)
                    }
                    if (expanded) Controls(active)
                }
            }
            TextButton(onClick = { startActivity(Intent(requireContext(), LogWindow::class.java)) }) {
                Text(stringResource(R.string.home_log))
            }
        }
    }

    @Composable private fun FilterCard(active: Boolean, info: Bundle) {
        var open by rememberSaveable { mutableStateOf(false) }
        val choices = listOf(
            Triple(AdFilter.OFF, R.string.proxy_off, R.string.filter_off_hint),
            Triple(AdFilter.LOCAL, R.string.filter_local, R.string.filter_local_hint),
            Triple(AdFilter.STANDARD, R.string.filter_standard, R.string.filter_standard_hint),
            Triple(AdFilter.FAMILY, R.string.filter_family, R.string.filter_family_hint)
        )
        val selected = choices.first { it.first == options.filter }
        val secondary = colorResource(R.color.home_secondary)
        Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
            Column {
                Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BadgeIcon(R.drawable.home_connect)
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.filter_title), fontWeight = FontWeight.Medium)
                        Text(stringResource(selected.second), color = secondary, fontSize = 14.sp)
                        if (info.containsKey("blocked")) Text(stringResource(R.string.filter_count,
                            info.getLong("blocked")), color = colorResource(R.color.home_success), fontSize = 14.sp)
                    }
                    Icon(painterResource(if (open) R.drawable.home_up else R.drawable.home_down),
                        null, tint = MaterialTheme.colorScheme.primary)
                }
                if (open) Column(Modifier.selectableGroup().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    choices.filter { options.proxy || it.first != AdFilter.LOCAL }.forEach { (mode, label, hint) ->
                        val chosen = mode == options.filter
                        Row(Modifier.fillMaxWidth().selectable(chosen, enabled = !active && !saving && status != null,
                            role = Role.RadioButton, onClick = { options = options.copy(filter = mode) })
                            .heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(chosen, onClick = null, enabled = !active && !saving)
                            Column(Modifier.padding(start = 12.dp)) {
                                Text(stringResource(label), fontWeight = FontWeight.Medium)
                                Text(stringResource(hint), color = secondary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (options.filter.usesDns()) Text(stringResource(R.string.filter_notice),
                        style = MaterialTheme.typography.bodySmall, color = secondary)
                    if (active) Text(stringResource(R.string.filter_locked), Modifier.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    else TextButton(onClick = { save(false) }, enabled = status != null && !saving,
                        modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.proxy_apply)) }
                }
            }
        }
    }

    @Composable private fun ModeIntro(icon: Int, label: Int, hint: Int) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BadgeIcon(icon)
            Column(Modifier.weight(1f)) {
                Text(stringResource(label), fontWeight = FontWeight.Medium)
                Text(stringResource(hint), color = colorResource(R.color.home_secondary),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    @Composable private fun BadgeIcon(drawable: Int) {
        Icon(painterResource(drawable), null, tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 12.dp).background(colorResource(R.color.home_halo),
                RoundedCornerShape(11.dp)).padding(8.dp).size(20.dp))
    }

    @Composable private fun RowScope.Rate(label: Int, bytes: Long) {
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(label), color = colorResource(R.color.home_secondary), fontSize = 12.sp)
            Text(stringResource(R.string.home_rate, android.text.format.Formatter.formatShortFileSize(
                requireContext(), bytes)), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
        }
    }

    @Composable private fun Controls(active: Boolean) {
        if (selected?.isUserPWAuth == true) Toggle(R.string.ask_login, ask, !active) { ask = it }
        if (!options.proxy) Toggle(R.string.proxy_enable, options.extra) { options = options.copy(extra = it) }
        if (options.ports) {
            Toggle(R.string.proxy_socks, options.socks) { options = options.copy(socks = it) }
            Port(R.string.proxy_port_socks, options.socksPort) { options = options.copy(socksPort = it) }
            Toggle(R.string.proxy_http, options.http) { options = options.copy(http = it) }
            Port(R.string.proxy_port_http, options.httpPort) { options = options.copy(httpPort = it) }
            Text(stringResource(R.string.proxy_usage), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = { save(false) }, enabled = status != null && !saving, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.proxy_apply))
        }
    }

    @Composable private fun Toggle(label: Int, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f))
            Switch(checked, change, enabled = enabled && !saving)
        }
    }
    @Composable private fun Port(label: Int, value: String, change: (String) -> Unit) {
        OutlinedTextField(value, { if (it.length <= 5 && it.all(Char::isDigit)) change(it) },
            Modifier.fillMaxWidth(), singleLine = true, enabled = !saving, label = { Text(stringResource(label)) },
            isError = (value.toIntOrNull() ?: 0) !in 1024..65535,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }

    @Composable private fun Endpoints(info: Bundle) {
        val saved = Options.read(info)
        val live = info.getString("status") == "running"
        val shown = if (live) saved else options
        Surface(shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text(stringResource(when (info.getString("status")) {
                    "running" -> R.string.proxy_running
                    "error" -> R.string.proxy_error
                    "waiting" -> R.string.proxy_waiting
                    else -> R.string.proxy_disconnected
                }), fontWeight = FontWeight.SemiBold)
                Text(info.getString("error")?.takeIf { it.isNotBlank() } ?: stringResource(R.string.home_ports),
                    color = colorResource(R.color.home_secondary), style = MaterialTheme.typography.bodyMedium)
                if (shown.socks) Address("SOCKS5", "socks5h", shown.socksPort)
                if (shown.http) Address("HTTP", "http", shown.httpPort)
                if (live) Text(stringResource(R.string.proxy_stats, info.getInt("connections"),
                    android.text.format.Formatter.formatShortFileSize(requireContext(), info.getLong("uploaded")),
                    android.text.format.Formatter.formatShortFileSize(requireContext(), info.getLong("downloaded"))),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
    @Composable private fun Address(label: String, scheme: String, port: String) {
        HorizontalDivider(Modifier.padding(vertical = 6.dp), color = colorResource(R.color.home_divider))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, fontSize = 12.sp, color = colorResource(R.color.home_secondary))
                Text("127.0.0.1:$port", fontFamily = FontFamily.Monospace, fontSize = 15.sp)
            }
            TextButton(onClick = {
                val clipboard = requireContext().getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText(label, "$scheme://127.0.0.1:$port"))
                toast(getString(R.string.proxy_copied))
            }, enabled = (port.toIntOrNull() ?: 0) in 1024..65535) { Text(stringResource(android.R.string.copy)) }
        }
    }
}
