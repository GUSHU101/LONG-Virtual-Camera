package com.gushu.longvc;

import android.content.Context;

import org.json.JSONException;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class RootProxyController {
    record SpeedSample(long firstByteMillis, long downloadMillis) {
        double megabitsPerSecond() { return 8_000_000 * 8.0 / (downloadMillis * 1000); }
    }
    enum StartupBlocker { NONE, TUN, REDIRECT, UNKNOWN }

    record Observation(String code, long healthSeconds, boolean policyLimited, SpeedSample speed, ProxyLocation location,
                       StartupBlocker startupBlocker, String blockerDetail) {
        Observation(String code, long healthSeconds, boolean policyLimited, SpeedSample speed, ProxyLocation location) {
            this(code, healthSeconds, policyLimited, speed, location, StartupBlocker.UNKNOWN, "");
        }
        Observation(String code, long healthSeconds, boolean policyLimited) { this(code, healthSeconds, policyLimited, null, null); }
    }
    static final ExecutorService RECOVERY_WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService DOWNLOAD_CANCELLER = Executors.newSingleThreadExecutor();
    private static final String DIR = "/data/cr/proxy";
    private static final String ASSETS = "proxy/arm64-v8a/";
    private static final String SCRIPT = "longvc-proxy.sh";
    private static final String BINARY = "sing-box";
    private static final String TRUSTED = RootShell.TRUSTED_STORAGE + "trusted_dir /data/cr && trusted_dir " + DIR;
    private static final Object LIFECYCLE = new Object();
    private static final Object RECOVERY = new Object();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static volatile boolean stopping;
    private final Context context;
    private final RootShell shell = new RootShell();

    RootProxyController(Context context) {
        this.context = context.getApplicationContext();
    }

    static long submissionGeneration() { return GENERATION.get(); }

    static final class DownloadRequest {
        private final String id = UUID.randomUUID().toString();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        boolean isCancelled() { return cancelled.get(); }
        private String directory() { return DIR + "/download-" + id; }
    }

    String start(ProxyProfile profile, String url, boolean monitor, long generation) throws Exception {
        synchronized (LIFECYCLE) {
            if (stopping || generation != GENERATION.get()) return "cancelled";
            String controller = install();
            String fence = readFence();
            if (fence == null) return "unknown";
            if (stopping || generation != GENERATION.get()) return "cancelled";
            String result = tryGatewayDns(profile, !url.isEmpty(), generation, resolver -> {
                byte[] config = (url + "\n" + (url.isEmpty() ? "" : profile.config(false, resolver)) + "\n"
                        + profile.config(true, resolver)).getBytes(StandardCharsets.UTF_8);
                return new Observation(invoke(controller, "start " + fence + (monitor ? " monitor" : " manual"), config), 0, false);
            }).code();
            if ("timeout".equals(result) || "unknown".equals(result)) {
                return switch (stop()) {
                    case "stopped" -> "start_recovered";
                    case "stop_pending" -> "stop_pending";
                    default -> "recovery_unverified";
                };
            }
            return result;
        }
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
                    return resultCode(shell.stream(command, input, 24));
                }
            } finally {
                stopping = false;
            }
        }
    }

    Observation status() throws Exception {
        RootShell.Result result = inspectResult("status blockers", null);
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
        return new Observation(code, healthSeconds, result.hasLine("proxy_policy=partial"), null, null, blocker,
                blockerDetail(result, blocker));
    }

    private static String blockerDetail(RootShell.Result result, StartupBlocker blocker) {
        for (String line : result.output.split("\\R")) {
            boolean valid = switch (blocker) {
                case TUN -> line.matches("proxy_blocker_detail=tun [A-Za-z0-9_.-]{1,15}");
                case REDIRECT -> line.equals("proxy_blocker_detail=nftables") || line.matches(
                        "proxy_blocker_detail=ipv[46] [a-z0-9_]{1,16} [A-Za-z0-9_.:-]{1,32} [A-Za-z0-9_.:-]{1,32} (TPROXY|REDIRECT)");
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
            return tryGatewayDns(profile, true, generation, resolver -> new Observation(invoke(controller, "test " + fence,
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

    Observation locateTun(long generation) throws Exception {
        String fence = readFence();
        if (stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
        if (fence == null) return new Observation("location_route_unverified", 0, false);
        return locationResult(inspectResult("location " + fence + " tun", null));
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
        ProxyDns[] resolvers = profile.dns.attempts(profile.usesGatewayHostname(), probe && profile.canUseAutomaticDoh());
        for (int i = 0; i < resolvers.length; i++) {
            if (stopping || generation != GENERATION.get()) return new Observation("cancelled", 0, false);
            ProxyDns resolver = resolvers[i];
            Observation result = attempt.run(resolver);
            if (i == resolvers.length - 1 || !resolver.retryable(result.code())) {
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

    private String inspect(String action, byte[] input) throws Exception {
        return resultCode(inspectResult(action, input));
    }

    private RootShell.Result inspectResult(String action, byte[] input) throws Exception {
        RootShell.Result state = shell.execute("if [ ! -e " + DIR + " ] && [ ! -L " + DIR
                + " ]; then echo proxy=stopped; else " + TRUSTED + "; fi", 12);
        if (!state.ok() || state.hasLine("proxy=stopped")) return state;
        return invokeResult(stageController(), action, input);
    }

    private String invoke(String sha, String action, byte[] input) throws Exception {
        return resultCode(invokeResult(sha, action, input));
    }

    private RootShell.Result invokeResult(String sha, String action, byte[] input) throws Exception {
        String path = DIR + "/controller-" + sha + ".sh";
        String command = TRUSTED + " || exit 1; "
                + verify(path, sha) + " || exit 1; exec sh " + path + " " + action;
        if (input == null) return shell.execute(command, action.startsWith("location ") ? 26 : 20);
        int seconds = 24;
        if (action.startsWith("start ")) seconds = 58;
        else if (action.startsWith("verify ")) seconds = 34;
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

    private String install() throws Exception {
        String prepare = RootShell.TRUSTED_STORAGE
                + "ensure_trusted_dir /data/cr 711 && ensure_trusted_dir " + DIR + " 700";
        if (!shell.execute(prepare, 12).ok()) throw new IOException("proxy_storage");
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
                + "; chmod 700 " + temp + "; " + coreLock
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
