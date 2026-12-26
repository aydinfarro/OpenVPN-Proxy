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
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import de.blinkt.openvpn.LaunchVPN
import de.blinkt.openvpn.R
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.activities.*
import de.blinkt.openvpn.core.*

internal data class Options(
    val proxy: Boolean = false, val extra: Boolean = false,
    val socks: Boolean = true, val http: Boolean = true,
    val socksPort: String = "10808", val httpPort: String = "10809"
) {
    val ports get() = proxy || extra
    fun bundle() = Bundle().apply {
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
            b.getInt("socksPort", 10808).toString(), b.getInt("httpPort", 10809).toString())
    }
}

/** Android owns profile authentication and the service lifecycle. No secrets in UI state. */
class ConnectFragment : Fragment() {
    private var service: IOpenVPNServiceInternal? = null
    private var bound = false
    private val handler = Handler(Looper.getMainLooper())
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
    private val poll = object : Runnable {
        override fun run() {
            if (!bound || !isResumed || view == null) return
            try {
                val fresh = service?.localProxyStatus ?: return
                if (status == null || fresh.getBoolean("vpnActive") && status?.getBoolean("vpnActive") != true)
                    options = Options.read(fresh)
                // Binder returns a new Bundle each time. Avoid recomposing idle screens.
                val previous = status
                if (previous == null || previous.size() != fresh.size() ||
                    fresh.keySet().any { previous[it] != fresh[it] }) status = fresh
                if (fresh.getBoolean("vpnActive")) {
                    val id = VpnStatus.getLastConnectedVPNProfile()
                    if (id != null && id != selected?.getUUIDString())
                        profiles.find { it.getUUIDString() == id }?.let(::select)
                }
            } catch (_: RemoteException) { status = null }
            handler.postDelayed(this, 1000)
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IOpenVPNServiceInternal.Stub.asInterface(binder)
            handler.removeCallbacks(poll)
            poll.run()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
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
        handler.removeCallbacks(poll)
        if (bound) requireContext().unbindService(connection)
        bound = false
        service = null
        status = null
        super.onStop()
    }
    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        profiles = ProfileManager.getInstance(requireContext()).profiles.sortedBy { it.name.lowercase() }
        val id = selected?.getUUIDString() ?: prefs.getString("profile", "")
        val current = profiles.find { it.getUUIDString() == id } ?: profiles.firstOrNull()
        if (selected?.getUUIDString() != current?.getUUIDString()) select(current) else selected = current
        handler.removeCallbacks(poll)
        poll.run()
    }
    private fun select(profile: VpnProfile?) {
        selected = profile
        ask = profile?.isUserPWAuth == true && prefs.getBoolean("ask_" + profile.getUUIDString(), false)
    }
    private fun toast(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show()
    private fun save(connect: Boolean) {
        val profile = selected ?: return
        val result = try { service?.configureLocalProxy(options.bundle()) }
            catch (_: RemoteException) { null } ?: return toast(getString(R.string.proxy_service_unavailable))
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
        val online = level == "LEVEL_CONNECTED"
        val title = when {
            empty -> R.string.home_start
            online -> R.string.state_connected
            level == "LEVEL_AUTH_FAILED" -> R.string.mode_auth_failed
            level == "LEVEL_NONETWORK" -> R.string.state_nonetwork
            level == "LEVEL_VPNPAUSED" -> R.string.state_userpause
            level == "LEVEL_WAITING_FOR_USER_INPUT" -> R.string.mode_input
            level == "LEVEL_CONNECTING_NO_SERVER_REPLY_YET" -> R.string.state_wait
            active -> R.string.state_connecting
            else -> R.string.mode_idle
        }
        var expanded by rememberSaveable { mutableStateOf(false) }
        var picker by remember { mutableStateOf(false) }
        val secondary = colorResource(R.color.home_secondary)
        val ink = colorResource(R.color.home_ink)
        Column(Modifier.fillMaxSize().background(colorResource(R.color.home_canvas))
            .verticalScroll(rememberScrollState()).imePadding().padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Image(painterResource(if (online) R.drawable.home_online else if (active) R.drawable.home_pending
                else R.drawable.home_idle), null, Modifier.size(100.dp))
            Text(stringResource(title), color = if (online) colorResource(R.color.home_success) else ink,
                fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 32.sp, textAlign = TextAlign.Center)
            if (empty) Text(stringResource(R.string.home_import_help), color = secondary, textAlign = TextAlign.Center)
            else {
                Row(Modifier.fillMaxWidth().selectableGroup().background(colorResource(R.color.home_track), RoundedCornerShape(16.dp)).padding(4.dp)) {
                    listOf(false, true).forEach { proxy ->
                        val chosen = options.proxy == proxy
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .background(if (chosen) colorResource(R.color.home_segment) else Color.Transparent)
                            .selectable(chosen, enabled = !active, role = Role.RadioButton,
                                onClick = { options = options.copy(proxy = proxy) }).heightIn(min = 48.dp),
                            contentAlignment = Alignment.Center) {
                            Text(stringResource(if (proxy) R.string.mode_proxy else R.string.mode_vpn),
                                color = if (chosen) ink else secondary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Text(stringResource(if (active) R.string.mode_locked else if (options.proxy)
                    R.string.mode_proxy_help else R.string.mode_vpn_help), color = secondary,
                    style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                selected?.let { profile ->
                    Surface(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.clickable(enabled = !active) { picker = true }.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.home_profile), color = secondary, fontSize = 13.sp)
                                Text(profile.name, fontWeight = FontWeight.SemiBold)
                            }
                            if (!active) Icon(painterResource(R.drawable.home_down), null, tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
            Button(onClick = {
                when {
                    active -> startActivity(Intent(requireContext(), DisconnectVPN::class.java))
                    empty -> importer.launch(arrayOf("*/*"))
                    else -> save(true)
                }
            }, enabled = empty || status != null, shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colorResource(if (active) R.color.home_stop else R.color.home_start),
                    contentColor = Color.White)) {
                Text(stringResource(if (active) R.string.mode_disconnect else if (empty) R.string.mode_import else R.string.mode_connect),
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            if (!empty && status == null) Text(stringResource(R.string.proxy_service_unavailable), color = secondary)
            if (!empty && options.ports) Endpoints(info)
            if (!empty) Surface(shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.heightIn(min = 56.dp),
                        verticalAlignment = Alignment.CenterVertically) {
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
        if (picker && !active) AlertDialog(onDismissRequest = { picker = false },
            title = { Text(stringResource(R.string.home_profile)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                profiles.forEach { p -> Text(p.name, Modifier.fillMaxWidth().clickable {
                    select(p); picker = false
                }.padding(vertical = 14.dp), fontWeight = if (p == selected) FontWeight.Bold else FontWeight.Normal) }
            } }, confirmButton = { TextButton(onClick = { picker = false }) { Text(stringResource(android.R.string.cancel)) } })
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
        TextButton(onClick = { save(false) }, enabled = status != null, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.proxy_apply))
        }
    }

    @Composable private fun Toggle(label: Int, checked: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(label), Modifier.weight(1f))
            Switch(checked, change, enabled = enabled)
        }
    }
    @Composable private fun Port(label: Int, value: String, change: (String) -> Unit) {
        OutlinedTextField(value, { if (it.length <= 5 && it.all(Char::isDigit)) change(it) },
            Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(label)) },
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, fontSize = 12.sp, color = colorResource(R.color.home_secondary))
                Text("127.0.0.1:$port", fontWeight = FontWeight.Medium)
            }
            TextButton(onClick = {
                val clipboard = requireContext().getSystemService(ClipboardManager::class.java)
                clipboard?.setPrimaryClip(ClipData.newPlainText(label, "$scheme://127.0.0.1:$port"))
                toast(getString(R.string.proxy_copied))
            }, enabled = (port.toIntOrNull() ?: 0) in 1024..65535) { Text(stringResource(android.R.string.copy)) }
        }
    }
}
