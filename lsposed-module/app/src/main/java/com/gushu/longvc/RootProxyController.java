package com.gushu.longvc;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.HttpsURLConnection;

final class RootProxyController {
    record SpeedSample(long firstByteMillis, long downloadMillis) {
        double megabitsPerSecond() { return 8_000_000 * 8.0 / (downloadMillis * 1000); }
    }
    enum StartupBlocker { NONE, TUN, REDIRECT, UNKNOWN }
    record StartFailure(String phase, String code, long epochSeconds) {
        static StartFailure read(RootShell.Result result) {
            for (String line : result.output.split("\\R")) {
                if (line.matches("proxy_start_failure=(config|upstream|routes|tun|dns) [a-z_]{1,40} [0-9]{1,12}")) {
                    String[] values = line.substring("proxy_start_failure=".length()).split(" ");
                    return new StartFailure(values[0], values[1], Long.parseLong(values[2]));
                }
            }
            return null;
        }
    }

    record TimezoneStatus(boolean enabled, String state, String id) {
        private static final TimezoneStatus OFF = new TimezoneStatus(false, "", "");

        static TimezoneStatus read(RootShell.Result result, String prefix) {
            String state = "";
            String zone = "";
            for (String line : result.output.split("\\R")) {
                if (line.matches(prefix + "_state=[a-z_]{1,32}")) {
                    state = line.substring(prefix.length() + "_state=".length());
                }
                if (line.startsWith(prefix + "_id=")) {
                    String id = line.substring(prefix.length() + "_id=".length());
                    if (id.matches("[A-Za-z0-9_+/-]{1,80}")) zone = id;
                }
            }
            return new TimezoneStatus(result.hasLine(prefix + "_enabled=1"), state, zone);
        }
    }

    record Observation(String code, long healthSeconds, boolean policyLimited, SpeedSample speed, ProxyLocation location,
                       StartupBlocker startupBlocker, String blockerDetail, TimezoneStatus timezone,
                       TimezoneStatus locale, boolean regionStatusKnown, String session,
                       ProxyProfileStore.Saved activeNode, StartFailure startFailure, String routerDnsState,
                       String applicationNetworkState) {
        Observation(String code, long healthSeconds, boolean policyLimited, SpeedSample speed, ProxyLocation location) {
            this(code, healthSeconds, policyLimited, speed, location, StartupBlocker.UNKNOWN, "",
                    TimezoneStatus.OFF, TimezoneStatus.OFF, false, null, null, null, "", "");
        }
        Observation(String code, long healthSeconds, boolean policyLimited) { this(code, healthSeconds, policyLimited, null, null); }
    }
    static final ExecutorService RECOVERY_WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService DOWNLOAD_CANCELLER = Executors.newSingleThreadExecutor();
    private static final ExecutorService NETWORK_DNS = Executors.newSingleThreadExecutor();
    private static final ExecutorService APP_NETWORK_CHECK = Executors.newSingleThreadExecutor();
    private static final String DIR = "/data/cr/proxy";
    private static final String ASSETS = "proxy/arm64-v8a/";
    private static final String SCRIPT = "longvc-proxy.sh";
    private static final String BINARY = "sing-box";
    static final String TIMEZONE_BOOT_PREFS = "proxy_timezone";
    static final String TIMEZONE_BOOT_ENABLED = "recover_on_boot";
    private static final String TRUSTED = RootShell.TRUSTED_STORAGE + "trusted_dir /data/cr && trusted_dir " + DIR;
    private static final Object LIFECYCLE = new Object();
    private static final Object RECOVERY = new Object();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static volatile boolean stopping;
    private static volatile ApplicationNetworkCheck applicationNetworkCheck;
    private final Context context;
    private final RootShell shell = new RootShell();
    private volatile RouterBinding confirmedRouterBinding;
    private record PreparedStart(ProxyDns resolver, String checkedUrl, String code) {}
    private record RouterLink(Network network, boolean strictPrivateDns, List<InetAddress> servers) {}
    private record RouterDns(RouterLink link, List<String> addresses) {
        Network network() { return link.network(); }
        boolean forwarding() { return !addresses.isEmpty(); }
    }
    private record RouterBinding(String session, RouterLink link) {}
    private record ApplicationNetworkCheck(String session, RouterLink link, String code) {}

    RootProxyController(Context context) {
        this.context = context.getApplicationContext();
    }

    static long submissionGeneration() { return GENERATION.get(); }

    static final class SwitchRequest {
        private boolean cancelled;
        private boolean handover;

        synchronized boolean cancelBeforeHandover() {
            if (handover) return false;
            cancelled = true;
            return true;
        }

        synchronized boolean beginHandover() {
            if (cancelled) return false;
            handover = true;
            return true;
        }

        synchronized boolean isCancelled() { return cancelled; }
    }

    static final class DownloadRequest {
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        boolean isCancelled() { return cancelled.get(); }
        private String directory() { return DIR + "/download-" + id; }
    }

    String start(ProxyProfile profile, String url, boolean monitor, long generation) throws Exception {
        synchronized (LIFECYCLE) {
            if (stopping || generation != GENERATION.get()) return "cancelled";
            ProxyProfileStore.Saved node = new ProxyProfileStore.Saved(profile, url, monitor);
            String result = startNode(node, generation, null, null, null, detectRouterDns(null));
            if ("router_dns_network_changed".equals(result) && !stopping && generation == GENERATION.get()) {
                result = startNode(node, generation, null, null, null, detectRouterDns(null));
            }
            if (("timeout".equals(result) || "unknown".equals(result)) && generation == GENERATION.get()) {
                return switch (stop()) {
                    case "stopped" -> "start_recovered";
                    case "stop_pending" -> "stop_pending";
                    default -> "recovery_unverified";
                };
            }
            return result;
        }
    }

    String switchNode(ProxyProfileStore.Saved candidate, long generation, SwitchRequest request) throws Exception {
        synchronized (LIFECYCLE) {
            if (stopping || generation != GENERATION.get() || request.isCancelled()) return "cancelled";
            RootShell.Result current = inspectResult("status session", null);
            String session = sessionId(current);
            if (session == null) {
                if ("stopped".equals(resultCode(current))) {
                    if (!request.beginHandover()) return "cancelled";
                    return start(candidate.profile(), candidate.url(), candidate.monitor(), generation);
                }
                return "switch_unavailable";
            }

            ProxyProfileStore.Active previous = new ProxyProfileStore(context).active();
            if (previous == null || !session.equals(previous.session())) return "switch_unavailable";
            String fence = readFence();
            if (fence == null) return "switch_unavailable";
            RouterDns routerDns = detectRouterDns(current);
            PreparedStart prepared = null;
            if (!candidate.url().isEmpty()) {
                prepared = prepareSwitch(candidate, fence, generation, request);
                String preflight = prepared.code();
                if ("cancelled".equals(preflight)) return preflight;
                if (!preflight.startsWith("response")) {
                    return switch (preflight) {
                        case "dns_failed", "connection_failed", "probe_timeout", "auth_failed", "tls_failed" ->
                                "switch_preflight_" + preflight;
                        default -> "switch_preflight_failed";
                    };
                }
            }
            if (stopping || generation != GENERATION.get() || request.isCancelled()) return "cancelled";
            if (!routerDnsStillCurrent(routerDns)) return "router_dns_network_changed";
            if (!request.beginHandover()) return "cancelled";
            String stopped = inspect("switch-stop " + fence + " " + session, null);
            if (!"stopped".equals(stopped)) return stopped;

            String result;
            try {
                result = startNode(candidate, generation, fence, prepared, null, routerDns);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception failure) {
                result = "unknown";
            }
            if (started(result)) return "switched";
            if (stopping || generation != GENERATION.get() || "cancelled".equals(result)) return "cancelled";
            if (uncertainStart(result)) {
                RootShell.Result observed = inspectResult("status session", null);
                if (!"stopped".equals(resultCode(observed))) return "recovery_unverified";
            }
            RouterDns restoreDns = routerDnsStillCurrent(routerDns) ? routerDns : detectRouterDns(null);
            String restored = startNode(previous.node(), generation, fence, null, previous.resolver(), restoreDns);
            if ("cancelled".equals(restored)) return restored;
            return started(restored) ? "switch_restored" : "switch_restore_failed";
        }
    }

    private PreparedStart prepareSwitch(ProxyProfileStore.Saved node, String fence, long generation,
                                        SwitchRequest request) throws Exception {
        String controller = install();
        ProxyProfile profile = node.profile();
        ProxyDns[] resolvers = gatewayResolvers(profile, true, null);
        String code = "unknown";
        for (ProxyDns resolver : resolvers) {
            if (stopping || generation != GENERATION.get() || request.isCancelled()) {
                return new PreparedStart(null, "", "cancelled");
            }
            code = invoke(controller, "test " + fence + " startup",
                    (node.url() + "\n" + profile.config(false, resolver)).getBytes(StandardCharsets.UTF_8));
            if (request.isCancelled()) return new PreparedStart(null, "", "cancelled");
            if ("response".equals(code)) return new PreparedStart(resolver, node.url(), code);
            if ("response_fallback".equals(code)) return new PreparedStart(resolver, ProxyProfile.BACKUP_TEST_URL, code);
            if (!ProxyDns.retryable(code)) break;
        }
        return new PreparedStart(null, "", code);
    }

    private RouterLink activeRouterLink() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network network = manager.getActiveNetwork();
        LinkProperties links = network == null ? null : manager.getLinkProperties(network);
        if (links == null) return null;
        boolean strict = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && links.getPrivateDnsServerName() != null;
        List<InetAddress> servers = new ArrayList<>(3);
        if (!strict) {
            for (InetAddress server : links.getDnsServers()) {
                if (server instanceof Inet4Address && server.isSiteLocalAddress() && !servers.contains(server)) {
                    servers.add(server);
                    if (servers.size() == 3) break;
                }
            }
        }
        return new RouterLink(network, strict, List.copyOf(servers));
    }

    private RouterDns detectRouterDns(RootShell.Result previous) {
        RouterLink link = activeRouterLink();
        return link == null ? null : detectRouterDns(previous, link);
    }

    private static RouterDns detectRouterDns(RootShell.Result previous, RouterLink link) {
        // A target with a live rule cannot be queried directly until that rule
        // is removed. Retain overlaps only if the new network advertises them.
        List<String> alreadyForwarded = previous == null ? List.of() : routerDnsTargets(previous);
        List<String> matching = new ArrayList<>(3);
        for (InetAddress server : link.servers()) {
            String address = server.getHostAddress();
            if (alreadyForwarded.contains(address) || routerReturnsFakeAddress(link.network(), server)) {
                matching.add(address);
            }
        }
        return new RouterDns(link, List.copyOf(matching));
    }

    private boolean routerDnsStillCurrent(RouterDns planned) {
        return planned == null || planned.link().equals(activeRouterLink());
    }

    private static boolean sameRouterNetwork(RootShell.Result state, Network network) {
        String networkId = routerDnsNetworkId(state);
        // Sessions started before the network identifier was recorded.
        return "legacy".equals(networkId)
                || (network != null && networkId.equals(Long.toUnsignedString(network.getNetworkHandle())));
    }

    private static String routerDnsNetworkId(RootShell.Result state) {
        for (String line : state.output.split("\\R")) {
            if (line.matches("proxy_router_dns_network=[0-9]{1,20}")) {
                return line.substring("proxy_router_dns_network=".length());
            }
        }
        return "legacy";
    }

    private static List<String> routerDnsTargets(RootShell.Result state) {
        for (String line : state.output.split("\\R")) {
            if (line.matches("proxy_router_dns_targets=[0-9.]{7,15}(,[0-9.]{7,15}){0,2}")) {
                return List.of(line.substring("proxy_router_dns_targets=".length()).split(","));
            }
        }
        return List.of();
    }

    private String routerDnsState(RootShell.Result result) {
        if (result.hasLine("proxy_router_dns=unverified")) return "unverified";
        boolean standby = result.hasLine("proxy_router_dns=standby");
        if (!standby && !result.hasLine("proxy_router_dns=forwarded")) return "";
        List<String> targets = routerDnsTargets(result);
        RouterLink current = activeRouterLink();
        if (current == null || !sameRouterNetwork(result, current.network())
                || !targets.stream().allMatch(target -> current.servers().stream()
                        .anyMatch(address -> target.equals(address.getHostAddress())))) return "network_changed";
        RouterBinding binding = confirmedRouterBinding;
        if (binding != null && binding.session().equals(sessionId(result))
                && !binding.link().equals(current)) return "network_changed";
        return standby ? "standby" : "forwarded";
    }

    boolean reconcileDefaultNetwork()
            throws IOException, InterruptedException, NoSuchAlgorithmException {
        if (stopping) return true;
        RootShell.Result status = inspectResult("status session", null);
        if (!status.ok()) return false;
        if (!status.hasLine("proxy_router_dns_rebind=ready")) return true;
        String session = sessionId(status);
        if (session == null) return true;
        if ("route_unverified".equals(resultCode(status))) return false;
        // A gateway pinned from a LAN DNS answer may itself need to be
        // resolved again. Preserve that session and show the reconnect hint.
        ProxyProfileStore.Active active;
        try {
            active = new ProxyProfileStore(context).active();
        } catch (Exception unreadable) {
            return true;
        }
        if (active == null || !session.equals(active.session())
                || !independentGateway(active.node().profile(), active.resolver())) return true;

        RouterLink link = activeRouterLink();
        if (link == null) return true;
        RouterBinding binding = new RouterBinding(session, link);
        boolean healthy = !status.hasLine("proxy_router_dns=unverified");
        if (binding.equals(confirmedRouterBinding) && healthy && sameRouterNetwork(status, link.network())) {
            return true;
        }

        long generation = GENERATION.get();
        RouterDns planned = detectRouterDns(status, link);
        if (stopping || generation != GENERATION.get() || !routerDnsStillCurrent(planned)) return false;
        List<String> previousTargets = routerDnsTargets(status);
        if (healthy && previousTargets.equals(planned.addresses()) && sameRouterNetwork(status, link.network())) {
            confirmedRouterBinding = binding;
            return true;
        }
        String fence = readFence();
        if (fence == null) return false;
        String targets = planned.forwarding() ? String.join(",", planned.addresses()) : "none";
        String networkHandle = Long.toUnsignedString(link.network().getNetworkHandle());
        String updated = inspect("router-dns-rebind " + fence + " " + session + " " + targets + " " + networkHandle
                + " " + routerDnsNetworkId(status), null);
        if (!"router_dns_updated".equals(updated) || !routerDnsStillCurrent(planned)) return false;
        confirmedRouterBinding = binding;
        if (planned.forwarding() || !previousTargets.isEmpty()) {
            requestApplicationNetworkCheck(session, link, generation);
        }
        return true;
    }

    private static boolean independentGateway(ProxyProfile profile, ProxyDns resolver) {
        return !profile.usesGatewayHostname() || (resolver != null && !resolver.address.isEmpty());
    }

    private void requestApplicationNetworkCheck(String session, RouterLink link, long generation) {
        ApplicationNetworkCheck check = new ApplicationNetworkCheck(session, link, "checking");
        applicationNetworkCheck = check;
        APP_NETWORK_CHECK.execute(() -> {
            try {
                if (applicationNetworkCheck != check || stopping || generation != GENERATION.get()) return;
                Network network = link.network();
                String code = probeApplicationNetwork(network, "https://connectivitycheck.gstatic.com/generate_204");
                if (!"verified".equals(code)) {
                    if (applicationNetworkCheck != check || stopping || !link.equals(activeRouterLink())) return;
                    code = probeApplicationNetwork(network, "https://example.com/");
                }
                ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
                if (manager == null || !link.equals(activeRouterLink())
                        || !session.equals(sessionId(inspectResult("status session", null)))
                        || stopping || generation != GENERATION.get() || applicationNetworkCheck != check) return;
                applicationNetworkCheck = new ApplicationNetworkCheck(session, link, code);
                if ("verified".equals(code)) manager.reportNetworkConnectivity(network, true);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | NoSuchAlgorithmException | SecurityException unavailable) {
                if (applicationNetworkCheck == check) {
                    applicationNetworkCheck = new ApplicationNetworkCheck(session, link, "");
                }
            }
        });
    }

    private static String probeApplicationNetwork(Network network, String address) throws InterruptedException {
        HttpsURLConnection connection = null;
        try {
            URL target = new URL(address);
            InetAddress[] answers = resolveNetwork(network, target.getHost());
            if (answers.length == 0) return "dns_failed";
            for (InetAddress answer : answers) if (benchmarkAddress(answer)) return "dns_failed";
            connection = (HttpsURLConnection) network.openConnection(target, Proxy.NO_PROXY);
            connection.setConnectTimeout(4500);
            connection.setReadTimeout(4500);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            int response = connection.getResponseCode();
            return response >= 200 && response < 400 ? "verified" : "https_failed";
        } catch (UnknownHostException unavailable) {
            return "dns_failed";
        } catch (IOException unavailable) {
            return "https_failed";
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private String applicationNetworkState(String session) {
        ApplicationNetworkCheck check = applicationNetworkCheck;
        if (check == null || !check.session().equals(session)) return "";
        return check.link().equals(activeRouterLink()) ? check.code() : "";
    }

    private static boolean routerReturnsFakeAddress(Network network, InetAddress server) {
        // Ask the selected resolver directly, since Android can cache the last
        // real answer after a successful proxy session has already stopped.
        try (DatagramSocket socket = new DatagramSocket()) {
            network.bindSocket(socket);
            socket.connect(new InetSocketAddress(server, 53));
            socket.setSoTimeout(1200);
            for (String name : List.of("example.com", "www.google.com")) {
                byte[] request = dnsQuery(name);
                socket.send(new DatagramPacket(request, request.length));
                byte[] response = new byte[1232];
                DatagramPacket packet = new DatagramPacket(response, response.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException unavailable) {
                    continue;
                }
                if (fakeDnsAnswer(request, response, packet.getLength())) return true;
            }
        } catch (IOException unavailable) {
            return false;
        }
        return false;
    }

    private static byte[] dnsQuery(String name) {
        byte[] request = new byte[12 + name.length() + 2 + 4];
        int transaction = ThreadLocalRandom.current().nextInt(65536);
        request[0] = (byte) (transaction >> 8);
        request[1] = (byte) transaction;
        request[2] = 1;
        request[5] = 1;
        int next = 12;
        for (String label : name.split("\\.")) {
            request[next++] = (byte) label.length();
            for (int i = 0; i < label.length(); i++) request[next++] = (byte) label.charAt(i);
        }
        request[request.length - 3] = 1;
        request[request.length - 1] = 1;
        return request;
    }

    private static boolean fakeDnsAnswer(byte[] query, byte[] response, int length) {
        if (length < query.length || response[0] != query[0] || response[1] != query[1]
                || (response[2] & 0x82) != 0x80 || (response[3] & 15) != 0
                || response[4] != 0 || response[5] != 1) return false;
        for (int i = 12; i < query.length; i++) if (response[i] != query[i]) return false;
        int answers = (response[6] & 255) * 256 + (response[7] & 255);
        int next = query.length;
        for (int i = 0; i < answers; i++) {
            while (next < length) {
                int label = response[next++] & 255;
                if (label == 0) break;
                if ((label & 0xc0) == 0xc0) { next++; break; }
                if (label > 63) return false;
                next += label;
            }
            if (next + 10 > length) return false;
            int dataLength = (response[next + 8] & 255) * 256 + (response[next + 9] & 255);
            int data = next + 10;
            if (data + dataLength > length) return false;
            if (response[next] == 0 && response[next + 1] == 1 && response[next + 2] == 0
                    && response[next + 3] == 1 && dataLength == 4 && (response[data] & 255) == 198
                    && (response[data + 1] & 254) == 18) return true;
            next = data + dataLength;
        }
        return false;
    }

    private static boolean benchmarkAddress(InetAddress ip) {
        byte[] value = ip.getAddress();
        return value.length == 4 && (value[0] & 255) == 198 && (value[1] & 254) == 18;
    }

    private static InetAddress[] resolveNetwork(Network network, String hostname) throws InterruptedException {
        Future<InetAddress[]> lookup = NETWORK_DNS.submit(() -> network.getAllByName(hostname));
        try {
            return lookup.get(3500, TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException unavailable) {
            return new InetAddress[0];
        } finally {
            lookup.cancel(true);
        }
    }

    private String startNode(ProxyProfileStore.Saved node, long generation, String originalFence,
                             PreparedStart prepared, ProxyDns preferred, RouterDns routerDns) throws Exception {
        if (stopping || generation != GENERATION.get()) return "cancelled";
        String controller = install();
        String fence = originalFence == null ? readFence() : originalFence;
        if (fence == null) return "unknown";
        ProxyProfile profile = node.profile();
        if (prepared != null) {
            return startWithResolver(node, generation, controller, fence, prepared.resolver(), prepared, routerDns);
        }
        return tryGatewayDns(gatewayResolvers(profile, !node.url().isEmpty() || (routerDns != null && routerDns.forwarding()),
                preferred), generation,
                resolver -> new Observation(startWithResolver(node, generation, controller, fence, resolver, null, routerDns),
                        0, false)).code();
    }

    private String startWithResolver(ProxyProfileStore.Saved node, long generation, String controller,
                                     String fence, ProxyDns resolver, PreparedStart prepared, RouterDns routerDns) throws Exception {
        if (stopping || generation != GENERATION.get()) return "cancelled";
        ProxyProfile profile = node.profile();
        String url = prepared == null ? node.url() : prepared.checkedUrl();
        String upstream = prepared != null || url.isEmpty() ? "" : profile.config(false, resolver).toString();
        JSONArray gatewayAddresses = new JSONArray();
        boolean forwarding = routerDns != null && routerDns.forwarding();
        boolean routerDnsEnabled = routerDns != null && (forwarding || independentGateway(profile, resolver));
        if (forwarding && !independentGateway(profile, resolver)) {
            for (InetAddress address : resolveNetwork(routerDns.network(), profile.server())) {
                if (!benchmarkAddress(address) && address.getHostAddress().indexOf('%') < 0) {
                    gatewayAddresses.put(address.getHostAddress());
                }
            }
            if (gatewayAddresses.length() == 0) return "dns_failed";
        }
        byte[] config = (url + "\n" + upstream + "\n" + profile.config(true, resolver, routerDnsEnabled,
                gatewayAddresses)).getBytes(StandardCharsets.UTF_8);
        if (stopping || generation != GENERATION.get()) return "cancelled";
        if (!routerDnsStillCurrent(routerDns)) return "router_dns_network_changed";
        String expectedSession = UUID.randomUUID().toString();
        RootShell.Result response = invokeResult(controller, "start " + fence + (node.monitor() ? " monitor" : " manual")
                + (prepared == null ? " normal " : " prechecked ") + expectedSession
                + (!routerDnsEnabled ? "" : " " + (forwarding ? String.join(",", routerDns.addresses()) : "none")
                        + " " + Long.toUnsignedString(routerDns.network().getNetworkHandle())), config);
        String code = resultCode(response);
        if (stopping || generation != GENERATION.get()) return "cancelled";
        String session = sessionId(response);
        if ("timeout".equals(code) || "unknown".equals(code)) {
            RootShell.Result observed = invokeResult(controller, "status session", null);
            String observedCode = resultCode(observed);
            if (expectedSession.equals(sessionId(observed))
                    && ("routed".equals(observedCode) || "healthy".equals(observedCode))) {
                session = expectedSession;
                code = "start_confirmed";
            }
        }
        if (stopping || generation != GENERATION.get()) return "cancelled";
        if (started(code)) {
            if (!expectedSession.equals(session)) return "routed_without_snapshot";
            if (routerDnsEnabled) {
                confirmedRouterBinding = new RouterBinding(session, routerDns.link());
                if (forwarding) requestApplicationNetworkCheck(session, routerDns.link(), generation);
            }
            try {
                new ProxyProfileStore(context).saveActive(session, node, resolver);
            } catch (Exception failure) {
                return "routed_without_snapshot";
            }
            proxySessionChanged();
        }
        return code;
    }

    private static boolean started(String code) {
        return "routed".equals(code) || code.startsWith("verified") || "start_confirmed".equals(code)
                || "routed_without_snapshot".equals(code);
    }

    private static boolean uncertainStart(String code) {
        return "timeout".equals(code) || "unknown".equals(code) || "busy".equals(code)
                || "already_running".equals(code) || "recovery_unverified".equals(code);
    }

    private static String sessionId(RootShell.Result result) {
        for (String line : result.output.split("\\R")) {
            if (line.matches("proxy_session=[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
                return line.substring("proxy_session=".length());
            }
        }
        return null;
    }

    String stop() throws Exception {
        synchronized (RECOVERY) {
            stopping = true;
            GENERATION.incrementAndGet();
            try {
                String command = "if [ ! -e " + DIR + " ] && [ ! -L " + DIR
                        + " ]; then echo proxy=stopped; exit 0; fi; "
                        + TRUSTED + " || exit 1; exec /system/bin/sh -s stop";
                // The APK contains the entire controller. Recovery can execute
                // it directly even when the installed controller is outdated.
                try (InputStream input = context.getAssets().open(ASSETS + SCRIPT)) {
                    String result = resultCode(shell.stream(command, input, 45));
                    if ("stopped".equals(result)) {
                        try {
                            new ProxyProfileStore(context).clearActive();
                        } catch (IOException ignored) {
                            // A stale snapshot cannot match a later session.
                        }
                        proxySessionChanged();
                    }
                    return result;
                }
            } finally {
                stopping = false;
            }
        }
    }

    Observation status() throws Exception {
        RootShell.Result result = inspectResult("status blockers", null);
        if (result.hasLine("proxy_timezone_recovery_needed=1")) {
            try {
                if (result.hasLine("proxy_locale_state=restore_failed")) stageRegionLocale();
                inspect("timezone recover", null);
                RootShell.Result refreshed = inspectResult("status blockers", null);
                if (refreshed.ok()) result = refreshed;
            } catch (IOException | NoSuchAlgorithmException unavailable) {
                // Keep the known route and the individual restore-failure status visible.
            }
        }
        long healthSeconds = 0;
        for (String line : result.output.split("\\R")) {
            if (line.matches("proxy_health_at=[0-9]{1,12}")) {
                healthSeconds = Long.parseLong(line.substring("proxy_health_at=".length()));
            }
        }
        String code = resultCode(result);
        StartupBlocker blocker = StartupBlocker.UNKNOWN;
        if ("stopped".equals(code) && result.ok()) {
            if (result.hasLine("proxy_blocker=tun")) blocker = StartupBlocker.TUN;
            else if (result.hasLine("proxy_blocker=redirect")) blocker = StartupBlocker.REDIRECT;
            else if (result.hasLine("proxy_blocker=none")) blocker = StartupBlocker.NONE;
        }
        String session = sessionId(result);
        ProxyProfileStore.Saved active = null;
        if (session != null) {
            try {
                ProxyProfileStore.Active record = new ProxyProfileStore(context).active();
                if (record != null && session.equals(record.session())) active = record.node();
            } catch (Exception unreadable) {
                // Routing status remains usable when the encrypted profile is unavailable.
            }
        }
        return new Observation(code, healthSeconds, result.hasLine("proxy_policy=partial"), null, null, blocker,
                blockerDetail(result, blocker), TimezoneStatus.read(result, "proxy_timezone"),
                TimezoneStatus.read(result, "proxy_locale"), result.ok() && !"unknown".equals(code),
                session, active, StartFailure.read(result), routerDnsState(result), applicationNetworkState(session));
    }

    private void proxySessionChanged() {
        if (context instanceof LongVcApplication application) application.proxySessionChanged();
    }

    String setTimezoneFollow(boolean enabled) throws Exception {
        return setRegionFollow("timezone", enabled);
    }

    String setLocaleFollow(boolean enabled) throws Exception {
        return setRegionFollow("locale", enabled);
    }

    private String setRegionFollow(String action, boolean enabled) throws Exception {
        synchronized (LIFECYCLE) {
            if (stopping) return "cancelled";
            if (enabled) {
                prepareDirectory();
                // A reboot between committing the root option and returning
                // to the UI must still be able to restore an active lease.
                if (!context.getSharedPreferences(TIMEZONE_BOOT_PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(TIMEZONE_BOOT_ENABLED, true).commit()) return "timezone_apply_failed";
            }
            if ("locale".equals(action) && enabled) stageRegionLocale();
            String result = enabled ? invoke(stageController(), action + " on", null)
                    : inspect(action + " off", null);
            if (!enabled && ("timezone_off".equals(result) || "stopped".equals(result))) {
                return "timezone_off";
            }
            return result;
        }
    }

    private void stageRegionLocale() throws IOException, InterruptedException, NoSuchAlgorithmException {
        String file = "region-locale.dex";
        String digest = assetDigest(file);
        stage(file, "region-locale-" + digest + ".dex", digest);
    }

    void recoverTimezoneAfterBoot() throws Exception {
        if (shell.execute(TRUSTED + " && [ -f " + DIR + "/locale.lease ]", 3).ok()) stageRegionLocale();
        inspect("timezone recover", null);
    }

    private static String blockerDetail(RootShell.Result result, StartupBlocker blocker) {
        for (String line : result.output.split("\\R")) {
            boolean valid = switch (blocker) {
                case TUN -> line.matches("proxy_blocker_detail=tun [A-Za-z0-9_.-]{1,15}");
                case REDIRECT -> line.equals("proxy_blocker_detail=nftables") || line.matches(
                        "proxy_blocker_detail=ipv[46] [a-z0-9_]{1,16} [A-Za-z0-9_.:-]{1,32} [A-Za-z0-9_.:-]{1,32} (TPROXY|REDIRECT)")
                        || line.matches("proxy_blocker_detail=nftables [a-z0-9]{1,8}( [A-Za-z0-9_.:-]{1,32}){3} (tproxy|redirect)");
                default -> false;
            };
            if (valid) return line.substring("proxy_blocker_detail=".length());
        }
        return "";
    }

    String test(ProxyProfile profile, String url, long generation) throws Exception {
        synchronized (LIFECYCLE) {
            if (stopping || generation != GENERATION.get()) return "cancelled";
            String controller = install();
            String fence = readFence();
            if (fence == null) return "unknown";
            String action = "test " + fence;
            return tryGatewayDns(profile, true, generation, resolver -> new Observation(invoke(controller, action,
                    (url + "\n" + profile.config(false, resolver)).getBytes(StandardCharsets.UTF_8)), 0, false)).code();
        }
    }

    void cancelDownload(DownloadRequest request) {
        if (!request.cancelled.compareAndSet(false, true)) return;
        DOWNLOAD_CANCELLER.execute(() -> {
            String dir = request.directory();
            try {
                shell.execute(TRUSTED + " || exit 1; umask 077; if trusted_dir " + dir
                        + "; then : > " + dir + "/cancelled; fi", 10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException ignored) {
                // The root transfer also has its own deadline.
            }
        });
    }

    Observation download(ProxyProfile profile, long generation, DownloadRequest request) throws Exception {
        synchronized (LIFECYCLE) {
            if (request.isCancelled() || stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
            String controller = install();
            String fence = readFence();
            if (fence == null) return new Observation("unknown", 0, false);
            String dir = request.directory();
            if (!shell.execute(TRUSTED + " || exit 1; umask 077; mkdir " + dir, 10).ok()) {
                return new Observation("unknown", 0, false);
            }
            try {
                return tryGatewayDns(profile, true, generation, resolver -> {
                    if (request.isCancelled()) return new Observation("cancelled", 0, false);
                    RootShell.Result result = invokeResult(controller, "download " + fence + " " + request.id,
                            profile.config(false, resolver).toString().getBytes(StandardCharsets.UTF_8));
                    return request.isCancelled() ? new Observation("cancelled", 0, false) : downloadResult(result);
                });
            } finally {
                try {
                    shell.executeStageCleanup(TRUSTED + " || exit 1; if trusted_dir " + dir + "; then rm -f -- "
                            + dir + "/cancelled; rmdir " + dir + "; fi", 8);
                } catch (IOException ignored) {
                    // This directory contains only the optional cancellation marker.
                }
            }
        }
    }

    private static Observation downloadResult(RootShell.Result result) {
        String status = resultCode(result);
        if (!"downloaded".equals(status)) return new Observation(status, 0, false);
        for (String line : result.output.split("\\R")) {
            if (line.matches("proxy_speed=[0-9]{1,5}:[1-9][0-9]{0,4}")) {
                String[] times = line.substring("proxy_speed=".length()).split(":");
                return new Observation(status, 0, false, new SpeedSample(Long.parseLong(times[0]), Long.parseLong(times[1])), null);
            }
        }
        return new Observation("download_invalid", 0, false);
    }

    Observation locateProfile(ProxyProfile profile, long generation) throws Exception {
        if (stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
        String controller = install();
        String fence = readFence();
        if (fence == null) return new Observation("unknown", 0, false);
        return tryGatewayDns(profile, true, generation, resolver -> {
            byte[] config = profile.config(false, resolver).toString().getBytes(StandardCharsets.UTF_8);
            return locationResult(invokeResult(controller, "location " + fence + " profile", config));
        });
    }

    Observation locateTun(long generation, boolean sync) throws Exception {
        String fence = readFence();
        if (stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
        if (fence == null) return new Observation("location_route_unverified", 0, false);
        return locationResult(inspectResult("location " + fence + (sync ? " tun-sync" : " tun"), null));
    }

    private static Observation locationResult(RootShell.Result result) {
        String status = resultCode(result);
        if (!"located".equals(status)) return new Observation(status, 0, false);
        for (String line : result.output.split("\\R")) {
            if (line.startsWith("proxy_location=")) {
                try {
                    ProxyLocation location = ProxyLocation.parse(line.substring("proxy_location=".length()));
                    return new Observation(status, 0, false, null, location);
                } catch (IllegalArgumentException | JSONException ignored) {
                    break;
                }
            }
        }
        return new Observation("location_invalid", 0, false);
    }

    private Observation tryGatewayDns(ProxyProfile profile, boolean probe, long generation, DnsAttempt attempt) throws Exception {
        return tryGatewayDns(gatewayResolvers(profile, probe, null), generation, attempt);
    }

    private static ProxyDns[] gatewayResolvers(ProxyProfile profile, boolean probe, ProxyDns preferred) {
        return profile.dns.attempts(profile.usesGatewayHostname(), probe && profile.canUseAutomaticDoh(), preferred);
    }

    private Observation tryGatewayDns(ProxyDns[] resolvers, long generation, DnsAttempt attempt) throws Exception {
        for (int i = 0; i < resolvers.length; i++) {
            if (stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
            ProxyDns resolver = resolvers[i];
            Observation result = attempt.run(resolver);
            if (i == resolvers.length - 1 || !ProxyDns.retryable(result.code())) {
                return new Observation(resolver.identifySuccess(result.code()), 0, false, result.speed(), result.location());
            }
        }
        return new Observation("unknown", 0, false);
    }

    @FunctionalInterface
    private interface DnsAttempt { Observation run(ProxyDns resolver) throws Exception; }

    String verify(String url, long generation) throws Exception {
        synchronized (LIFECYCLE) {
            return withFence("verify", (url + "\n").getBytes(StandardCharsets.UTF_8), generation);
        }
    }

    private String withFence(String action, byte[] input, long generation) throws Exception {
        String fence = readFence();
        if (stopping || generation != GENERATION.get()) return "cancelled";
        return fence == null ? "unknown" : inspect(action + " " + fence, input);
    }

    private String readFence() throws IOException, InterruptedException {
        RootShell.Result result = shell.execute(TRUSTED + " || exit 1; "
                + "if [ -f " + DIR + "/stop.epoch ]; then cat " + DIR + "/stop.epoch; else echo initial; fi", 12);
        if (!result.ok()) return null;
        for (String line : result.output.split("\\R")) {
            if (line.equals("initial") || line.matches("[0-9a-f-]{36}")) return line;
        }
        return null;
    }

    private String inspect(String action, byte[] input) throws IOException, InterruptedException, NoSuchAlgorithmException {
        return resultCode(inspectResult(action, input));
    }

    private RootShell.Result inspectResult(String action, byte[] input)
            throws IOException, InterruptedException, NoSuchAlgorithmException {
        RootShell.Result state = shell.execute("if [ ! -e " + DIR + " ] && [ ! -L " + DIR
                + " ]; then echo proxy=stopped; else " + TRUSTED + "; fi", 12);
        if (!state.ok() || state.hasLine("proxy=stopped")) return state;
        return invokeResult(stageController(), action, input);
    }

    private String invoke(String sha, String action, byte[] input) throws Exception {
        return resultCode(invokeResult(sha, action, input));
    }

    private RootShell.Result invokeResult(String sha, String action, byte[] input)
            throws IOException, InterruptedException {
        String path = DIR + "/controller-" + sha + ".sh";
        String command = TRUSTED + " || exit 1; "
                + verify(path, sha) + " || exit 1; exec sh " + path + " " + action;
        if (input == null) {
            return shell.execute(command, action.endsWith(" tun-sync") ? 44
                    : action.startsWith("router-dns-rebind ") ? 35
                    : action.startsWith("switch-stop ") ? 44 : action.startsWith("location ") ? 26 : 20);
        }
        int seconds = 24;
        if (action.startsWith("start ")) seconds = action.contains(" prechecked ") ? 72 : 96;
        else if (action.startsWith("verify ") || action.endsWith(" startup")) seconds = 34;
        else if (action.startsWith("download ")) seconds = 28;
        return shell.stream(command, new ByteArrayInputStream(input), seconds);
    }

    private static String resultCode(RootShell.Result result) {
        if (result.timedOut) return "timeout";
        if (result.outputTruncated) return "unknown";
        // The helper prints only structured operation codes. Do not display su or core logs.
        for (String line : result.output.split("\\R")) {
            if (line.matches("proxy=[a-z_]+")) {
                String code = line.substring("proxy=".length());
                if (result.streamError == null || code.equals("stopped") || code.equals("cancelled")) return code;
            }
        }
        return "unknown";
    }

    private void prepareDirectory() throws IOException, InterruptedException {
        String prepare = RootShell.TRUSTED_STORAGE
                + "ensure_trusted_dir /data/cr 711 && ensure_trusted_dir " + DIR + " 700";
        if (!shell.execute(prepare, 12).ok()) throw new IOException("proxy_storage");
    }

    private String install() throws Exception {
        prepareDirectory();
        if (shell.execute(TRUSTED + " && [ -f " + DIR + "/locale.enabled ]", 5).ok()) stageRegionLocale();
        String coreDigest;
        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                context.getAssets().open(ASSETS + BINARY + ".sha256"), StandardCharsets.US_ASCII))) {
            coreDigest = input.readLine();
        }
        if (coreDigest == null || !coreDigest.matches("[a-f0-9]{64}")) throw new IOException("proxy_asset");
        stage(BINARY, BINARY, coreDigest);
        return stageController();
    }

    private String stageController() throws IOException, InterruptedException, NoSuchAlgorithmException {
        String digest = assetDigest(SCRIPT);
        stage(SCRIPT, "controller-" + digest + ".sh", digest);
        return digest;
    }

    private void stage(String asset, String name, String expected) throws IOException, InterruptedException {
        String target = DIR + "/" + name;
        if (shell.execute(TRUSTED + " && " + verify(target, expected), 16).ok()) return;
        String temp = DIR + "/.upload-" + UUID.randomUUID();
        String coreLock = BINARY.equals(name) ? "exec 9>" + DIR + "/session.lock; timeout 6 flock -x 8 8>&9; " : "";
        String runningGuard = BINARY.equals(name) ? "for executable in /proc/[0-9]*/exe; do "
                + "[ \"$(readlink \"$executable\" 2>/dev/null)\" != " + target + " ] || exit 1; done; " : "";
        String write = "set -eu; " + TRUSTED + " || exit 1; umask 077; "
                + "trap 'rm -f -- " + temp + "' EXIT; cat > " + temp + "; " + verify(temp, expected) + " || exit 1"
                + "; chmod " + (asset.endsWith(".dex") ? "400 " : "700 ") + temp + "; " + coreLock
                + "if " + verify(target, expected) + "; then exit 0; fi; "
                + runningGuard + "mv -f -- " + temp + " " + target;
        try (InputStream input = context.getAssets().open(ASSETS + asset)) {
            if (!shell.stream(write, input, 35).ok()) throw new IOException("proxy_asset");
        }
    }

    private String assetDigest(String name) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = context.getAssets().open(ASSETS + name)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        StringBuilder text = new StringBuilder(64);
        for (byte value : digest.digest()) {
            text.append(Character.forDigit((value >> 4) & 15, 16));
            text.append(Character.forDigit(value & 15, 16));
        }
        return text.toString();
    }

    private static String verify(String path, String digest) {
        return "[ -f " + path + " ] && [ ! -L " + path + " ] && "
                + "[ \"$(sha256sum " + path + " | cut -d ' ' -f 1)\" = " + digest + " ]";
    }
}
