package de.blinkt.openvpn.fragments

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import de.blinkt.openvpn.R
import kotlinx.coroutines.*
import java.net.*

@Composable internal fun SessionClock(start: Long) {
    val seconds by produceState(0L, start) {
        if (start > 0) while (isActive) {
            val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(0)
            value = elapsed / 1000
            delay(1000 - elapsed % 1000)
        }
    }
    Text(Servers.duration(seconds), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleLarge)
}

@Composable internal fun ExitCheck(info: Bundle) {
    val manager = LocalContext.current.getSystemService(ConnectivityManager::class.java)
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val unavailable = stringResource(R.string.exit_unavailable)
    TextButton(enabled = !busy, onClick = { confirm = true }) {
        Text(if (busy) "…" else result ?: stringResource(R.string.exit_check))
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        text = { Text(stringResource(R.string.exit_disclosure)) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(android.R.string.cancel)) } },
        confirmButton = { TextButton(onClick = {
            confirm = false
            busy = true
            scope.launch {
                result = withContext(Dispatchers.IO) {
                    try { checkAddress(info, requireNotNull(manager)) } catch (_: Exception) { unavailable }
                }
                busy = false
            }
        }) { Text(stringResource(R.string.exit_check)) } })
}

private fun checkAddress(info: Bundle, manager: ConnectivityManager): String {
    val url = URL("https://api.ipify.org/")
    val connection = if (info.getBoolean("proxyOnly")) {
        require(info.getString("status") == "running" && info.getBoolean("http"))
        url.openConnection(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", info.getInt("httpPort"))))
    } else {
        val address = requireNotNull(info.getString("tunnelAddress"))
        val vpn = manager.allNetworks.first { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                manager.getLinkProperties(network)?.linkAddresses?.any { it.address.hostAddress == address } == true
        }
        vpn.openConnection(url, Proxy.NO_PROXY)
    } as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        check(connection.responseCode == 200)
        val ip = connection.inputStream.bufferedReader().use { it.readLine() }.trim()
        require(android.util.Patterns.IP_ADDRESS.matcher(ip).matches())
        return ip
    } finally {
        connection.disconnect()
    }
}
