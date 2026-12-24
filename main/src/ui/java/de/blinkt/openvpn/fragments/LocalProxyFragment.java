package de.blinkt.openvpn.fragments;

import android.content.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.annotation.NonNull;
import androidx.fragment.app.Fragment;
import com.google.android.material.switchmaterial.SwitchMaterial;
import de.blinkt.openvpn.R;
import de.blinkt.openvpn.VpnProfile;
import de.blinkt.openvpn.LaunchVPN;
import de.blinkt.openvpn.activities.DisconnectVPN;
import de.blinkt.openvpn.activities.LogWindow;
import de.blinkt.openvpn.activities.ConfigConverter;
import de.blinkt.openvpn.core.ProfileManager;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import java.util.ArrayList;
import de.blinkt.openvpn.core.IOpenVPNServiceInternal;
import de.blinkt.openvpn.core.OpenVPNService;

/** Local proxy controls; the VPN service owns all settings and runtime state. */
public class LocalProxyFragment extends Fragment {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private IOpenVPNServiceInternal service;
    private boolean bound;
    private SwitchMaterial enabled, socks, http;
    private RadioGroup mode;
    private Spinner profiles;
    private Button action;
    private CheckBox askLogin;
    private TextView tunnel;
    private final ActivityResultLauncher<String[]> importer = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri != null) startActivity(new Intent(requireContext(), ConfigConverter.class)
                        .setAction(ConfigConverter.IMPORT_PROFILE).setData(uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            });
    private EditText socksPort, httpPort;
    private TextView status, details, traffic;
    private View apply;
    private Bundle latest;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IOpenVPNServiceInternal.Stub.asInterface(binder);
            refresh(true);
            handler.post(poll);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            if (getView() != null) { status.setText(R.string.proxy_service_unavailable); apply.setEnabled(false); action.setEnabled(false); }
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
        mode = view.findViewById(R.id.mode);
        profiles = view.findViewById(R.id.profile_picker);
        askLogin = view.findViewById(R.id.ask_login);
        profiles.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View row, int index, long id) {
                VpnProfile profile = (VpnProfile) parent.getItemAtPosition(index);
                askLogin.setVisibility(profile.isUserPWAuth() ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { askLogin.setVisibility(View.GONE); }
        });
        tunnel = view.findViewById(R.id.tunnel_status);
        action = view.findViewById(R.id.tunnel_action);
        view.findViewById(R.id.open_log).setOnClickListener(v ->
                startActivity(new Intent(requireContext(), LogWindow.class)));
        mode.setOnCheckedChangeListener((group, id) -> updateOptions(view));
        enabled.setOnCheckedChangeListener((button, checked) -> updateOptions(view));
        socksPort = view.findViewById(R.id.proxy_socks_port);
        httpPort = view.findViewById(R.id.proxy_http_port);
        status = view.findViewById(R.id.proxy_status);
        details = view.findViewById(R.id.proxy_details);
        traffic = view.findViewById(R.id.proxy_traffic);
        apply = view.findViewById(R.id.proxy_apply);
        apply.setOnClickListener(v -> save(false));
        action.setOnClickListener(v -> {
            if (latest == null) return;
            if (latest.getBoolean("vpnActive")) {
                startActivity(new Intent(requireContext(), DisconnectVPN.class));
            } else if (profiles.getSelectedItem() == null) {
                importer.launch(new String[]{"*/*"});
            } else save(true);
        });
        view.findViewById(R.id.proxy_copy_socks).setOnClickListener(v -> copy("socks5h", "socksPort"));
        view.findViewById(R.id.proxy_copy_http).setOnClickListener(v -> copy("http", "httpPort"));
        return view;
    }

    private boolean proxyOnly() { return mode.getCheckedRadioButtonId() == R.id.proxy_only; }

    private void updateOptions(View view) {
        enabled.setVisibility(proxyOnly() ? View.GONE : View.VISIBLE);
        ((TextView)view.findViewById(R.id.mode_help)).setText(proxyOnly() ? R.string.mode_proxy_help : R.string.mode_vpn_help);
        view.findViewById(R.id.proxy_options).setVisibility(proxyOnly() || enabled.isChecked() ? View.VISIBLE : View.GONE);
    }

    @Override public void onResume() {
        super.onResume();
        ArrayList<VpnProfile> items = new ArrayList<>(ProfileManager.getInstance(requireContext()).getProfiles());
        items.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        String id = requireContext().getSharedPreferences("connection_ui", 0).getString("profile", "");
        ArrayAdapter<VpnProfile> adapter = new ArrayAdapter<>(requireContext(), android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        profiles.setAdapter(adapter);
        for (int i = 0; i < items.size(); i++)
            if (id.equals(items.get(i).getUUIDString())) profiles.setSelection(i);
        refresh(false);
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
            enabled.setChecked(result.getBoolean("enabled") && !result.getBoolean("proxyOnly"));
            socks.setChecked(result.getBoolean("socks"));
            http.setChecked(result.getBoolean("http"));
            mode.check(result.getBoolean("proxyOnly") ? R.id.proxy_only : R.id.mode_vpn);
            updateOptions(requireView());
            socksPort.setText(String.valueOf(result.getInt("socksPort")));
            httpPort.setText(String.valueOf(result.getInt("httpPort")));
        }
        boolean active = result.getBoolean("vpnActive");
        for (int i = 0; i < mode.getChildCount(); i++) mode.getChildAt(i).setEnabled(!active);
        profiles.setEnabled(!active);
        askLogin.setEnabled(!active);
        if (active && proxyOnly() != result.getBoolean("proxyOnly"))
            mode.check(result.getBoolean("proxyOnly") ? R.id.proxy_only : R.id.mode_vpn);
        action.setEnabled(true);
        action.setText(active ? R.string.mode_disconnect : profiles.getCount() == 0 ? R.string.mode_import : R.string.mode_connect);
        int label;
        switch (result.getString("level", "")) {
            case "LEVEL_CONNECTED": label = R.string.state_connected; break;
            case "LEVEL_CONNECTING_NO_SERVER_REPLY_YET": label = R.string.state_wait; break;
            case "LEVEL_CONNECTING_SERVER_REPLIED": label = R.string.state_connecting; break;
            case "LEVEL_NONETWORK": label = R.string.state_nonetwork; break;
            case "LEVEL_AUTH_FAILED": label = R.string.mode_auth_failed; break;
            case "LEVEL_VPNPAUSED": label = R.string.state_userpause; break;
            case "LEVEL_WAITING_FOR_USER_INPUT": label = R.string.mode_input; break;
            default: label = active ? R.string.state_connecting : R.string.mode_idle;
        }
        tunnel.setText(getString(label) + (active ? "\n" + getString(R.string.mode_locked) : ""));
        apply.setEnabled(true);
        requireView().findViewById(R.id.proxy_card).setVisibility(result.getBoolean("enabled") ? View.VISIBLE : View.GONE);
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

    private void save(boolean connect) {
        Bundle values = new Bundle(latest);
        if (proxyOnly() || enabled.isChecked()) try {
            values.putInt("socksPort", Integer.parseInt(socksPort.getText().toString().trim()));
            values.putInt("httpPort", Integer.parseInt(httpPort.getText().toString().trim()));
        } catch (NumberFormatException e) { toast(getString(R.string.proxy_bad_port)); return; }
        values.putBoolean("enabled", proxyOnly() || enabled.isChecked());
        values.putBoolean("socks", socks.isChecked());
        values.putBoolean("http", http.isChecked());
        values.putBoolean("proxyOnly", proxyOnly());

        if (service == null) return;
        try {
            Bundle result = service.configureLocalProxy(values);
            String validationError = result.getString("validationError");
            if (validationError != null) toast(validationError);
            else {
                render(result, true);
                VpnProfile profile = (VpnProfile) profiles.getSelectedItem();
                if (profile != null) requireContext().getSharedPreferences("connection_ui", 0).edit()
                        .putString("profile", profile.getUUIDString()).apply();
                if (!connect) toast(getString(R.string.proxy_saved));
                else if (profile != null && !result.getBoolean("vpnActive")) {
                    startActivity(new Intent(requireContext(), LaunchVPN.class).setAction(Intent.ACTION_MAIN)
                            .putExtra(LaunchVPN.EXTRA_KEY, profile.getUUIDString())
                            .putExtra(LaunchVPN.EXTRA_ASK_LOGIN, askLogin.isChecked())
                            .putExtra(OpenVPNService.EXTRA_START_REASON, "Connection tab"));
                }
            }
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
