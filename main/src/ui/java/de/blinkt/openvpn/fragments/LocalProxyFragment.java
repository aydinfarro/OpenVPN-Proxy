package de.blinkt.openvpn.fragments;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.*;
import android.os.*;
import android.view.*;
import android.view.animation.DecelerateInterpolator;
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
import de.blinkt.openvpn.core.VpnStatus;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import java.util.ArrayList;
import java.util.Locale;
import de.blinkt.openvpn.core.IOpenVPNServiceInternal;
import de.blinkt.openvpn.core.OpenVPNManagement;
import de.blinkt.openvpn.core.OpenVPNService;
import de.blinkt.openvpn.views.CountryLocator;
import de.blinkt.openvpn.views.CountryMapView;
import de.blinkt.openvpn.views.FlagBadgeView;
import de.blinkt.openvpn.views.SpeedGaugeView;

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
    private boolean expanded;
    private TextView sessionTimer, downloadValue, uploadValue;
    private CountryMapView mapView;
    private FlagBadgeView flagBadge;
    private SpeedGaugeView downloadGauge, uploadGauge;
    private ValueAnimator downloadAnimator, uploadAnimator, buttonTintAnimator;
    private long connectedSinceMs;
    private long lastDownTotal = -1, lastUpTotal = -1, lastTotalsAtMs, lastByteCountAtMs;

    private final VpnStatus.ByteCountListener byteCountListener = (in, out, diffIn, diffOut) -> {
        lastByteCountAtMs = System.currentTimeMillis();
        float downMbps = (float) (diffIn * 8.0 / (OpenVPNManagement.mBytecountInterval * 1_000_000.0));
        float upMbps = (float) (diffOut * 8.0 / (OpenVPNManagement.mBytecountInterval * 1_000_000.0));
        android.app.Activity activity = getActivity();
        if (activity == null) return;
        activity.runOnUiThread(() -> {
            if (getView() == null) return;
            animateSpeed(downloadGauge, downloadValue, downMbps, true);
            animateSpeed(uploadGauge, uploadValue, upMbps, false);
        });
    };

    private void expandOptions(View root, boolean show) {
        expanded = show;
        View controls = root.findViewById(R.id.advanced_controls);
        Button toggle = root.findViewById(R.id.expand_options);
        toggle.setText(show ? R.string.home_close_options : R.string.home_options);
        ((ImageView) root.findViewById(R.id.options_arrow)).animate()
                .rotation(show ? 180f : 0f).setDuration(200).start();
        controls.animate().cancel();
        float shift = 8 * getResources().getDisplayMetrics().density;
        if (show) {
            controls.setVisibility(View.VISIBLE);
            controls.setAlpha(0f);
            controls.setTranslationY(-shift);
            controls.animate().alpha(1f).translationY(0f).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        } else if (controls.getVisibility() == View.VISIBLE) {
            controls.animate().alpha(0f).translationY(-shift).setDuration(160)
                    .withEndAction(() -> {
                        if (!expanded) {
                            controls.setVisibility(View.GONE);
                            controls.setAlpha(1f);
                            controls.setTranslationY(0f);
                        }
                    }).start();
        } else {
            controls.setVisibility(View.GONE);
        }
    }

    @Override public void onSaveInstanceState(@NonNull Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("expanded", expanded);
    }

    private void unavailable() {
        latest = null;
        connectedSinceMs = 0;
        lastDownTotal = lastUpTotal = -1;
        tunnel.setText(R.string.proxy_service_unavailable);
        apply.setEnabled(false);
        action.setEnabled(false);
        requireView().findViewById(R.id.proxy_card).setVisibility(View.GONE);
        if (sessionTimer != null) sessionTimer.setText("00:00:00");
        if (mapView != null) mapView.setConnectionState(CountryMapView.STATE_IDLE);
        if (downloadGauge != null) animateSpeed(downloadGauge, downloadValue, 0f, true);
        if (uploadGauge != null) animateSpeed(uploadGauge, uploadValue, 0f, false);
    }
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
            handler.removeCallbacks(poll);
            handler.postDelayed(poll, 1000);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
            if (getView() != null) unavailable();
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
        expandOptions(view, state == null ? expanded : state.getBoolean("expanded"));
        view.findViewById(R.id.expand_options).setOnClickListener(v -> expandOptions(view, !expanded));
        enabled = view.findViewById(R.id.proxy_enabled);
        socks = view.findViewById(R.id.proxy_socks);
        http = view.findViewById(R.id.proxy_http);
        mode = view.findViewById(R.id.mode);
        profiles = view.findViewById(R.id.profile_picker);
        askLogin = view.findViewById(R.id.ask_login);
        profiles.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View row, int index, long id) {
                VpnProfile profile = (VpnProfile) parent.getItemAtPosition(index);
                askLogin.setChecked(requireContext().getSharedPreferences("connection_ui", 0)
                        .getBoolean("ask_" + profile.getUUIDString(), false));
                askLogin.setVisibility(profile.isUserPWAuth() ? View.VISIBLE : View.GONE);
                updateLocation(profile);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {
                askLogin.setVisibility(View.GONE);
                updateLocation(null);
            }
        });
        tunnel = view.findViewById(R.id.tunnel_status);
        action = view.findViewById(R.id.tunnel_action);
        sessionTimer = view.findViewById(R.id.session_timer);
        mapView = view.findViewById(R.id.country_map);
        flagBadge = view.findViewById(R.id.location_flag);
        downloadGauge = view.findViewById(R.id.download_gauge);
        uploadGauge = view.findViewById(R.id.upload_gauge);
        downloadValue = view.findViewById(R.id.download_value);
        uploadValue = view.findViewById(R.id.upload_value);
        View premium = view.findViewById(R.id.premium_pill);
        premium.setOnClickListener(v -> toast(getString(R.string.home_premium_unavailable)));
        view.findViewById(R.id.gear_button).setOnClickListener(v -> {
            androidx.viewpager2.widget.ViewPager2 pager = requireActivity().findViewById(R.id.pager);
            if (pager != null && pager.getAdapter() != null && pager.getAdapter().getItemCount() > 3)
                pager.setCurrentItem(3, true);
        });
        pressScale(action);
        pressScale(premium);
        pressScale(view.findViewById(R.id.gear_button));
        if (state == null) animateEntrance(view);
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
        boolean ports = proxyOnly() || enabled.isChecked();
        if (latest != null) {
            boolean running = latest.getBoolean("vpnActive");
            view.findViewById(R.id.proxy_card).setVisibility(latest.getBoolean("enabled")
                    && (running || profiles.getCount() > 0 && ports) ? View.VISIBLE : View.GONE);
            ((TextView)view.findViewById(R.id.mode_help)).setText(running ? getString(R.string.mode_locked)
                    : getString(proxyOnly() ? R.string.mode_proxy_help : R.string.mode_vpn_help));
        }
        enabled.setVisibility(proxyOnly() ? View.GONE : View.VISIBLE);
        view.findViewById(R.id.proxy_options).setVisibility(ports ? View.VISIBLE : View.GONE);
    }

    @Override public void onResume() {
        super.onResume();
        VpnStatus.addByteCountListener(byteCountListener);
        ArrayList<VpnProfile> items = new ArrayList<>(ProfileManager.getInstance(requireContext()).getProfiles());
        items.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        String id = requireContext().getSharedPreferences("connection_ui", 0).getString("profile", "");
        ArrayAdapter<VpnProfile> adapter = new ArrayAdapter<>(requireContext(), R.layout.home_profile, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        VpnProfile selected = (VpnProfile) profiles.getSelectedItem();
        if (selected != null) id = selected.getUUIDString();
        profiles.setAdapter(adapter);
        for (int i = 0; i < items.size(); i++)
            if (id.equals(items.get(i).getUUIDString())) profiles.setSelection(i);
        refresh(false);
    }

    @Override public void onStart() {
        super.onStart();
        Intent intent = new Intent(requireContext(), OpenVPNService.class).setAction(OpenVPNService.START_SERVICE);
        bound = requireContext().bindService(intent, connection, Context.BIND_AUTO_CREATE);
        if (!bound) unavailable();
    }

    @Override public void onPause() {
        VpnStatus.removeByteCountListener(byteCountListener);
        if (downloadAnimator != null) downloadAnimator.cancel();
        if (uploadAnimator != null) uploadAnimator.cancel();
        if (buttonTintAnimator != null) buttonTintAnimator.cancel();
        super.onPause();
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
        catch (RemoteException e) { unavailable(); }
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
        // Connections can also start from Profiles, shortcuts or Android itself.
        String activeId = VpnStatus.getLastConnectedVPNProfile();
        if (active && activeId != null) {
            for (int i = 0; i < profiles.getCount(); i++) {
                VpnProfile item = (VpnProfile) profiles.getItemAtPosition(i);
                if (activeId.equals(item.getUUIDString()) && profiles.getSelectedItemPosition() != i)
                    profiles.setSelection(i);
            }
        }
        askLogin.setEnabled(!active);
        if (active && proxyOnly() != result.getBoolean("proxyOnly"))
            mode.check(result.getBoolean("proxyOnly") ? R.id.proxy_only : R.id.mode_vpn);
        action.setEnabled(true);
        String caption = getString(active ? R.string.mode_disconnect : profiles.getCount() == 0 ? R.string.mode_import : R.string.mode_connect);
        if (!caption.contentEquals(action.getText())) action.setText(caption);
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
        View root = requireView();
        boolean empty = profiles.getCount() == 0 && !active;
        root.findViewById(R.id.import_help).setVisibility(empty ? View.VISIBLE : View.GONE);
        root.findViewById(R.id.profile_group).setVisibility(profiles.getCount() == 0 ? View.GONE : View.VISIBLE);
        root.findViewById(R.id.options_group).setVisibility(empty ? View.GONE : View.VISIBLE);
        mode.setVisibility(empty ? View.GONE : View.VISIBLE);
        root.findViewById(R.id.mode_help).setVisibility(empty ? View.GONE : View.VISIBLE);
        boolean online = label == R.string.state_connected;
        String title = getString(empty ? R.string.home_start : label);
        if (!title.contentEquals(tunnel.getText())) {
            tunnel.setText(title);
            int statusColor;
            if (online) statusColor = R.color.home_blue;
            else if (label == R.string.mode_auth_failed) statusColor = R.color.home_danger;
            else if (label == R.string.mode_idle) statusColor = R.color.home_secondary;
            else statusColor = R.color.home_ink;
            tunnel.setTextColor(requireContext().getColor(statusColor));
        }
        long nowMs = System.currentTimeMillis();
        SharedPreferences uiPrefs = requireContext().getSharedPreferences("connection_ui", 0);
        if (online) {
            if (connectedSinceMs == 0) {
                connectedSinceMs = uiPrefs.getLong("connected_since", 0);
                if (connectedSinceMs == 0 || connectedSinceMs > nowMs) {
                    connectedSinceMs = nowMs;
                    uiPrefs.edit().putLong("connected_since", connectedSinceMs).apply();
                }
            }
        } else if (connectedSinceMs != 0) {
            connectedSinceMs = 0;
            uiPrefs.edit().remove("connected_since").apply();
        }
        sessionTimer.setText(formatDuration(online && connectedSinceMs > 0 ? nowMs - connectedSinceMs : 0));
        mapView.setConnectionState(online ? CountryMapView.STATE_CONNECTED
                : active ? CountryMapView.STATE_ACTIVE : CountryMapView.STATE_IDLE);
        if (!active) {
            lastDownTotal = lastUpTotal = -1;
            animateSpeed(downloadGauge, downloadValue, 0f, true);
            animateSpeed(uploadGauge, uploadValue, 0f, false);
        } else if (result.containsKey("downloaded") && result.containsKey("uploaded")) {
            long downTotal = result.getLong("downloaded");
            long upTotal = result.getLong("uploaded");
            boolean listenerStale = nowMs - lastByteCountAtMs > 3500;
            if (listenerStale && lastDownTotal >= 0 && downTotal >= lastDownTotal && upTotal >= lastUpTotal) {
                double seconds = (nowMs - lastTotalsAtMs) / 1000.0;
                if (seconds >= 0.5) {
                    animateSpeed(downloadGauge, downloadValue,
                            (float) ((downTotal - lastDownTotal) * 8.0 / seconds / 1_000_000.0), true);
                    animateSpeed(uploadGauge, uploadValue,
                            (float) ((upTotal - lastUpTotal) * 8.0 / seconds / 1_000_000.0), false);
                }
            }
            lastDownTotal = downTotal;
            lastUpTotal = upTotal;
            lastTotalsAtMs = nowMs;
        }
        int tint = requireContext().getColor(active ? R.color.home_stop : R.color.home_start);
        android.content.res.ColorStateList currentTint = action.getBackgroundTintList();
        if (currentTint == null || (currentTint.getDefaultColor() != tint
                && (buttonTintAnimator == null || !buttonTintAnimator.isRunning()))) {
            int from = currentTint == null ? tint : currentTint.getDefaultColor();
            if (buttonTintAnimator != null) buttonTintAnimator.cancel();
            buttonTintAnimator = ValueAnimator.ofObject(new ArgbEvaluator(), from, tint);
            buttonTintAnimator.setDuration(250);
            buttonTintAnimator.addUpdateListener(anim -> action.setBackgroundTintList(
                    android.content.res.ColorStateList.valueOf((Integer) anim.getAnimatedValue())));
            buttonTintAnimator.start();
        }
        apply.setEnabled(true);
        updateOptions(root);
        String current = result.getString("status", "disabled");
        int text;
        switch (current) {
            case "running": text = R.string.proxy_running; break;
            case "error": text = R.string.proxy_error; break;
            case "waiting": text = R.string.proxy_waiting; break;
            case "disconnected": text = R.string.proxy_disconnected; break;
            default: text = R.string.proxy_disabled;
        }
        boolean error = current.equals("error");
        root.findViewById(R.id.proxy_guidance).setVisibility(error ? View.GONE : View.VISIBLE);
        root.findViewById(R.id.proxy_copy_socks).setVisibility(!error && result.getBoolean("socks") ? View.VISIBLE : View.GONE);
        root.findViewById(R.id.proxy_copy_http).setVisibility(!error && result.getBoolean("http") ? View.VISIBLE : View.GONE);
        traffic.setVisibility(current.equals("running") ? View.VISIBLE : View.GONE);
        status.setText(text);
        String addresses = error ? result.getString("error", "") : getString(R.string.proxy_endpoints,
                result.getBoolean("socks") ? "127.0.0.1:" + result.getInt("socksPort") : getString(R.string.proxy_off),
                result.getBoolean("http") ? "127.0.0.1:" + result.getInt("httpPort") : getString(R.string.proxy_off));
        if (!addresses.contentEquals(details.getText())) details.setText(addresses);
        traffic.setText(getString(R.string.proxy_stats, result.getInt("connections"),
                android.text.format.Formatter.formatShortFileSize(requireContext(), result.getLong("uploaded")),
                android.text.format.Formatter.formatShortFileSize(requireContext(), result.getLong("downloaded"))));
    }

    private void updateLocation(VpnProfile profile) {
        if (flagBadge == null || mapView == null) return;
        if (profile == null) {
            flagBadge.setCountryCode(null);
            mapView.setHighlight(null, null, null);
            return;
        }
        String host = (profile.mConnections != null && profile.mConnections.length > 0)
                ? profile.mConnections[0].mServerName : profile.mServerName;
        CountryLocator.Located located = CountryLocator.INSTANCE.locate(profile.getName(), host);
        flagBadge.setCountryCode(located == null ? null : located.getCountryCode());
        mapView.setHighlight(located == null ? null : located.getCountryCode(),
                located == null ? null : located.getPinLon(),
                located == null ? null : located.getPinLat());
    }

    private void animateSpeed(SpeedGaugeView gauge, TextView label, float targetMbps, boolean download) {
        if (gauge == null || label == null) return;
        gauge.setTargetMbps(targetMbps);
        ValueAnimator animator = download ? downloadAnimator : uploadAnimator;
        float current = gauge.getDisplayedMbps();
        if (Math.abs(targetMbps - current) < 0.05f && (animator == null || !animator.isRunning())) {
            label.setText(formatSpeed(current));
            return;
        }
        if (animator != null) animator.cancel();
        animator = ValueAnimator.ofFloat(current, targetMbps);
        animator.setDuration(320);
        animator.setInterpolator(new DecelerateInterpolator(1.7f));
        animator.addUpdateListener(anim -> {
            float value = (Float) anim.getAnimatedValue();
            gauge.setDisplayedMbps(value);
            label.setText(formatSpeed(value));
        });
        if (download) downloadAnimator = animator; else uploadAnimator = animator;
        animator.start();
    }

    private static String formatSpeed(float mbps) {
        return mbps >= 10f ? String.format(Locale.US, "%.0f", mbps)
                : String.format(Locale.US, "%.1f", mbps);
    }

    private static String formatDuration(long elapsedMs) {
        long totalSeconds = Math.max(0, elapsedMs / 1000);
        return String.format(Locale.US, "%02d:%02d:%02d",
                totalSeconds / 3600, (totalSeconds % 3600) / 60, totalSeconds % 60);
    }

    private void pressScale(View view) {
        view.setOnTouchListener((v, event) -> {
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().cancel();
                    v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(100).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                            .setInterpolator(new DecelerateInterpolator(1.8f)).start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    private void animateEntrance(View root) {
        View[] items = {
                root.findViewById(R.id.home_header),
                root.findViewById(R.id.session_timer),
                root.findViewById(R.id.tunnel_status),
                root.findViewById(R.id.country_map),
                root.findViewById(R.id.profile_group),
                root.findViewById(R.id.mode),
                root.findViewById(R.id.mode_help),
                root.findViewById(R.id.gauges_row),
                root.findViewById(R.id.tunnel_action)
        };
        float offset = 14 * getResources().getDisplayMetrics().density;
        for (int i = 0; i < items.length; i++) {
            View item = items[i];
            if (item == null || item.getVisibility() != View.VISIBLE) continue;
            item.setAlpha(0f);
            item.setTranslationY(offset);
            item.animate().alpha(1f).translationY(0f).setStartDelay(i * 45L).setDuration(280)
                    .setInterpolator(new DecelerateInterpolator(1.6f)).start();
        }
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
                        .putString("profile", profile.getUUIDString())
                        .putBoolean("ask_" + profile.getUUIDString(), askLogin.isChecked()).apply();
                if (!connect) {
                    expandOptions(requireView(), false);
                    toast(getString(R.string.proxy_saved));
                }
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
