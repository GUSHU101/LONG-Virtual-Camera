package com.gushu.longvc;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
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
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.net.Proxy;
import java.net.URL;
import java.net.UnknownHostException;
import java.util.Date;
import java.util.Locale;
import java.util.List;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLException;

public final class ProxyActivity extends Activity {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService STATUS_WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService LOCATION_WORKER = Executors.newSingleThreadExecutor();
    private RootProxyController controller;
    private ProxyProfileStore profileStore;
    private LinearLayout fields;
    private LinearLayout editor;
    private LinearLayout diagnostics;
    private ScrollView page;
    private TextView routeStatus;
    private TextView proxySwitchState;
    private TextView startupBlockerStatus;
    private TextView startupBlockerDetails;
    private TextView controlResult;
    private TextView startFailureStatus;
    private TextView speedResult;
    private TextView locationStatus;
    private TextView locationCoordinates;
    private TextView timezoneStatus;
    private TextView localeStatus;
    private TextView regionResult;
    private TextView profileResult;
    private TextView diagnosticResult;
    private TextView selectedNodeStatus;
    private TextView connectedNodeStatus;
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
    private Switch proxySwitch;
    private Switch timezoneSwitch;
    private Switch localeSwitch;
    private Button speed;
    private Button lookupLocation;
    private Button copyLocation;
    private Button recover;
    private Button diagnosticToggle;
    private Button refresh;
    private Button test;
    private Button verify;
    private Button appTest;
    private Button save;
    private Button forget;
    private Button chooseNode;
    private Button editNode;
    private Button applyNode;
    private TextView activeResult;
    private RootProxyController.DownloadRequest speedRequest;
    private RootProxyController.SwitchRequest switchRequest;
    private ProxyLocation exitLocation;
    private boolean locating;
    private boolean locationQueued;
    private boolean locationNeedsRefresh;
    private List<ProxyProfileStore.Saved> savedNodes = List.of();
    private ProxyProfileStore.Saved selectedNode;
    private ProxyProfileStore.Saved connectedNode;
    private String connectedSession;
    private boolean profileEdited;
    private boolean unreadableNodes;
    private boolean restoringProfile;
    private boolean controlsReady;
    private boolean busy;
    private boolean stopping;
    private boolean starting;
    private boolean proxyRunning;
    private boolean proxyStateKnown;
    private boolean connectionFailed;
    private boolean timezoneFollow;
    private boolean localeFollow;
    private boolean recoveryRequired;
    private boolean readingStatus;
    private boolean refreshRequested;
    private boolean lastStartBlocked;
    private boolean importingEndpoint;
    private int operationId;
    private int routeRevision;
    private int upstreamRevision;
    private int locationRevision;
    private int locationRequestRevision;
    private ConnectivityManager connectivity;
    private Network defaultNetwork;
    private LinkProperties defaultLinks;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshNetwork = this::checkStatus;
    private record Draft(int protocol, int dns, String host, String port, String user, String password,
                         String sni, String url, boolean monitor, ProxyProfileStore.Saved selected, boolean edited) {}
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { updateDefaultNetwork(network, null); }
        @Override public void onLost(Network network) {
            if (network.equals(defaultNetwork)) updateDefaultNetwork(null, null);
        }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            if (network.equals(defaultNetwork)) updateDefaultNetwork(network, properties);
        }
    };

    private void updateDefaultNetwork(Network network, LinkProperties links) {
        if (connectivity == null) return;
        boolean sameNetwork = Objects.equals(defaultNetwork, network);
        if (!sameNetwork || (defaultLinks != null && links != null && !defaultLinks.equals(links))) {
            if (exitLocation != null || locating) invalidateExitLocation(R.string.proxy_location_network_changed);
            locationNeedsRefresh |= network != null && proxyRunning;
        }
        defaultNetwork = network;
        if (!sameNetwork || links != null) defaultLinks = links;
        main.removeCallbacks(refreshNetwork);
        main.postDelayed(refreshNetwork, 1200);
    }

    @Override
    protected void onStart() {
        super.onStart();
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            Network network = connectivity.getActiveNetwork();
            updateDefaultNetwork(network, network == null ? null : connectivity.getLinkProperties(network));
            connectivity.registerDefaultNetworkCallback(networkCallback, main);
        }
        checkStatus();
    }

    @Override
    protected void onStop() {
        if (connectivity != null) connectivity.unregisterNetworkCallback(networkCallback);
        connectivity = null;
        routeRevision++;
        refreshRequested = false;
        locationQueued = false;
        if (locating) invalidateExitLocation(locationIdle());
        main.removeCallbacks(refreshNetwork);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (speedRequest != null) controller.cancelDownload(speedRequest);
        super.onDestroy();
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
        controller = ((LongVcApplication) getApplication()).proxyController();
        profileStore = new ProxyProfileStore(getApplicationContext());
        LinearLayout layout = vertical();
        buildToolbar(layout);
        page = new ScrollView(this);
        page.setId(R.id.proxy_page);
        page.setFillViewport(true);
        page.setClipToPadding(false);
        layout.addView(page, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));
        LinearLayout content = vertical();
        int gutter = getResources().getDimensionPixelSize(R.dimen.page_gutter);
        content.setPadding(gutter, dp(4), gutter, dp(24));
        content.setFocusableInTouchMode(true);
        content.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        page.addView(content);
        buildControls(content);
        buildProfile(content);
        buildLocation(content);
        buildDiagnostics(content);
        observeUpstreamEdits();
        setContentView(layout);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            layout.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets visible = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(visible.left, visible.top, visible.right, visible.bottom);
                return WindowInsets.CONSUMED;
            });
            layout.requestApplyInsets();
        }
        if (state != null) {
            showEditor(state.getBoolean("editor_open"));
            showDiagnostics(state.getBoolean("diagnostics_open"));
        }
        restoreProfile((Draft) getLastNonConfigurationInstance());
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("editor_open", editor.getVisibility() == View.VISIBLE);
        state.putBoolean("diagnostics_open", diagnostics.getVisibility() == View.VISIBLE);
        super.onSaveInstanceState(state);
    }

    @Override public Object onRetainNonConfigurationInstance() {
        if (restoringProfile) return null;
        return new Draft(protocols.getSelectedItemPosition(), dnsResolver.getSelectedItemPosition(),
                value(host), value(port), value(user), value(password), value(sni), value(url),
                monitor.isChecked(), selectedNode, profileEdited);
    }

    private void buildLocation(LinearLayout content) {
        LinearLayout panel = card(content, 12);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(R.string.proxy_location_heading, R.style.SectionTitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        lookupLocation = button(R.string.proxy_location_lookup, R.style.SecondaryButton, this::lookupExitLocation);
        lookupLocation.setId(R.id.proxy_location_lookup);
        header.addView(lookupLocation, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        panel.addView(header);
        locationStatus = result(panel);
        locationStatus.setId(R.id.proxy_location_status);
        locationStatus.setText(locationIdle());
        locationStatus.setVisibility(View.VISIBLE);
        locationCoordinates = result(panel);
        locationCoordinates.setId(R.id.proxy_location_coordinates);
        locationCoordinates.setTextAppearance(R.style.StatusField);
        locationCoordinates.setTextDirection(View.TEXT_DIRECTION_LTR);
        copyLocation = button(R.string.proxy_location_copy, R.style.SettingsLink, this::copyExitLocation);
        copyLocation.setId(R.id.proxy_location_copy);
        copyLocation.setVisibility(View.GONE);
        panel.addView(copyLocation);
        divider(panel);
        sectionHeading(panel, R.string.proxy_region_heading);
        timezoneSwitch = new Switch(this, null, 0, R.style.ControlSwitch);
        timezoneSwitch.setId(R.id.proxy_timezone_enable);
        timezoneSwitch.setText(R.string.proxy_timezone_enable);
        timezoneSwitch.setOnClickListener(view -> {
            timezoneSwitch.setChecked(timezoneFollow);
            boolean next = !timezoneFollow;
            run(() -> controller.setTimezoneFollow(next), timezoneStatus);
        });
        panel.addView(timezoneSwitch, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        timezoneStatus = result(panel);
        timezoneStatus.setId(R.id.proxy_timezone_status);
        timezoneStatus.setText(R.string.proxy_timezone_hint);
        timezoneStatus.setVisibility(View.VISIBLE);
        divider(panel);
        localeSwitch = new Switch(this, null, 0, R.style.ControlSwitch);
        localeSwitch.setId(R.id.proxy_locale_enable);
        localeSwitch.setText(R.string.proxy_locale_enable);
        localeSwitch.setOnClickListener(view -> {
            localeSwitch.setChecked(localeFollow);
            boolean next = !localeFollow;
            run(() -> controller.setLocaleFollow(next), localeStatus);
        });
        panel.addView(localeSwitch, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT));
        localeStatus = result(panel);
        localeStatus.setId(R.id.proxy_locale_status);
        localeStatus.setText(R.string.proxy_locale_hint);
        localeStatus.setVisibility(View.VISIBLE);
        regionResult = result(panel);
    }

    private void buildToolbar(LinearLayout layout) {
        LinearLayout header = vertical();
        int gutter = getResources().getDimensionPixelSize(R.dimen.page_gutter);
        header.setPadding(gutter, 0, gutter, dp(8));
        layout.addView(header);

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(R.string.proxy_title, R.style.PageTitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.setAccessibilityHeading(true);
        Button back = button(R.string.proxy_back, R.style.SettingsLink, this::finish);
        toolbar.addView(back, new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT));
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        titleParams.setMarginStart(dp(12));
        toolbar.addView(title, titleParams);
        header.addView(toolbar);
    }

    private void buildControls(LinearLayout content) {
        LinearLayout controls = card(content, 0);
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        proxySwitch = new Switch(this, null, 0, R.style.ControlSwitch);
        proxySwitch.setId(R.id.proxy_enable);
        proxySwitch.setText(R.string.proxy_enable);
        proxySwitch.setOnClickListener(view -> {
            proxySwitch.setChecked(proxyRunning);
            dismissKeyboard();
            if (proxyRunning) stopProxy(); else startProxy();
        });
        actions.addView(proxySwitch, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        speed = button(R.string.proxy_speed, R.style.SecondaryButton, this::measureSpeed);
        speed.setId(R.id.proxy_speed);
        speed.setMinWidth(dp(86));
        LinearLayout.LayoutParams speedParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
        speedParams.setMarginStart(dp(8));
        actions.addView(speed, speedParams);
        controls.addView(actions);
        proxySwitchState = text(R.string.toggle_state_unknown, R.style.StatusField);
        proxySwitchState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(proxySwitchState);
        routeStatus = result(controls);
        routeStatus.setId(R.id.proxy_route_status);
        routeStatus.setText(R.string.proxy_idle);
        routeStatus.setVisibility(View.VISIBLE);
        connectedNodeStatus = result(controls);
        connectedNodeStatus.setId(R.id.proxy_connected_node);
        startupBlockerStatus = result(controls);
        startupBlockerStatus.setId(R.id.proxy_startup_blocker);
        startupBlockerStatus.setTextColor(getColor(R.color.warning));
        controlResult = result(controls);
        controlResult.setId(R.id.proxy_connection_result);
        startFailureStatus = result(controls);
        startFailureStatus.setId(R.id.proxy_last_start_failure);
        startFailureStatus.setTextColor(getColor(R.color.warning));
        speedResult = result(controls);
        speedResult.setId(R.id.proxy_speed_result);
        recover = button(R.string.proxy_stop, R.style.DangerButton, this::cancelOrRecover);
        controls.addView(recover);
        recover.setVisibility(View.GONE);
    }

    private void buildProfile(LinearLayout content) {
        LinearLayout panel = card(content, 12);
        sectionHeading(panel, R.string.proxy_configuration);
        selectedNodeStatus = result(panel);
        selectedNodeStatus.setId(R.id.proxy_selected_node);
        selectedNodeStatus.setVisibility(View.VISIBLE);
        LinearLayout actions = actionRow(panel);
        chooseNode = button(R.string.proxy_choose_node, R.style.SecondaryButton, this::chooseNode);
        chooseNode.setId(R.id.proxy_choose_node);
        addAction(actions, chooseNode);
        editNode = button(R.string.proxy_edit_node, R.style.SecondaryButton,
                () -> showEditor(editor.getVisibility() != View.VISIBLE));
        editNode.setId(R.id.proxy_edit_node);
        addAction(actions, editNode);
        applyNode = button(R.string.proxy_apply_node, R.style.PrimaryButton, this::switchNode);
        applyNode.setId(R.id.proxy_apply_node);
        addFullAction(panel, applyNode);
        profileResult = result(panel);
        profileResult.setId(R.id.proxy_node_result);

        editor = vertical();
        panel.addView(editor);
        divider(editor);
        fields = vertical();
        editor.addView(fields);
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
        LinearLayout address = new LinearLayout(this);
        LinearLayout hostColumn = vertical();
        LinearLayout portColumn = vertical();
        address.addView(hostColumn, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        LinearLayout.LayoutParams portParams = new LinearLayout.LayoutParams(dp(72), WRAP_CONTENT);
        portParams.setMarginStart(dp(12));
        address.addView(portColumn, portParams);
        fields.addView(address);
        host = setupInput(hostColumn, label(hostColumn, R.string.proxy_host), new ProxyHostInput(), R.id.proxy_host_field,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        host.setHint(R.string.proxy_host_hint);
        port = setupInput(portColumn, label(portColumn, R.string.proxy_port), new EditText(this), R.id.proxy_port_field,
                InputType.TYPE_CLASS_NUMBER);
        userLabel = label(R.string.proxy_username);
        user = input(userLabel, R.id.proxy_user_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        passwordLabel = label(R.string.proxy_password);
        password = input(passwordLabel, R.id.proxy_password_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        sniLabel = label(R.string.proxy_sni);
        sni = input(sniLabel, R.id.proxy_sni_field, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        for (EditText input : new EditText[]{host, port, user, password, sni}) input.setSaveEnabled(false);
        for (EditText sensitive : new EditText[]{host, user, password}) {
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
                if (diagnosticResult != null) upstreamChanged();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        watchHostInput();
        save = button(R.string.proxy_save_profile, R.style.SecondaryButton, this::saveProfile);
        save.setId(R.id.proxy_save_node);
        forget = button(R.string.proxy_forget_profile, R.style.SettingsLink, this::confirmForget);
        LinearLayout storageActions = actionRow(editor);
        addAction(storageActions, save);
        addAction(storageActions, forget);
        showEditor(false);
    }

    private void buildDiagnostics(LinearLayout content) {
        LinearLayout panel = card(content, 12);
        diagnosticToggle = button(R.string.proxy_diagnostics_open, R.style.SettingsLink,
                () -> showDiagnostics(diagnostics.getVisibility() != View.VISIBLE));
        panel.addView(diagnosticToggle);
        diagnostics = vertical();
        panel.addView(diagnostics);
        startupBlockerDetails = result(diagnostics);
        startupBlockerDetails.setId(R.id.proxy_startup_blocker_detail);
        TextView dnsLabel = label(diagnostics, R.string.proxy_gateway_dns);
        dnsResolver = new Spinner(this);
        dnsResolver.setId(R.id.proxy_gateway_dns_field);
        dnsResolver.setSaveEnabled(false);
        dnsResolver.setMinimumHeight(dp(48));
        dnsLabel.setLabelFor(dnsResolver.getId());
        ArrayAdapter<CharSequence> resolvers = ArrayAdapter.createFromResource(this, R.array.proxy_dns_modes,
                android.R.layout.simple_spinner_item);
        resolvers.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        dnsResolver.setAdapter(resolvers);
        diagnostics.addView(dnsResolver);
        url = setupInput(diagnostics, label(diagnostics, R.string.proxy_url), new EditText(this), R.id.proxy_url_field,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setSaveEnabled(false);
        url.setImeOptions(url.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            url.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        }
        url.setText(ProxyProfile.DEFAULT_TEST_URL);
        monitor = new CheckBox(this);
        monitor.setText(R.string.proxy_monitor);
        monitor.setMinHeight(dp(48));
        diagnostics.addView(monitor);
        label(diagnostics, R.string.proxy_intro);
        label(diagnostics, R.string.proxy_interface_filter_hint);
        test = button(R.string.proxy_test, R.style.SecondaryButton, this::test);
        verify = button(R.string.proxy_verify, R.style.SettingsLink, this::verify);
        appTest = button(R.string.proxy_app_test, R.style.SettingsLink, this::testAppNetwork);
        refresh = button(R.string.refresh, R.style.SettingsLink, this::checkStatus);
        diagnostics.addView(test);
        diagnostics.addView(verify);
        diagnostics.addView(appTest);
        diagnostics.addView(refresh);
        diagnosticResult = result(diagnostics);
        diagnosticResult.setId(R.id.proxy_diagnostic_result);
        showDiagnostics(false);
    }

    private void restoreProfile(Draft draft) {
        restoringProfile = true;
        setFormEnabled(false);
        setButtons(false);
        WORKER.execute(() -> {
            List<ProxyProfileStore.Saved> saved = List.of();
            boolean unreadable = false;
            try {
                saved = profileStore.load();
            } catch (Exception failure) {
                unreadable = true;
            }
            List<ProxyProfileStore.Saved> loaded = saved;
            boolean loadFailed = unreadable;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                savedNodes = loaded;
                unreadableNodes = loadFailed;
                if (draft != null) {
                    protocols.setSelection(draft.protocol());
                    updateProtocolFields(ProxyProfile.Protocol.values()[draft.protocol()]);
                    dnsResolver.setSelection(draft.dns());
                    host.setText(draft.host());
                    port.setText(draft.port());
                    user.setText(draft.user());
                    password.setText(draft.password());
                    sni.setText(draft.sni());
                    url.setText(draft.url());
                    monitor.setChecked(draft.monitor());
                    selectedNode = draft.selected();
                    profileEdited = draft.edited();
                } else if (connectedNode != null) {
                    loadNode(connectedNode);
                } else if (!loaded.isEmpty()) {
                    loadNode(loaded.get(0));
                } else if (loadFailed) {
                    profileResult.setVisibility(View.VISIBLE);
                    profileResult.setText(R.string.proxy_profile_unreadable);
                }
                restoringProfile = false;
                if (draft == null && selectedNode == null) showEditor(true);
                setFormEnabled(true);
                setButtons(!busy);
            });
        });
    }

    private void saveProfile() {
        ProxyProfile profile = profile(profileResult);
        if (profile == null) return;
        String address = value(url).trim();
        if (!address.isEmpty() || monitor.isChecked()) address = testAddress();
        if (address == null) return;
        ProxyProfileStore.Saved snapshot = new ProxyProfileStore.Saved(profile, address, monitor.isChecked());
        run(() -> {
            try {
                profileStore.save(snapshot);
                refreshSavedNodes(snapshot);
                return "profile_saved";
            } catch (Exception failure) {
                return "profile_save_failed";
            }
        }, profileResult);
    }

    private void confirmForget() {
        new AlertDialog.Builder(this).setTitle(R.string.proxy_forget_profile)
                .setMessage(R.string.proxy_forget_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> forgetProfile())
                .show();
    }

    private void forgetProfile() {
        ProxyProfileStore.Saved removal = selectedNode;
        run(() -> {
            try {
                profileStore.forget(removal);
                refreshSavedNodes(null);
                return "profile_forgotten";
            } catch (Exception failure) {
                return "profile_forget_failed";
            }
        }, profileResult);
    }

    private void refreshSavedNodes(ProxyProfileStore.Saved selection) throws Exception {
        List<ProxyProfileStore.Saved> nodes = profileStore.load();
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) return;
            savedNodes = nodes;
            selectedNode = selection;
            profileEdited = selection == null && !value(host).isBlank();
            unreadableNodes = false;
            if (selection != null) showEditor(false);
            if (selection != null) clearConnectionValidation();
            setButtons(!busy);
        });
    }

    private void chooseNode() {
        List<ProxyProfileStore.Saved> nodes = savedNodes;
        String[] labels = new String[nodes.size()];
        for (int i = 0; i < nodes.size(); i++) {
            ProxyProfile profile = nodes.get(i).profile();
            String hostName = profile.server().contains(":") ? "[" + profile.server() + "]" : profile.server();
            labels[i] = getString(R.string.proxy_node_label, i + 1, profile.protocol().name(), hostName, profile.port());
        }
        new AlertDialog.Builder(this).setTitle(R.string.proxy_choose_node)
                .setItems(labels, (dialog, index) -> {
                    dismissKeyboard();
                    loadNode(nodes.get(index));
                    showEditor(false);
                    profileResult.setVisibility(View.GONE);
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void loadNode(ProxyProfileStore.Saved saved) {
        boolean loading = restoringProfile;
        restoringProfile = true;
        selectedNode = saved;
        applyProfile(saved.profile());
        url.setText(saved.url());
        monitor.setChecked(saved.monitor());
        profileEdited = false;
        restoringProfile = loading;
        if (!loading) {
            upstreamRevision++;
            clearConnectionValidation();
            if (!proxyRunning) invalidateExitLocation(locationIdle());
            speedResult.setVisibility(View.GONE);
            diagnosticResult.setVisibility(View.GONE);
        }
        setButtons(!busy);
    }

    private void switchNode() {
        dismissKeyboard();
        ProxyProfile profile = profile(profileResult);
        if (profile == null) return;
        String address = value(url).trim().isEmpty() && !monitor.isChecked() ? "" : testAddress();
        if (address == null) return;
        ProxyProfileStore.Saved node = new ProxyProfileStore.Saved(profile, address, monitor.isChecked());
        long generation = RootProxyController.submissionGeneration();
        RootProxyController.SwitchRequest request = new RootProxyController.SwitchRequest();
        switchRequest = request;
        starting = true;
        run(() -> controller.switchNode(node, generation, request), profileResult);
    }

    private void startProxy() {
        ProxyProfile profile = profile(controlResult);
        if (profile == null) return;
        boolean automaticChecks = monitor.isChecked();
        String address = value(url).trim().isEmpty() && !automaticChecks ? "" : testAddress();
        if (address == null) return;
        page.smoothScrollTo(0, 0);
        long generation = RootProxyController.submissionGeneration();
        starting = true;
        run(() -> controller.start(profile, address, automaticChecks, generation), controlResult);
    }

    private void test() {
        ProxyProfile profile = profile(diagnosticResult);
        if (profile == null) return;
        String address = testAddress();
        long generation = RootProxyController.submissionGeneration();
        if (address != null) run(() -> controller.test(profile, address, generation), diagnosticResult);
    }

    private void measureSpeed() {
        if (speedRequest != null) {
            cancelSpeed(R.string.proxy_speed_cancelling);
            return;
        }
        dismissKeyboard();
        ProxyProfile profile = connectedNode != null ? connectedNode.profile() : profile(speedResult);
        if (profile == null) return;
        long generation = RootProxyController.submissionGeneration();
        RootProxyController.DownloadRequest request = new RootProxyController.DownloadRequest();
        speedRequest = request;
        runObserved(() -> controller.download(profile, generation, request), speedResult, false);
    }

    private void cancelSpeed(int feedback) {
        controller.cancelDownload(speedRequest);
        speedResult.setText(feedback);
        setButtons(!busy);
    }

    private void lookupExitLocation() {
        lookupExitLocation(true);
    }

    private void lookupExitLocation(boolean sync) {
        if (restoringProfile || starting || stopping || recoveryRequired) return;
        if (locating) {
            if (locationRequestRevision != locationRevision) locationQueued = true;
            return;
        }
        boolean throughTun = proxyRunning;
        ProxyProfile profile = throughTun ? null : profile(locationStatus);
        if (!throughTun && profile == null) return;
        locating = true;
        lookupLocation.setEnabled(false);
        clearExitLocation(R.string.proxy_location_loading);
        int revision = locationRevision;
        locationRequestRevision = revision;
        long generation = RootProxyController.submissionGeneration();
        LOCATION_WORKER.execute(() -> {
            RootProxyController.Observation observation = observe(() -> throughTun
                    ? controller.locateTun(generation, sync) : controller.locateProfile(profile, generation));
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                locating = false;
                setButtons(!busy);
                if (connectivity == null) return;
                if (revision == locationRevision) {
                    showExitLocation(observation, throughTun);
                    if ((sync && throughTun) || "location_route_changed".equals(observation.code())) checkStatus();
                }
                if (locationQueued) {
                    locationQueued = false;
                    lookupExitLocation(false);
                }
            });
        });
    }

    private void showExitLocation(RootProxyController.Observation observation, boolean throughTun) {
        ProxyLocation place = observation.location();
        if (place == null) {
            showResult(locationStatus, observation, 0);
            return;
        }
        exitLocation = place;
        String time = DateFormat.getTimeFormat(this).format(new Date());
        String details = getString(throughTun ? R.string.proxy_location_from_tun : R.string.proxy_location_from_profile, time);
        if (!place.area().isEmpty()) details += "\n" + place.area();
        if (place.accuracyKm() > 0) details += "\n" + getString(R.string.proxy_location_accuracy, place.accuracyKm());
        if (!place.timeZone().isEmpty()) details += "\n" + localTimeLabel(place.timeZone());
        locationStatus.setText(details);
        locationCoordinates.setText(getString(R.string.proxy_location_value, place.coordinates()));
        locationCoordinates.setVisibility(View.VISIBLE);
        copyLocation.setVisibility(View.VISIBLE);
    }

    private String localTimeLabel(String zone) {
        java.text.DateFormat format = DateFormat.getTimeFormat(this);
        format.setTimeZone(TimeZone.getTimeZone(zone));
        return getString(R.string.proxy_timezone_local_time, zone, format.format(new Date()));
    }

    private void showTimezone(RootProxyController.TimezoneStatus state) {
        timezoneFollow = state.enabled();
        timezoneSwitch.setChecked(timezoneFollow);
        String current = regionState(state);
        int notice = switch (current) {
            case "lookup_failed" -> R.string.proxy_timezone_lookup_failed;
            case "unavailable" -> R.string.proxy_timezone_unavailable;
            case "apply_failed" -> R.string.proxy_timezone_apply_failed;
            case "restore_failed" -> R.string.proxy_timezone_restore_failed;
            case "manual" -> R.string.proxy_timezone_manual;
            default -> timezoneFollow ? (proxyRunning ? R.string.proxy_timezone_waiting
                    : R.string.proxy_timezone_wait_proxy) : R.string.proxy_timezone_hint;
        };
        String details = getString(notice);
        if (!state.id().isEmpty() && (proxyRunning || "restore_failed".equals(current))) {
            details = "applied".equals(current)
                    ? getString(R.string.proxy_timezone_applied, localTimeLabel(state.id()))
                    : details + "\n" + localTimeLabel(state.id());
        }
        timezoneStatus.setText(details);
    }

    private void showLocale(RootProxyController.TimezoneStatus state) {
        localeFollow = state.enabled();
        localeSwitch.setChecked(localeFollow);
        String current = regionState(state);
        int notice = switch (current) {
            case "lookup_failed" -> R.string.proxy_locale_lookup_failed;
            case "unavailable" -> R.string.proxy_locale_unavailable;
            case "apply_failed" -> R.string.proxy_locale_apply_failed;
            case "restore_failed" -> R.string.proxy_locale_restore_failed;
            case "manual" -> R.string.proxy_locale_manual;
            default -> localeFollow ? (proxyRunning ? R.string.proxy_locale_waiting
                    : R.string.proxy_locale_wait_proxy) : R.string.proxy_locale_hint;
        };
        localeStatus.setText("applied".equals(current) && !state.id().isEmpty()
                ? getString(R.string.proxy_locale_applied,
                        Locale.forLanguageTag(state.id()).getDisplayName()) : getString(notice));
    }

    private String regionState(RootProxyController.TimezoneStatus state) {
        if (proxyRunning || "manual".equals(state.state()) || "restore_failed".equals(state.state())) return state.state();
        return "";
    }

    private int locationIdle() {
        return proxyRunning ? R.string.proxy_location_idle_tun : R.string.proxy_location_idle_profile;
    }

    private void invalidateExitLocation(int status) {
        locationRevision++;
        locationQueued = false;
        clearExitLocation(status);
    }

    private void clearExitLocation(int status) {
        exitLocation = null;
        locationStatus.setText(status);
        locationCoordinates.setText(null);
        locationCoordinates.setVisibility(View.GONE);
        copyLocation.setVisibility(View.GONE);
    }

    private void copyExitLocation() {
        if (exitLocation == null) return;
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(getString(R.string.proxy_location_heading), exitLocation.coordinates());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        clipboard.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.proxy_location_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void stopProxy() {
        runObserved(() -> new RootProxyController.Observation(controller.stop(), 0, false), controlResult, true);
    }

    private void cancelOrRecover() {
        if (switchRequest == null) {
            stopProxy();
        } else if (switchRequest.cancelBeforeHandover()) {
            profileResult.setText(R.string.proxy_switch_cancelling);
            setButtons(false);
        } else {
            profileResult.setText(R.string.proxy_switch_in_handover);
        }
    }

    private void verify() {
        String address = testAddress();
        long generation = RootProxyController.submissionGeneration();
        if (address != null) run(() -> controller.verify(address, generation), diagnosticResult);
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
        }, diagnosticResult);
    }

    private void checkStatus() {
        if (connectivity == null) return;
        if (readingStatus || starting || stopping) {
            refreshRequested = true;
            return;
        }
        readingStatus = true;
        refreshRequested = false;
        refresh.setEnabled(false);
        int revision = routeRevision;
        STATUS_WORKER.execute(() -> {
            RootProxyController.Observation observation = observe(controller::status);
            int blockerMessage = startupBlockerMessage(observation.startupBlocker());
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                readingStatus = false;
                refresh.setEnabled(true);
                if (connectivity == null) return;
                if (revision == routeRevision && !starting && !stopping) {
                    controlsReady = true;
                    String oldSession = connectedSession;
                    updateProxyState(observation.code());
                    proxyStateKnown = observation.session() != null || "stopped".equals(observation.code())
                            || "crash_recovered".equals(observation.code());
                    connectedSession = observation.session();
                    connectedNode = observation.activeNode();
                    String node = connectedNode == null ? getString(R.string.proxy_node_unidentified)
                            : getString(R.string.proxy_node_connected, nodeLabel(connectedNode.profile()));
                    if (!node.contentEquals(connectedNodeStatus.getText())) connectedNodeStatus.setText(node);
                    connectedNodeStatus.setVisibility(proxyRunning ? View.VISIBLE : View.GONE);
                    if (!profileEdited && selectedNode == null && connectedNode != null && !restoringProfile) {
                        loadNode(connectedNode);
                    }
                    showResult(routeStatus, observation, 0);
                    showStartupBlocker(observation, blockerMessage);
                    showStartFailure(observation.startFailure());
                    if (observation.regionStatusKnown()) {
                        if (activeResult != timezoneStatus) showTimezone(observation.timezone());
                        if (activeResult != localeStatus) showLocale(observation.locale());
                    }
                    setButtons(!busy);
                    if (connectedSession != null && !connectedSession.equals(oldSession)) {
                        if (oldSession != null) invalidateExitLocation(locationIdle());
                        locationNeedsRefresh = exitLocation == null;
                    }
                    if (locationNeedsRefresh && proxyRunning && !recoveryRequired) {
                        locationNeedsRefresh = false;
                        lookupExitLocation(false);
                    }
                }
                if (refreshRequested) checkStatus();
                else if (proxyRunning || recoveryRequired || blockerMessage != 0 || lastStartBlocked
                        || timezoneFollow || localeFollow) {
                    main.removeCallbacks(refreshNetwork);
                    main.postDelayed(refreshNetwork, 8000);
                }
            });
        });
    }

    private static int startupBlockerMessage(RootProxyController.StartupBlocker blocker) {
        return switch (blocker) {
            case TUN -> R.string.proxy_blocker_tun;
            case REDIRECT -> R.string.proxy_blocker_redirect;
            default -> 0;
        };
    }

    private void showStartFailure(RootProxyController.StartFailure failure) {
        if (failure == null || proxyRunning) {
            startFailureStatus.setVisibility(View.GONE);
            return;
        }
        int phase = switch (failure.phase()) {
            case "config" -> R.string.proxy_start_phase_config;
            case "upstream" -> R.string.proxy_start_phase_upstream;
            case "tun" -> R.string.proxy_start_phase_tun;
            case "dns" -> R.string.proxy_start_phase_dns;
            default -> R.string.proxy_start_phase_routes;
        };
        String time = DateFormat.getTimeFormat(this).format(new Date(failure.epochSeconds() * 1000));
        String detail = getString(R.string.proxy_last_start_failure, time, getString(phase),
                getString(statusText(failure.code())));
        if (!detail.contentEquals(startFailureStatus.getText())) startFailureStatus.setText(detail);
        startFailureStatus.setVisibility(View.VISIBLE);
    }

    private void showStartupBlocker(RootProxyController.Observation observation, int message) {
        if (message == 0) startupBlockerStatus.setVisibility(View.GONE);
        else {
            String label = getString(message);
            String detail = describeStartupBlocker(observation.blockerDetail());
            if (!detail.isEmpty()) label += "\n" + detail;
            if (!label.contentEquals(startupBlockerStatus.getText())) startupBlockerStatus.setText(label);
            startupBlockerStatus.setVisibility(View.VISIBLE);
        }
        String detail = describeStartupBlocker(observation.blockerDetail());
        if (!detail.contentEquals(startupBlockerDetails.getText())) startupBlockerDetails.setText(detail);
        startupBlockerDetails.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        if (lastStartBlocked && "stopped".equals(observation.code())
                && observation.startupBlocker() != RootProxyController.StartupBlocker.UNKNOWN) {
            lastStartBlocked = false;
            controlResult.setVisibility(View.GONE);
        }
    }

    private String describeStartupBlocker(String detail) {
        if (detail.isEmpty()) return "";
        if (detail.equals("nftables")) return getString(R.string.proxy_blocker_detail_nftables);
        String[] fields = detail.split(" ");
        if (fields[0].equals("nftables")) return detail;
        if (fields.length == 2) return getString(R.string.proxy_blocker_detail_tun, fields[1]);
        String family = fields[0].equals("ipv4") ? "IPv4" : "IPv6";
        String chain = fields[2].equals(fields[3]) ? fields[2] : fields[2] + " → " + fields[3];
        return getString(R.string.proxy_blocker_detail_firewall, family, fields[1], chain, fields[4]);
    }

    private String testAddress() {
        try {
            String address = ProxyProfile.testUrl(value(url));
            url.setError(null);
            return address;
        } catch (IllegalArgumentException invalid) {
            showDiagnostics(true);
            url.setError(getString(R.string.proxy_url_invalid));
            url.requestFocus();
            return null;
        }
    }

    private ProxyProfile profile(TextView feedback) {
        EditText invalidField = host;
        try {
            importEndpoint(value(host));
            ProxyEndpoint.hostName(value(host));
            invalidField = port;
            ProxyEndpoint.portNumber(value(port));
            invalidField = null;
            ProxyProfile.Protocol protocol = ProxyProfile.Protocol.values()[protocols.getSelectedItemPosition()];
            return new ProxyProfile(protocol, value(host), value(port),
                    user.getVisibility() == View.VISIBLE ? value(user) : "",
                    password.getVisibility() == View.VISIBLE ? value(password) : "",
                    sni.getVisibility() == View.VISIBLE ? value(sni) : "", selectedDns());
        } catch (IllegalArgumentException invalid) {
            showEditor(true);
            if (invalidField != null) {
                invalidField.setError(getString(invalidField == host ? R.string.proxy_host_invalid : R.string.proxy_port_invalid));
                invalidField.requestFocus();
                invalidField.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                        invalidField.getWidth(), invalidField.getHeight()));
            } else {
                host.requestFocus();
            }
            feedback.setVisibility(View.VISIBLE);
            feedback.setText(R.string.proxy_invalid);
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

    private void observeUpstreamEdits() {
        TextWatcher credentials = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable value) { upstreamChanged(); }
        };
        for (EditText input : new EditText[]{host, port, user, password, sni, url}) input.addTextChangedListener(credentials);
        monitor.setOnCheckedChangeListener((button, checked) -> upstreamChanged());
        dnsResolver.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { upstreamChanged(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void upstreamChanged() {
        if (restoringProfile) return;
        clearConnectionValidation();
        profileEdited = selectedNode == null ? !value(host).isBlank() || !value(port).isBlank()
                : !matchesForm(selectedNode);
        showNodeSelection();
        upstreamRevision++;
        if (!proxyRunning) invalidateExitLocation(locationIdle());
        if (connectedNode == null) {
            if (speedRequest != null) cancelSpeed(R.string.proxy_speed_cancelling);
            else speedResult.setVisibility(View.GONE);
        }
        diagnosticResult.setVisibility(View.GONE);
    }

    private void clearConnectionValidation() {
        if (getText(R.string.proxy_invalid).toString().contentEquals(controlResult.getText())) {
            controlResult.setVisibility(View.GONE);
        }
    }

    private boolean matchesForm(ProxyProfileStore.Saved node) {
        ProxyProfile profile = node.profile();
        return protocols.getSelectedItemPosition() == profile.protocol().ordinal()
                && selectedDns() == profile.dns && value(host).trim().equals(profile.server())
                && value(port).trim().equals(Integer.toString(profile.port()))
                && value(user).trim().equals(profile.user()) && value(password).equals(profile.secret())
                && value(sni).trim().equals(profile.certificateName()) && value(url).trim().equals(node.url())
                && monitor.isChecked() == node.monitor();
    }

    private void showNodeSelection() {
        if (restoringProfile || applyNode == null) return;
        selectedNodeStatus.setText(profileEdited ? getString(R.string.proxy_node_draft)
                : selectedNode == null ? getString(R.string.proxy_node_empty)
                : getString(R.string.proxy_node_selected, nodeLabel(selectedNode.profile())));
        boolean isCurrent = !profileEdited && selectedNode != null && connectedNode != null
                && selectedNode.sameConfiguration(connectedNode);
        applyNode.setVisibility(proxyRunning && !isCurrent && (selectedNode != null || profileEdited)
                ? View.VISIBLE : View.GONE);
    }

    private String nodeLabel(ProxyProfile profile) {
        String server = profile.server().contains(":") ? "[" + profile.server() + "]" : profile.server();
        return getString(R.string.proxy_node_address, profile.protocol().name(), server, profile.port());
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

    private void run(ProxyTask task, TextView target) {
        runObserved(() -> new RootProxyController.Observation(task.run(), 0, false), target, false);
    }

    private void runObserved(Callable<RootProxyController.Observation> task, TextView target, boolean recovery) {
        if (stopping) return;
        boolean regionOperation = target == timezoneStatus || target == localeStatus;
        if (regionOperation) regionResult.setVisibility(View.GONE);
        if (recovery) {
            if (speedRequest != null) cancelSpeed(R.string.proxy_speed_cancelling);
            if (activeResult == diagnosticResult) diagnosticResult.setText(R.string.proxy_cancelled);
        }
        int id = ++operationId;
        int revision = upstreamRevision;
        boolean connectionOperation = target == controlResult || starting;
        if (connectionOperation) {
            routeRevision++;
            connectionFailed = false;
            startFailureStatus.setVisibility(View.GONE);
            invalidateExitLocation(locationIdle());
        }
        RootProxyController.DownloadRequest request = target == speedResult ? speedRequest : null;
        stopping = recovery;
        busy = true;
        setButtons(false);
        activeResult = target;
        target.setVisibility(View.VISIBLE);
        target.setText(target == speedResult ? R.string.proxy_speed_running
                : recovery ? R.string.proxy_disconnect_progress
                : switchRequest != null && connectionOperation ? R.string.proxy_switch_progress
                : connectionOperation ? R.string.proxy_connect_progress : R.string.proxy_working);
        (recovery ? RootProxyController.RECOVERY_WORKER : WORKER).execute(() -> {
            long begin = SystemClock.elapsedRealtime();
            RootProxyController.Observation observation = observe(task);
            long elapsed = SystemClock.elapsedRealtime() - begin;
            String status = observation.code();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                if (request != null && speedRequest == request) speedRequest = null;
                if (id != operationId) {
                    if (target == profileResult) showResult(target, observation, elapsed);
                    if (request != null) speedResult.setText(R.string.proxy_cancelled);
                    setButtons(!busy);
                    return;
                }
                activeResult = null;
                busy = false;
                stopping = false;
                if (connectionOperation) {
                    starting = false;
                    switchRequest = null;
                    lastStartBlocked = status.startsWith("competing_");
                    updateProxyState(status);
                    connectionFailed = !recovery && !proxyRunning && !"cancelled".equals(status);
                    checkStatus();
                }
                setButtons(true);
                if (request != null && request.isCancelled()) speedResult.setText(R.string.proxy_cancelled);
                else showResult(target, observation, elapsed);
                if (regionOperation) {
                    if (!"timezone_on".equals(status) && !"timezone_off".equals(status)) {
                        regionResult.setText(getString(R.string.proxy_region_action_failed,
                                getString(target == timezoneStatus ? R.string.proxy_timezone_enable : R.string.proxy_locale_enable),
                                operationMessage(observation, elapsed)));
                        regionResult.setVisibility(View.VISIBLE);
                    }
                    checkStatus();
                }
                boolean startedTun = connectionOperation && !recovery
                        && ("routed".equals(status) || "start_confirmed".equals(status) || "switched".equals(status)
                        || "switch_restored".equals(status) || "routed_without_snapshot".equals(status)
                        || status.startsWith("verified"));
                boolean testedProfile = revision == upstreamRevision && (status.startsWith("response")
                        || (observation.speed() != null && request != null && !request.isCancelled()));
                if (connectivity != null && (startedTun || testedProfile)) {
                    lookupExitLocation(false);
                }
            });
        });
    }

    private static RootProxyController.Observation observe(Callable<RootProxyController.Observation> task) {
        try {
            return task.call();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // Root and core output may contain credentials. Use localized codes.
        }
        return new RootProxyController.Observation("unknown", 0, false);
    }

    private void showResult(TextView target, RootProxyController.Observation observation, long elapsed) {
        String message = operationMessage(observation, elapsed);
        if ("forwarded".equals(observation.routerDnsState())) message += "\n" + getString(R.string.proxy_router_dns_forwarded);
        if ("unverified".equals(observation.routerDnsState())) message += "\n" + getString(R.string.proxy_router_dns_unverified);
        if ("network_changed".equals(observation.routerDnsState())) message += "\n" + getString(R.string.proxy_router_dns_network_changed);
        int applicationStatus = switch (observation.applicationNetworkState()) {
            case "checking" -> R.string.proxy_application_checking;
            case "verified" -> R.string.proxy_application_verified;
            case "dns_failed" -> R.string.proxy_application_dns_failed;
            case "https_failed" -> R.string.proxy_application_https_failed;
            case "https_timeout" -> R.string.proxy_application_https_timeout;
            case "https_tls_failed" -> R.string.proxy_application_https_tls_failed;
            default -> 0;
        };
        if (applicationStatus != 0) message += "\n" + getString(applicationStatus);
        if (observation.policyLimited()) message += "\n" + getString(R.string.proxy_policy_partial);
        if (observation.healthSeconds() > 0) {
            String time = DateFormat.getTimeFormat(this).format(new Date(observation.healthSeconds() * 1000L));
            message += "\n" + getString(R.string.proxy_health_time, time);
        }
        if (!message.contentEquals(target.getText())) target.setText(message);
    }

    private String operationMessage(RootProxyController.Observation observation, long elapsed) {
        String code = observation.code();
        RootProxyController.SpeedSample sample = observation.speed();
        if (sample != null) {
            int resolver = switch (code) {
                case "downloaded_cloudflare" -> R.string.proxy_speed_cloudflare;
                case "downloaded_google" -> R.string.proxy_speed_google;
                default -> R.string.proxy_speed_system;
            };
            return getString(R.string.proxy_speed_result, sample.megabitsPerSecond(), sample.firstByteMillis(), getString(resolver));
        }
        String preflight = "switch_preflight_";
        if (code.startsWith(preflight) && !"switch_preflight_failed".equals(code)) {
            return getString(R.string.proxy_switch_preflight_failed) + "\n"
                    + getString(statusText(code.substring(preflight.length())));
        }
        return switch (code) {
            case "response", "response_cloudflare", "response_google", "verified", "verified_fallback", "app_response" ->
                    getString(R.string.proxy_timed_result, getString(statusText(code)), elapsed);
            default -> getString(statusText(code));
        };
    }

    private void updateProxyState(String status) {
        boolean wasRunning = proxyRunning;
        boolean wasRecovering = recoveryRequired;
        switch (status) {
            case "routed", "start_confirmed", "verified", "verified_cloudflare", "verified_google", "verified_fallback", "route_unverified", "healthy",
                    "health_conflict", "health_conflict_unknown", "health_dns_failed", "health_probe_failed", "already_running",
                    "switched", "switch_restored", "routed_without_snapshot" -> {
                proxyRunning = true;
                recoveryRequired = false;
            }
            case "stopped", "crash_recovered", "start_recovered" -> {
                proxyRunning = false;
                recoveryRequired = false;
            }
            case "residue", "route_busy", "stop_pending", "recovery_retrying", "recovery_unverified" -> recoveryRequired = true;
            default -> { }
        }
        proxySwitch.setChecked(proxyRunning);
        if (wasRunning != proxyRunning || wasRecovering != recoveryRequired) {
            invalidateExitLocation(locationIdle());
        } else if (proxyRunning && (exitLocation != null || locating) && "route_unverified".equals(status)) {
            invalidateExitLocation(R.string.proxy_location_route_unverified);
        }
    }

    static int statusText(String status) {
        return switch (status) {
            case "routed" -> R.string.proxy_routed;
            case "verified" -> R.string.proxy_verified;
            case "verified_fallback" -> R.string.proxy_verified_fallback;
            case "start_confirmed" -> R.string.proxy_start_confirmed;
            case "response" -> R.string.proxy_response;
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
            case "competing_tun" -> R.string.proxy_start_blocked_tun;
            case "competing_redirect" -> R.string.proxy_start_blocked_redirect;
            case "conflict_unknown" -> R.string.proxy_conflict_unknown;
            case "cancelled" -> R.string.proxy_cancelled;
            case "start_recovered" -> R.string.proxy_start_recovered;
            case "timeout", "probe_timeout" -> R.string.proxy_timeout;
            case "download_invalid" -> R.string.proxy_download_invalid;
            case "location_invalid" -> R.string.proxy_location_invalid;
            case "location_route_changed" -> R.string.proxy_location_route_changed;
            case "location_route_unverified" -> R.string.proxy_location_route_unverified;
            case "timezone_on" -> R.string.proxy_timezone_waiting;
            case "timezone_off" -> R.string.proxy_timezone_hint;
            case "timezone_apply_failed" -> R.string.proxy_timezone_apply_failed;
            case "timezone_restore_failed" -> R.string.proxy_timezone_restore_failed;
            case "connection_failed" -> R.string.proxy_connection_failed;
            case "invalid_configuration" -> R.string.proxy_invalid;
            case "auth_failed" -> R.string.proxy_auth_failed;
            case "tls_failed" -> R.string.proxy_tls_failed;
            case "dns_failed" -> R.string.proxy_dns_failed;
            case "tun_probe_failed" -> R.string.proxy_tun_probe_failed;
            case "router_dns_failed" -> R.string.proxy_router_dns_failed;
            case "router_dns_udp_failed" -> R.string.proxy_router_dns_udp_failed;
            case "router_dns_tcp_failed" -> R.string.proxy_router_dns_tcp_failed;
            case "router_dns_both_failed" -> R.string.proxy_router_dns_both_failed;
            case "router_dns_probe_unavailable" -> R.string.proxy_router_dns_probe_unavailable;
            case "router_dns_rules_failed" -> R.string.proxy_router_dns_rules_failed;
            case "router_dns_network_changed" -> R.string.proxy_router_dns_network_changed;
            case "start_failed" -> R.string.proxy_start_failed;
            case "start_device_timeout" -> R.string.proxy_start_device_timeout;
            case "start_aux_timeout" -> R.string.proxy_start_aux_timeout;
            case "start_rule_conflict" -> R.string.proxy_start_rule_conflict;
            case "start_policy_failed" -> R.string.proxy_start_policy_failed;
            case "start_route_timeout" -> R.string.proxy_start_route_timeout;
            case "start_core_exited" -> R.string.proxy_start_core_exited;
            case "permission_failed" -> R.string.proxy_permission_failed;
            case "recovery_unverified" -> R.string.proxy_failed;
            case "profile_saved" -> R.string.proxy_profile_saved;
            case "profile_forgotten" -> R.string.proxy_profile_forgotten;
            case "profile_save_failed" -> R.string.proxy_profile_save_failed;
            case "profile_forget_failed" -> R.string.proxy_profile_forget_failed;
            case "switched" -> R.string.proxy_switched;
            case "switch_restored" -> R.string.proxy_switch_restored;
            case "switch_preflight_failed" -> R.string.proxy_switch_preflight_failed;
            case "switch_unavailable", "routed_without_snapshot" -> R.string.proxy_switch_unavailable;
            case "switch_restore_failed" -> R.string.proxy_switch_restore_failed;
            default -> R.string.proxy_unknown;
        };
    }

    private void setButtons(boolean enabled) {
        boolean ready = enabled && !restoringProfile;
        for (Button button : new Button[]{test, appTest, save}) button.setEnabled(ready);
        refresh.setEnabled(!readingStatus);
        lookupLocation.setEnabled(!restoringProfile && !locating && !starting && !stopping && !recoveryRequired);
        speed.setText(speedRequest == null ? R.string.proxy_speed : R.string.proxy_speed_cancel);
        speed.setEnabled(speedRequest == null ? ready : !speedRequest.isCancelled() && !stopping);
        verify.setEnabled(ready && proxyRunning);
        forget.setEnabled(ready && (selectedNode != null || unreadableNodes));
        forget.setVisibility(selectedNode != null || unreadableNodes ? View.VISIBLE : View.GONE);
        chooseNode.setVisibility(savedNodes.isEmpty() ? View.GONE : View.VISIBLE);
        chooseNode.setEnabled(ready);
        editNode.setEnabled(!restoringProfile);
        showNodeSelection();
        applyNode.setEnabled(ready && proxyRunning && !recoveryRequired);
        proxySwitch.setEnabled(controlsReady && !stopping && (proxyRunning || (ready && !recoveryRequired)));
        int connectionState = stopping ? R.string.toggle_state_stopping
                : starting ? (proxyRunning ? R.string.proxy_switch_progress : R.string.toggle_state_starting)
                : recoveryRequired ? R.string.proxy_recovery_state
                : connectionFailed && !proxyRunning ? R.string.toggle_enable_failed
                : !proxyStateKnown ? R.string.toggle_state_unknown
                : proxyRunning ? R.string.toggle_state_on : R.string.toggle_state_off;
        proxySwitchState.setText(connectionState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) proxySwitch.setStateDescription(getString(connectionState));
        timezoneSwitch.setEnabled(ready && !starting && !stopping);
        localeSwitch.setEnabled(ready && !starting && !stopping);
        lookupLocation.setText(proxyRunning && (timezoneFollow || localeFollow)
                ? R.string.proxy_location_sync : R.string.proxy_location_lookup);
        recover.setVisibility(recoveryRequired || starting ? View.VISIBLE : View.GONE);
        recover.setText(switchRequest != null && !stopping ? R.string.proxy_switch_cancel
                : starting && !proxyRunning && !stopping ? R.string.proxy_connect_cancel : R.string.proxy_stop);
        recover.setEnabled(!stopping && (switchRequest == null || !switchRequest.isCancelled()));
    }

    private void setFormEnabled(boolean enabled) {
        for (View view : new View[]{protocols, host, port, user, password, sni, dnsResolver, url, monitor}) {
            view.setEnabled(enabled);
        }
    }

    private LinearLayout actionRow(LinearLayout parent) {
        LinearLayout row = new LinearLayout(this);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(10);
        parent.addView(row, params);
        return row;
    }

    private void addAction(LinearLayout row, Button button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1);
        if (row.getChildCount() > 0) params.setMarginStart(dp(8));
        row.addView(button, params);
    }

    private void addFullAction(LinearLayout parent, Button button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(10);
        parent.addView(button, params);
    }

    private void divider(LinearLayout parent) {
        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.divider));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, dp(1));
        params.topMargin = dp(12);
        params.bottomMargin = dp(10);
        parent.addView(line, params);
    }

    private void showEditor(boolean visible) {
        editor.setVisibility(visible ? View.VISIBLE : View.GONE);
        editNode.setText(visible ? R.string.proxy_edit_close : R.string.proxy_edit_node);
        if (!visible && getCurrentFocus() instanceof EditText) {
            dismissKeyboard();
            getCurrentFocus().clearFocus();
        }
    }

    private EditText input(TextView label, int id, int type) {
        return setupInput(label, new EditText(this), id, type);
    }

    private EditText setupInput(TextView label, EditText view, int id, int type) {
        return setupInput(fields, label, view, id, type);
    }

    private EditText setupInput(LinearLayout parent, TextView label, EditText view, int id, int type) {
        view.setId(id);
        view.setMinHeight(dp(48));
        view.setSingleLine(true);
        view.setInputType(type);
        view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        label.setLabelFor(id);
        parent.addView(view);
        return view;
    }

    private TextView label(int text) {
        return label(fields, text);
    }

    private TextView label(LinearLayout parent, int text) {
        TextView view = text(text, R.style.BodyText);
        view.setPadding(0, dp(8), 0, dp(4));
        parent.addView(view);
        return view;
    }

    private TextView text(int text, int appearance) {
        TextView view = new TextView(this);
        view.setTextAppearance(appearance);
        if (text != 0) view.setText(text);
        return view;
    }

    private void sectionHeading(LinearLayout parent, int label) {
        TextView title = text(label, R.style.SectionTitle);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) title.setAccessibilityHeading(true);
        parent.addView(title);
    }

    private TextView result(LinearLayout parent) {
        TextView view = text(0, R.style.BodyText);
        view.setPadding(0, dp(6), 0, 0);
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setVisibility(View.GONE);
        parent.addView(view);
        return view;
    }

    private Button button(int text, int style, Runnable onClick) {
        Button view = new Button(this, null, 0, style);
        view.setText(text);
        view.setOnClickListener(v -> onClick.run());
        return view;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout card(LinearLayout parent, int topMargin) {
        LinearLayout card = vertical();
        card.setBackgroundResource(R.drawable.card_background);
        int padding = getResources().getDimensionPixelSize(R.dimen.panel_padding);
        card.setPadding(padding, padding, padding, padding);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        parent.addView(card, params);
        return card;
    }

    private void showDiagnostics(boolean visible) {
        diagnostics.setVisibility(visible ? View.VISIBLE : View.GONE);
        diagnosticToggle.setText(visible ? R.string.proxy_diagnostics_close : R.string.proxy_diagnostics_open);
    }

    private void dismissKeyboard() {
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(proxySwitch.getWindowToken(), 0);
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
