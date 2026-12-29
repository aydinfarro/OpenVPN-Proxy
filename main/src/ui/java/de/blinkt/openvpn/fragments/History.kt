package de.blinkt.openvpn.fragments

import android.content.*
import android.os.*
import android.text.format.Formatter
import android.widget.TextView
import androidx.lifecycle.*
import de.blinkt.openvpn.R
import de.blinkt.openvpn.core.*
import kotlinx.coroutines.*

internal object History {
    @JvmStatic fun attach(owner: LifecycleOwner, label: TextView) {
        val context = label.context
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var refresh: Job? = null
                val listener = object : ServiceConnection {
                    override fun onServiceDisconnected(name: ComponentName?) { refresh?.cancel() }
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val service = IOpenVPNServiceInternal.Stub.asInterface(binder) ?: return
                        refresh?.cancel()
                        refresh = launch {
                            while (isActive) {
                                val data = try { withContext(Dispatchers.IO) { service.localProxyStatus } }
                                    catch (_: RemoteException) { break } ?: break
                                val start = data.getLong("started")
                                val now = if (start > 0) SystemClock.elapsedRealtime() - start else 0
                                val duration = Servers.duration((data.getLong("totalTime") + now) / 1000)
                                fun bytes(key: String) = Formatter.formatShortFileSize(context, data.getLong(key))
                                label.text = if (data.getLong("sessions") == 0L) context.getString(R.string.stats_empty)
                                else context.getString(R.string.history_detail, data.getLong("sessions"),
                                    data.getLong("interruptions"), bytes("totalDown"), bytes("totalUp"),
                                    data.getLong("totalBlocked"), duration)
                                delay(2000)
                            }
                        }
                    }
                }
                val intent = Intent(context, OpenVPNService::class.java).setAction(OpenVPNService.START_SERVICE)
                if (context.bindService(intent, listener, Context.BIND_AUTO_CREATE)) {
                    try { awaitCancellation() } finally { context.unbindService(listener) }
                }
            }
        }
    }
}
