package de.blinkt.openvpn.fragments

import android.content.*
import android.os.*
import android.view.*
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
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
    private fun save(connect: Boolean, requestedOptions: Options = options, onSaved: () -> Unit = {}) {
        val profile = selected ?: return
        val remote = service ?: return toast(getString(R.string.proxy_service_unavailable))
        if (saving) return
        saving = true
        polling?.cancel()
        val requested = requestedOptions.bundle()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val result = try {
                    withContext(Dispatchers.IO) { remote.configureLocalProxy(requested) }
                } catch (_: RemoteException) { null }
                if (!isResumed || remote !== service) return@launch
                if (result == null) toast(getString(R.string.proxy_service_unavailable))
                else {
                    val error = result.getString("validationError")
                    if (error != null) toast(error)
                    else {
                        finishSave(profile, connect, result)
                        onSaved()
                    }
                }
            } finally {
                saving = false
                startPolling()
            }
        }
    }
    private fun finishSave(profile: VpnProfile, connect: Boolean, result: Bundle) {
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
                ConnectionTheme { Dashboard() }
            }
        }

    @OptIn(ExperimentalMaterial3Api::class)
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
        var picking by rememberSaveable { mutableStateOf(false) }
        var expanded by rememberSaveable { mutableStateOf(false) }
        val delays by serverModel.delays.collectAsState()
        val secondary = colorResource(R.color.home_secondary)
        val accent = colorResource(when {
            online -> R.color.home_success
            level == "LEVEL_AUTH_FAILED" || info.getString("status") == "error" -> R.color.home_danger
            else -> R.color.home_blue
        })
        val contextMode = stringResource(R.string.mode_chooser)
        val colors = MaterialTheme.colorScheme
        val view = androidx.compose.ui.platform.LocalView.current
        var unavailable by remember { mutableStateOf(false) }
        LaunchedEffect(status == null) {
            unavailable = false
            if (status == null) {
                delay(2500)
                unavailable = true
            }
        }
        Column(Modifier.fillMaxSize().background(colors.background).imePadding()
            .verticalScroll(rememberScrollState()).wrapContentWidth()
            .widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (empty) {
                Spacer(Modifier.height(12.dp))
                Icon(painterResource(R.drawable.home_profiles), null, Modifier.size(72.dp)
                    .background(colors.secondaryContainer, androidx.compose.foundation.shape.CircleShape)
                    .padding(16.dp), tint = colors.primary)
                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(stringResource(R.string.home_import_help), color = secondary, textAlign = TextAlign.Center)
                Button(onClick = { importer.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.large) {
                    Text(stringResource(R.string.mode_import), style = MaterialTheme.typography.titleMedium)
                }
                Surface(shape = MaterialTheme.shapes.large) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        ModeIntro(R.drawable.home_connect, R.string.mode_vpn, R.string.mode_vpn_help)
                        HorizontalDivider()
                        ModeIntro(R.drawable.home_activity, R.string.mode_proxy, R.string.mode_proxy_help)
                    }
                }
                return@Column
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().semantics { contentDescription = contextMode }) {
                listOf(false, true).forEachIndexed { index, proxy ->
                    SegmentedButton(selected = options.proxy == proxy,
                        enabled = !active && !saving && status != null,
                        onClick = {
                            options = options.copy(proxy = proxy,
                                filter = if (!proxy && options.filter == AdFilter.LOCAL) AdFilter.OFF else options.filter)
                        }, shape = SegmentedButtonDefaults.itemShape(index, 2),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = colors.secondaryContainer,
                            activeContentColor = colors.primary,
                            disabledActiveContainerColor = colors.secondaryContainer,
                            disabledActiveContentColor = colors.primary,
                            disabledInactiveContentColor = secondary
                        ), modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(if (proxy) R.string.mode_proxy else R.string.mode_vpn))
                    }
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                val failure = level == "LEVEL_AUTH_FAILED" || proxyProblem && info.getString("status") == "error"
                key(online) { SessionClock(if (online) info.getLong("started") else 0L) }
                Text(stringResource(when {
                    status == null && unavailable -> R.string.proxy_service_unavailable
                    status == null -> R.string.service_loading
                    else -> title
                }), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = if (online || failure) accent else secondary,
                    style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                ProfileMap(selected?.name)
            }
            selected?.let { profile ->
                Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge).background(colors.surface)
                    .clickable(enabled = !active && !saving, role = Role.Button,
                        onClickLabel = stringResource(R.string.server_choose)) { picking = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(if (online) R.string.active_server else R.string.home_profile),
                            color = secondary, style = MaterialTheme.typography.labelMedium)
                        Text(remember(profile.name) { Servers.flag(profile.name) } + profile.name,
                            style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    delays[profile.getUUIDString()]?.let { Text("$it ms", color = secondary) }
                    if (!active) Icon(painterResource(R.drawable.home_next), null, tint = colors.primary)
                }
            }
            if (picking && !active && !saving) {
                ModalBottomSheet(onDismissRequest = { picking = false }, containerColor = colors.surface,
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                    var query by rememberSaveable { mutableStateOf("") }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).imePadding()) {
                        Text(stringResource(R.string.server_choose), style = MaterialTheme.typography.headlineSmall)
                        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            singleLine = true, shape = MaterialTheme.shapes.large,
                            label = { Text(stringResource(R.string.profile_search)) })
                        val matches = remember(profiles, query) { profiles.filter { it.name.contains(query.trim(), true) } }
                        if (matches.isEmpty()) Text(stringResource(R.string.none_found), Modifier.padding(bottom = 24.dp))
                        LazyColumn(Modifier.fillMaxWidth().selectableGroup().padding(bottom = 12.dp)) {
                            items(matches, key = { it.getUUIDString() }) { profile ->
                                val chosen = selected?.getUUIDString() == profile.getUUIDString()
                                Row(Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton, onClick = {
                                    select(profile)
                                    prefs.edit().putString("profile", profile.getUUIDString()).apply()
                                    picking = false
                                }).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(Servers.flag(profile.name) + profile.name, Modifier.weight(1f),
                                        style = MaterialTheme.typography.titleMedium)
                                    RadioButton(chosen, onClick = null)
                                }
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SpeedGauge(R.string.home_download, if (online) downloadRate else 0L)
                SpeedGauge(R.string.home_upload, if (online) uploadRate else 0L)
            }
            Button(onClick = {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (active) startActivity(Intent(requireContext(), DisconnectVPN::class.java))
                else save(true)
            }, enabled = !saving && status != null, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorResource(if (active) R.color.home_stop else R.color.home_start),
                    contentColor = colorResource(android.R.color.white))) {
                Icon(painterResource(R.drawable.home_power), null, Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(if (active) R.string.mode_disconnect else R.string.mode_connect),
                    style = MaterialTheme.typography.titleMedium)
            }
            if (options.ports || info.getString("status") == "running") Endpoints(info)
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth()) {
                    FilterCard(active, info)
                    HorizontalDivider(Modifier.padding(start = 52.dp))
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button,
                        onClickLabel = stringResource(if (expanded) R.string.less_options else R.string.more_options)) {
                            expanded = !expanded
                        }.heightIn(min = 60.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BadgeIcon(R.drawable.home_settings)
                        Text(stringResource(R.string.home_options), Modifier.weight(1f), fontWeight = FontWeight.Medium)
                        Icon(painterResource(if (expanded) R.drawable.home_up else R.drawable.home_down), null, tint = secondary)
                    }
                    if (expanded) Column(Modifier.padding(horizontal = 16.dp)) { Controls(active) }
                }
            }
            if (online && (!options.proxy || info.getBoolean("http"))) {
                key(info.getLong("started")) { ExitCheck(info) }
            }
            TextButton(onClick = { startActivity(Intent(requireContext(), LogWindow::class.java)) }) {
                Text(stringResource(R.string.home_log))
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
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
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { open = true }
            .heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            BadgeIcon(R.drawable.home_connect)
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.filter_title), fontWeight = FontWeight.Medium)
                Text(stringResource(selected.second), color = secondary, style = MaterialTheme.typography.bodyMedium)
                if (info.containsKey("blocked")) Text(stringResource(R.string.filter_count,
                    info.getLong("blocked")), color = colorResource(R.color.home_success), style = MaterialTheme.typography.bodyMedium)
            }
            Icon(painterResource(R.drawable.home_down), null, tint = secondary)
        }
        if (open) ModalBottomSheet(onDismissRequest = { if (!saving) open = false },
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            var draft by rememberSaveable(options.filter, options.proxy, active) { mutableStateOf(options.filter) }
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup().padding(horizontal = 20.dp)) {
                Text(stringResource(R.string.filter_title), style = MaterialTheme.typography.titleLarge)
                choices.filter { options.proxy || it.first != AdFilter.LOCAL }.forEach { (mode, label, hint) ->
                    val chosen = mode == draft
                    Row(Modifier.fillMaxWidth().selectable(chosen, enabled = !active && !saving && status != null,
                        role = Role.RadioButton, onClick = { draft = mode })
                        .heightIn(min = 56.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(chosen, onClick = null, enabled = !active && !saving)
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(stringResource(label), fontWeight = FontWeight.Medium)
                            Text(stringResource(hint), color = secondary, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (draft.usesDns()) Text(stringResource(R.string.filter_notice),
                    style = MaterialTheme.typography.bodySmall, color = secondary)
                if (active) Text(stringResource(R.string.filter_locked), Modifier.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
                else Button(onClick = { save(false, options.copy(filter = draft)) { open = false } },
                    enabled = status != null && !saving,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).heightIn(min = 48.dp)) { Text(stringResource(R.string.proxy_apply)) }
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
            modifier = Modifier.padding(end = 12.dp).size(24.dp))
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
        Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled && !saving, role = Role.Switch, onValueChange = change).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f))
            Switch(checked, null, enabled = enabled && !saving)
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
        Surface(shape = MaterialTheme.shapes.large) {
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
                Text(label, style = MaterialTheme.typography.labelMedium, color = colorResource(R.color.home_secondary))
                Text("127.0.0.1:$port", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
            }
            TextButton(onClick = {
                val clipboard = requireContext().getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText(label, "$scheme://127.0.0.1:$port"))
                toast(getString(R.string.proxy_copied))
            }, enabled = (port.toIntOrNull() ?: 0) in 1024..65535) { Text(stringResource(android.R.string.copy)) }
        }
    }
}
