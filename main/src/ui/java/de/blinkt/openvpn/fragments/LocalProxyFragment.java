package de.blinkt.openvpn.fragments;

import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import com.google.android.material.switchmaterial.SwitchMaterial;
import de.blinkt.openvpn.R;
import de.blinkt.openvpn.core.IOpenVPNServiceInternal;
import de.blinkt.openvpn.core.OpenVPNService;

/** Local proxy controls; the VPN service owns all settings and runtime state. */
public class LocalProxyFragment extends Fragment {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private IOpenVPNServiceInternal service;
    private boolean bound;
    private SwitchMaterial enabled, socks, http, proxyOnly;
    private EditText socksPort, httpPort;
    private TextView status, details, traffic;
    private View apply, stop;
    private Bundle latest;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IOpenVPNServiceInternal.Stub.asInterface(binder);
            refresh(true);
            handler.post(poll);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            if (getView() != null) { status.setText(R.string.proxy_service_unavailable); apply.setEnabled(false); stop.setEnabled(false); }
        }
    };
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!bound || getView() == null) return;
            refresh(false);
            handler.postDelayed(this, 1000);
        }
    };

    @Override public View onCreateView(@NonNull LayoutInflater inflater, ViewGroup container, Bundle state) {
        View view = inflater.inflate(R.layout.local_proxy, container, false);
        enabled = view.findViewById(R.id.proxy_enabled);
        socks = view.findViewById(R.id.proxy_socks);
        http = view.findViewById(R.id.proxy_http);
        proxyOnly = view.findViewById(R.id.proxy_only);
        socksPort = view.findViewById(R.id.proxy_socks_port);
        httpPort = view.findViewById(R.id.proxy_http_port);
        status = view.findViewById(R.id.proxy_status);
        details = view.findViewById(R.id.proxy_details);
        traffic = view.findViewById(R.id.proxy_traffic);
        apply = view.findViewById(R.id.proxy_apply);
        stop = view.findViewById(R.id.proxy_stop);
        apply.setOnClickListener(v -> save());
        stop.setOnClickListener(v -> {
            if (latest != null) { Bundle config = new Bundle(latest); config.putBoolean("enabled", false); submit(config); }
        });
        view.findViewById(R.id.proxy_copy_socks).setOnClickListener(v -> copy("socks5h", "socksPort"));
        view.findViewById(R.id.proxy_copy_http).setOnClickListener(v -> copy("http", "httpPort"));
        return view;
    }

    @Override public void onStart() {
        super.onStart();
        Intent intent = new Intent(requireContext(), OpenVPNService.class).setAction(OpenVPNService.START_SERVICE);
        bound = requireContext().bindService(intent, connection, Context.BIND_AUTO_CREATE);
        if (!bound) status.setText(R.string.proxy_service_unavailable);
    }

    @Override public void onStop() {
        handler.removeCallbacks(poll);
        if (bound) requireContext().unbindService(connection);
        bound = false;
        service = null;
        super.onStop();
    }

    private void refresh(boolean form) {
        if (service == null || getView() == null) return;
        try { render(service.getLocalProxyStatus(), form); }
        catch (RemoteException e) { status.setText(R.string.proxy_service_unavailable); }
    }

    private void render(Bundle result, boolean form) {
        latest = result;
        if (form) {
            enabled.setChecked(result.getBoolean("enabled"));
            socks.setChecked(result.getBoolean("socks"));
            http.setChecked(result.getBoolean("http"));
            proxyOnly.setChecked(result.getBoolean("proxyOnly"));
            socksPort.setText(String.valueOf(result.getInt("socksPort")));
            httpPort.setText(String.valueOf(result.getInt("httpPort")));
        }
        proxyOnly.setEnabled(!result.getBoolean("vpnActive"));
        apply.setEnabled(true);
        stop.setEnabled(result.getBoolean("enabled"));
        String current = result.getString("status", "disabled");
        int text;
        switch (current) {
            case "running": text = R.string.proxy_running; break;
            case "error": text = R.string.proxy_error; break;
            case "waiting": text = R.string.proxy_waiting; break;
            case "disconnected": text = R.string.proxy_disconnected; break;
            default: text = R.string.proxy_disabled;
        }
        status.setText(text);
        details.setText(current.equals("error") ? result.getString("error") : getString(R.string.proxy_endpoints,
                result.getBoolean("socks") ? "127.0.0.1:" + result.getInt("socksPort") : getString(R.string.proxy_off),
                result.getBoolean("http") ? "127.0.0.1:" + result.getInt("httpPort") : getString(R.string.proxy_off)));
        traffic.setText(getString(R.string.proxy_stats, result.getInt("connections"),
                android.text.format.Formatter.formatShortFileSize(requireContext(), result.getLong("uploaded")),
                android.text.format.Formatter.formatShortFileSize(requireContext(), result.getLong("downloaded"))));
    }

    private void save() {
        Bundle values = new Bundle();
        try {
            values.putInt("socksPort", Integer.parseInt(socksPort.getText().toString().trim()));
            values.putInt("httpPort", Integer.parseInt(httpPort.getText().toString().trim()));
        } catch (NumberFormatException e) { toast(getString(R.string.proxy_bad_port)); return; }
        values.putBoolean("enabled", enabled.isChecked());
        values.putBoolean("socks", socks.isChecked());
        values.putBoolean("http", http.isChecked());
        values.putBoolean("proxyOnly", proxyOnly.isChecked());
        submit(values);
    }

    private void submit(Bundle values) {
        if (service == null) return;
        try {
            Bundle result = service.configureLocalProxy(values);
            String validationError = result.getString("validationError");
            if (validationError != null) toast(validationError);
            else { render(result, true); toast(getString(R.string.proxy_saved)); }
        } catch (RemoteException e) { toast(getString(R.string.proxy_service_unavailable)); }
    }

    private void copy(String scheme, String key) {
        if (latest == null) return;
        ClipboardManager clipboard = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("Local proxy", scheme + "://127.0.0.1:" + latest.getInt(key)));
        toast(getString(R.string.proxy_copied));
    }

    private void toast(String text) { Toast.makeText(requireContext(), text, Toast.LENGTH_LONG).show(); }
}
