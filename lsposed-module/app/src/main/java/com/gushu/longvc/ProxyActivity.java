package com.gushu.longvc;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.IOException;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

public final class ProxyActivity extends Activity {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private RootProxyController controller;
    private ProxyProfileStore profileStore;
    private LinearLayout fields;
    private TextView routeStatus;
    private TextView result;
    private Spinner protocols;
    private Spinner dnsResolver;
    private EditText host;
    private EditText port;
    private EditText user;
    private EditText password;
    private EditText sni;
    private EditText url;
    private CheckBox monitor;
    private TextView userLabel;
    private TextView passwordLabel;
    private TextView sniLabel;
    private Button start;
    private Button stop;
    private Button refresh;
    private Button test;
    private Button verify;
    private Button appTest;
    private Button save;
    private Button forget;
    private boolean hasSavedProfile;
    private boolean restoringProfile;
    private boolean busy;
    private boolean stopping;
    private boolean importingEndpoint;
    private int operationId;
    private ConnectivityManager connectivity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshNetwork = () -> {
        if (!busy && !restoringProfile) checkStatus();
    };
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { networkChanged(); }
        @Override public void onLost(Network network) { networkChanged(); }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) { networkChanged(); }
    };

    private void networkChanged() {
        if (connectivity == null) return;
        main.removeCallbacks(refreshNetwork);
        main.postDelayed(refreshNetwork, 1200);
    }

    @Override
    protected void onStart() {
        super.onStart();
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) connectivity.registerDefaultNetworkCallback(networkCallback, main);
        if (!busy && !restoringProfile) checkStatus();
    }

    @Override
    protected void onStop() {
        if (connectivity != null) connectivity.unregisterNetworkCallback(networkCallback);
        connectivity = null;
        main.removeCallbacks(refreshNetwork);
        super.onStop();
    }

    @Override
    protected void attachBaseContext(Context base) {
        Configuration configuration = new Configuration(base.getResources().getConfiguration());
        boolean light = base.getSharedPreferences("studio_appearance", MODE_PRIVATE).getBoolean("light", false);
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (light ? Configuration.UI_MODE_NIGHT_NO : Configuration.UI_MODE_NIGHT_YES);
        super.attachBaseContext(base.createConfigurationContext(configuration));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        controller = new RootProxyController(this);
        profileStore = new ProxyProfileStore(getApplicationContext());
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        ScrollView page = new ScrollView(this);
        layout.addView(page, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        int inset = dp(16);
        fields.setPadding(inset, inset, inset, inset);
        page.addView(fields);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(inset, dp(4), inset, dp(4));
        actions.setBackgroundColor(getColor(R.color.surface_card));
        layout.addView(actions);
        setContentView(layout);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            layout.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets visible = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(visible.left, visible.top, visible.right, visible.bottom);
                actions.setVisibility(insets.isVisible(WindowInsets.Type.ime()) ? View.GONE : View.VISIBLE);
                return WindowInsets.CONSUMED;
            });
            layout.requestApplyInsets();
        }
        fields.addView(button(R.string.proxy_back, this::finish));
        TextView heading = label(R.string.proxy_title);
        heading.setTextAppearance(R.style.PageTitle);
        label(R.string.proxy_intro);
        routeStatus = label(R.string.proxy_idle);
        routeStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        protocols = new Spinner(this);
        protocols.setId(R.id.proxy_protocol_field);
        protocols.setSaveEnabled(false);
        protocols.setMinimumHeight(dp(48));
        TextView protocolLabel = label(R.string.proxy_protocol);
        protocolLabel.setLabelFor(protocols.getId());
        ArrayAdapter<CharSequence> options = ArrayAdapter.createFromResource(
                this, R.array.proxy_protocols, android.R.layout.simple_spinner_item);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        protocols.setAdapter(options);
        fields.addView(protocols);
        host = setupInput(label(R.string.proxy_host), new ProxyHostInput(), R.id.proxy_host_field,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        host.setHint(R.string.proxy_host_hint);
        port = field(R.string.proxy_port, R.id.proxy_port_field, InputType.TYPE_CLASS_NUMBER);
        userLabel = label(R.string.proxy_username);
        user = input(userLabel, R.id.proxy_user_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        passwordLabel = label(R.string.proxy_password);
        password = input(passwordLabel, R.id.proxy_password_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        sniLabel = label(R.string.proxy_sni);
        sni = input(sniLabel, R.id.proxy_sni_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        TextView dnsLabel = label(R.string.proxy_gateway_dns);
        dnsResolver = new Spinner(this);
        dnsResolver.setId(R.id.proxy_gateway_dns_field);
        dnsResolver.setSaveEnabled(false);
        dnsResolver.setMinimumHeight(dp(48));
        dnsLabel.setLabelFor(dnsResolver.getId());
        ArrayAdapter<CharSequence> resolvers = ArrayAdapter.createFromResource(this, R.array.proxy_dns_modes,
                android.R.layout.simple_spinner_item);
        resolvers.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        dnsResolver.setAdapter(resolvers);
        fields.addView(dnsResolver);
        url = field(R.string.proxy_url, R.id.proxy_url_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setText(ProxyProfile.DEFAULT_TEST_URL);
        monitor = new CheckBox(this);
        monitor.setText(R.string.proxy_monitor);
        monitor.setMinHeight(dp(48));
        fields.addView(monitor);
        for (EditText input : new EditText[]{host, port, user, password, sni, url}) input.setSaveEnabled(false);
        for (EditText sensitive : new EditText[]{host, user, password, url}) {
            sensitive.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            sensitive.setImeOptions(sensitive.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                sensitive.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
            }
        }
        protocols.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateProtocolFields(ProxyProfile.Protocol.values()[position]);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        watchHostInput();
        result = label(R.string.proxy_idle);
        result.setVisibility(View.GONE);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        test = button(R.string.proxy_test, this::test);
        verify = button(R.string.proxy_verify, this::verify);
        appTest = button(R.string.proxy_app_test, this::testAppNetwork);
        start = button(R.string.proxy_start, this::confirmStart);
        save = button(R.string.proxy_save_profile, this::saveProfile);
        forget = button(R.string.proxy_forget_profile, this::forgetProfile);
        fields.addView(test);
        fields.addView(verify);
        fields.addView(appTest);
        fields.addView(start);
        LinearLayout storageActions = new LinearLayout(this);
        storageActions.addView(save, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        storageActions.addView(forget, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        fields.addView(storageActions);
        refresh = button(R.string.refresh, this::checkStatus);
        stop = button(R.string.proxy_stop, () -> run(controller::stop, false, true));
        actions.addView(refresh, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        actions.addView(stop, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 2));
        restoreProfile();
    }

    private void restoreProfile() {
        restoringProfile = true;
        setFormEnabled(false);
        setButtons(false);
        WORKER.execute(() -> {
            ProxyProfileStore.Saved saved = null;
            boolean unreadable = false;
            try {
                saved = profileStore.load();
            } catch (Exception failure) {
                unreadable = true;
            }
            ProxyProfileStore.Saved loaded = saved;
            boolean loadFailed = unreadable;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                restoringProfile = false;
                hasSavedProfile = loaded != null || loadFailed;
                if (loaded != null) {
                    applyProfile(loaded.profile());
                    url.setText(loaded.url());
                    monitor.setChecked(loaded.monitor());
                } else if (loadFailed) {
                    result.setVisibility(View.VISIBLE);
                    result.setText(R.string.proxy_profile_unreadable);
                }
                setFormEnabled(true);
                setButtons(!busy);
                if (!busy && connectivity != null) checkStatus();
            });
        });
    }

    private void saveProfile() {
        ProxyProfile profile = profile();
        if (profile == null) return;
        String address = value(url).trim();
        if (!address.isEmpty() || monitor.isChecked()) address = testAddress();
        if (address == null) return;
        ProxyProfileStore.Saved snapshot = new ProxyProfileStore.Saved(profile, address, monitor.isChecked());
        run(() -> {
            try {
                profileStore.save(snapshot);
                return "profile_saved";
            } catch (Exception failure) {
                return "profile_save_failed";
            }
        }, false);
    }

    private void forgetProfile() {
        run(() -> {
            try {
                profileStore.forget();
                return "profile_forgotten";
            } catch (Exception failure) {
                return "profile_forget_failed";
            }
        }, false);
    }

    private void confirmStart() {
        ProxyProfile profile = profile();
        if (profile == null) return;
        boolean automaticChecks = monitor.isChecked();
        String address = value(url).trim().isEmpty() && !automaticChecks ? "" : testAddress();
        if (address == null) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.proxy_confirmation)
                .setMessage(address.isEmpty() ? R.string.proxy_confirmation_detail : R.string.proxy_confirmation_test)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.proxy_start,
                        (dialog, which) -> {
                            long generation = RootProxyController.submissionGeneration();
                            run(() -> controller.start(profile, address, automaticChecks, generation), false);
                        })
                .show();
    }

    private void test() {
        ProxyProfile profile = profile();
        if (profile == null) return;
        String address = testAddress();
        long generation = RootProxyController.submissionGeneration();
        if (address != null) run(() -> controller.test(profile, address, generation), false);
    }

    private void verify() {
        String address = testAddress();
        long generation = RootProxyController.submissionGeneration();
        if (address != null) run(() -> controller.verify(address, generation), false);
    }

    private void testAppNetwork() {
        String address = testAddress();
        if (address == null) return;
        if (!address.startsWith("https://")) {
            url.setError(getString(R.string.proxy_app_https_required));
            return;
        }
        run(() -> {
            HttpsURLConnection connection = null;
            try {
                connection = (HttpsURLConnection) new URL(address).openConnection(Proxy.NO_PROXY);
                connection.setConnectTimeout(4000);
                connection.setReadTimeout(4000);
                connection.setInstanceFollowRedirects(false);
                return connection.getResponseCode() >= 100 ? "app_response" : "app_failure";
            } catch (UnknownHostException dns) {
                return "app_dns_failed";
            } catch (SSLException tls) {
                return "tls_failed";
            } catch (IOException failure) {
                return "app_failure";
            } finally {
                if (connection != null) connection.disconnect();
            }
        }, false);
    }

    private void checkStatus() {
        runObserved(controller::status, true, false);
    }

    private String testAddress() {
        try {
            String address = ProxyProfile.testUrl(value(url));
            url.setError(null);
            return address;
        } catch (IllegalArgumentException invalid) {
            url.setError(getString(R.string.proxy_url_invalid));
            url.requestFocus();
            return null;
        }
    }

    private ProxyProfile profile() {
        try {
            importEndpoint(value(host));
            ProxyProfile.Protocol protocol = ProxyProfile.Protocol.values()[protocols.getSelectedItemPosition()];
            return new ProxyProfile(protocol, value(host), value(port),
                    user.getVisibility() == View.VISIBLE ? value(user) : "",
                    password.getVisibility() == View.VISIBLE ? value(password) : "",
                    sni.getVisibility() == View.VISIBLE ? value(sni) : "", selectedDns());
        } catch (IllegalArgumentException invalid) {
            result.setVisibility(View.VISIBLE);
            result.setText(R.string.proxy_invalid);
            return null;
        }
    }

    private ProxyDns selectedDns() {
        return ProxyDns.values()[dnsResolver.getSelectedItemPosition()];
    }

    private void updateProtocolFields(ProxyProfile.Protocol protocol) {
        boolean uuid = protocol == ProxyProfile.Protocol.VLESS || protocol == ProxyProfile.Protocol.VMESS;
        userLabel.setText(uuid ? R.string.proxy_uuid : R.string.proxy_username);
        show(userLabel, user, protocol != ProxyProfile.Protocol.HYSTERIA2);
        show(passwordLabel, password, !uuid);
        show(sniLabel, sni, protocol.tls);
    }

    private boolean importEndpoint(String text) {
        ProxyEndpoint endpoint = ProxyEndpoint.parse(text);
        if (endpoint == null) return false;
        ProxyProfile.Protocol protocol = switch (endpoint.scheme()) {
            case "socks5", "socks5h" -> ProxyProfile.Protocol.SOCKS5;
            case "http" -> ProxyProfile.Protocol.HTTP;
            case "https" -> ProxyProfile.Protocol.HTTPS;
            default -> ProxyProfile.Protocol.values()[protocols.getSelectedItemPosition()];
        };
        // Validate the complete update before touching any field.
        ProxyProfile profile = new ProxyProfile(protocol, endpoint.host(), Integer.toString(endpoint.port()),
                endpoint.user(), endpoint.password(), "", selectedDns());
        applyProfile(profile);
        return true;
    }

    private void applyProfile(ProxyProfile profile) {
        importingEndpoint = true;
        try {
            protocols.setSelection(profile.protocol().ordinal());
            updateProtocolFields(profile.protocol());
            dnsResolver.setSelection(profile.dns.ordinal());
            host.setText(profile.server());
            host.setSelection(host.length());
            host.setError(null);
            port.setText(String.format(Locale.ROOT, "%d", profile.port()));
            user.setText(profile.user());
            password.setText(profile.secret());
            sni.setText(profile.certificateName());
        } finally {
            importingEndpoint = false;
        }
    }

    private void watchHostInput() {
        host.addTextChangedListener(new TextWatcher() {
            private String previousHost;

            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {
                previousHost = !importingEndpoint && after > 1 ? text.toString() : null;
            }

            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override public void afterTextChanged(Editable text) {
                if (importingEndpoint || previousHost == null || text.toString().indexOf(':') < 0) return;
                String original = previousHost;
                try {
                    importEndpoint(text.toString());
                } catch (IllegalArgumentException invalid) {
                    importingEndpoint = true;
                    host.setText(original);
                    importingEndpoint = false;
                    host.setError(getString(R.string.proxy_import_invalid));
                }
            }
        });
    }

    private final class ProxyHostInput extends EditText {
        ProxyHostInput() { super(ProxyActivity.this); }

        @Override public boolean onTextContextMenuItem(int id) {
            if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
                ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                ClipData clip = clipboard == null ? null : clipboard.getPrimaryClip();
                CharSequence text = clip == null || clip.getItemCount() != 1 ? null : clip.getItemAt(0).getText();
                if (text != null && text.toString().indexOf(':') >= 0) {
                    try {
                        if (importEndpoint(text.toString())) return true;
                    } catch (IllegalArgumentException invalid) {
                        setError(getString(R.string.proxy_import_invalid));
                        return true;
                    }
                }
            }
            return super.onTextContextMenuItem(id);
        }
    }

    private void run(ProxyTask task, boolean statusOnly) {
        run(task, statusOnly, false);
    }

    private void run(ProxyTask task, boolean statusOnly, boolean recovery) {
        runObserved(() -> new RootProxyController.Observation(task.run(), 0, false), statusOnly, recovery);
    }

    private void runObserved(Callable<RootProxyController.Observation> task, boolean statusOnly, boolean recovery) {
        if (stopping) return;
        int id = ++operationId;
        stopping = recovery;
        busy = true;
        setButtons(false);
        TextView target = statusOnly ? routeStatus : result;
        target.setVisibility(View.VISIBLE);
        target.setText(R.string.proxy_working);
        (recovery ? RootProxyController.RECOVERY_WORKER : WORKER).execute(() -> {
            RootProxyController.Observation observed = new RootProxyController.Observation("unknown", 0, false);
            long begin = SystemClock.elapsedRealtime();
            try {
                observed = task.call();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception unavailable) {
                // Root and core output may contain credentials. Use localized codes.
            }
            long elapsed = SystemClock.elapsedRealtime() - begin;
            RootProxyController.Observation observation = observed;
            String status = observation.code();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || id != operationId) return;
                busy = false;
                stopping = false;
                if ("profile_saved".equals(status)) hasSavedProfile = true;
                if ("profile_forgotten".equals(status)) hasSavedProfile = false;
                setButtons(true);
                if ("response".equals(status)) target.setText(getString(R.string.proxy_response, elapsed));
                else {
                    String message = getString(statusText(status));
                    if (observation.policyLimited()) message += "\n" + getString(R.string.proxy_policy_partial);
                    if (observation.healthSeconds() > 0) {
                        String time = DateFormat.getTimeFormat(this).format(new Date(observation.healthSeconds() * 1000L));
                        message += "\n" + getString(R.string.proxy_health_time, time);
                    }
                    target.setText(message);
                }
                if (connectivity == null) return;
                if (!statusOnly) {
                    checkStatus();
                } else if ("routed".equals(status) || "route_unverified".equals(status)
                        || "recovery_retrying".equals(status)
                        || "healthy".equals(status) || status.startsWith("health_")) {
                    main.removeCallbacks(refreshNetwork);
                    main.postDelayed(refreshNetwork, 8000);
                }
            });
        });
    }

    static int statusText(String status) {
        return switch (status) {
            case "routed" -> R.string.proxy_routed;
            case "verified" -> R.string.proxy_verified;
            case "response_cloudflare" -> R.string.proxy_response_cloudflare;
            case "response_google" -> R.string.proxy_response_google;
            case "verified_cloudflare" -> R.string.proxy_verified_cloudflare;
            case "verified_google" -> R.string.proxy_verified_google;
            case "healthy" -> R.string.proxy_healthy;
            case "health_conflict" -> R.string.proxy_health_conflict;
            case "health_conflict_unknown" -> R.string.proxy_health_conflict_unknown;
            case "health_dns_failed" -> R.string.proxy_health_dns_failed;
            case "health_probe_failed" -> R.string.proxy_health_failed;
            case "route_unverified" -> R.string.proxy_route_unverified;
            case "stop_pending" -> R.string.proxy_stop_pending;
            case "recovery_retrying" -> R.string.proxy_recovery_retrying;
            case "config_timeout" -> R.string.proxy_config_timeout;
            case "app_response" -> R.string.proxy_app_response;
            case "app_dns_failed" -> R.string.proxy_app_dns_failed;
            case "app_failure" -> R.string.proxy_app_failure;
            case "stopped" -> R.string.proxy_stopped;
            case "crash_recovered" -> R.string.proxy_crash_recovered;
            case "already_running" -> R.string.proxy_already_running;
            case "unsupported", "route_unavailable" -> R.string.proxy_device_unsupported;
            case "busy" -> R.string.proxy_busy;
            case "residue", "route_busy" -> R.string.proxy_residue;
            case "competing_proxy" -> R.string.proxy_competing;
            case "conflict_unknown" -> R.string.proxy_conflict_unknown;
            case "cancelled" -> R.string.proxy_cancelled;
            case "start_recovered" -> R.string.proxy_start_recovered;
            case "timeout", "probe_timeout" -> R.string.proxy_timeout;
            case "connection_failed" -> R.string.proxy_connection_failed;
            case "invalid_configuration" -> R.string.proxy_invalid;
            case "auth_failed" -> R.string.proxy_auth_failed;
            case "tls_failed" -> R.string.proxy_tls_failed;
            case "dns_failed" -> R.string.proxy_dns_failed;
            case "tun_probe_failed" -> R.string.proxy_tun_probe_failed;
            case "start_failed" -> R.string.proxy_start_failed;
            case "permission_failed" -> R.string.proxy_permission_failed;
            case "recovery_unverified" -> R.string.proxy_failed;
            case "profile_saved" -> R.string.proxy_profile_saved;
            case "profile_forgotten" -> R.string.proxy_profile_forgotten;
            case "profile_save_failed" -> R.string.proxy_profile_save_failed;
            case "profile_forget_failed" -> R.string.proxy_profile_forget_failed;
            default -> R.string.proxy_unknown;
        };
    }

    private void setButtons(boolean enabled) {
        boolean ready = enabled && !restoringProfile;
        for (Button button : new Button[]{start, refresh, test, verify, appTest, save}) button.setEnabled(ready);
        forget.setEnabled(ready && hasSavedProfile);
        stop.setEnabled(!stopping);
    }

    private void setFormEnabled(boolean enabled) {
        for (View view : new View[]{protocols, host, port, user, password, sni, dnsResolver, url, monitor}) {
            view.setEnabled(enabled);
        }
    }

    private EditText field(int text, int id, int type) {
        return input(label(text), id, type);
    }

    private EditText input(TextView label, int id, int type) {
        return setupInput(label, new EditText(this), id, type);
    }

    private EditText setupInput(TextView label, EditText view, int id, int type) {
        view.setId(id);
        view.setMinHeight(dp(48));
        view.setSingleLine(true);
        view.setInputType(type);
        view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        label.setLabelFor(id);
        fields.addView(view);
        return view;
    }

    private TextView label(int text) {
        TextView view = new TextView(this);
        view.setTextAppearance(R.style.BodyText);
        view.setText(text);
        view.setPadding(0, dp(8), 0, dp(4));
        fields.addView(view);
        return view;
    }

    private Button button(int text, Runnable onClick) {
        Button view = new Button(this);
        view.setText(text);
        view.setAllCaps(false);
        view.setMinHeight(dp(48));
        view.setOnClickListener(v -> onClick.run());
        return view;
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private static void show(TextView label, EditText view, boolean visible) {
        int visibility = visible ? View.VISIBLE : View.GONE;
        label.setVisibility(visibility);
        view.setVisibility(visibility);
    }

    private static String value(EditText input) {
        return input.getText().toString();
    }

    @FunctionalInterface
    private interface ProxyTask {
        String run() throws Exception;
    }
}
