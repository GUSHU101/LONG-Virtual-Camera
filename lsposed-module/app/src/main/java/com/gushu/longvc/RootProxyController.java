package com.gushu.longvc;

import android.content.Context;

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
import java.util.concurrent.atomic.AtomicLong;

final class RootProxyController {
    static final ExecutorService RECOVERY_WORKER = Executors.newSingleThreadExecutor();
    private static final String DIR = "/data/cr/proxy";
    private static final String ASSETS = "proxy/arm64-v8a/";
    private static final String SCRIPT = "longvc-proxy.sh";
    private static final String ROUTE_CHECK = "route-check.awk";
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

    String start(ProxyProfile profile, String url, boolean monitor) throws Exception {
        long generation = GENERATION.get();
        byte[] config = (url + "\n" + (url.isEmpty() ? "" : profile.config(false)) + "\n"
                + profile.config(true)).getBytes(StandardCharsets.UTF_8);
        synchronized (LIFECYCLE) {
            if (stopping || generation != GENERATION.get()) return "cancelled";
            install();
            String fence = readFence();
            if (fence == null) return "unknown";
            if (stopping || generation != GENERATION.get()) return "cancelled";
            String result = invoke("start " + fence + (monitor ? " monitor" : " manual"), config);
            if ("timeout".equals(result) || "unknown".equals(result)) {
                return "stopped".equals(stop()) ? "start_recovered" : "recovery_unverified";
            }
            return result;
        }
    }

    String stop() throws Exception {
        synchronized (RECOVERY) {
            stopping = true;
            GENERATION.incrementAndGet();
            try {
                return inspect("stop", null);
            } finally {
                stopping = false;
            }
        }
    }

    String status() throws Exception {
        synchronized (LIFECYCLE) {
            return inspect("status", null);
        }
    }

    String test(ProxyProfile profile, String url) throws Exception {
        long generation = GENERATION.get();
        byte[] payload = (url + "\n" + profile.config(false)).getBytes(StandardCharsets.UTF_8);
        synchronized (LIFECYCLE) {
            install();
            return withFence("test", payload, generation);
        }
    }

    String verify(String url) throws Exception {
        long generation = GENERATION.get();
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
        RootShell.Result state = shell.execute("if [ ! -e " + DIR + " ] && [ ! -L " + DIR
                + " ]; then echo proxy=stopped; else " + TRUSTED + "; fi", 12);
        if (!state.ok()) return "unknown";
        if (state.hasLine("proxy=stopped")) return "stopped";
        stageController();
        return invoke(action, input);
    }

    private String invoke(String action, byte[] input) throws Exception {
        String sha = scriptDigest();
        String path = DIR + "/" + SCRIPT;
        String command = TRUSTED + " || exit 1; "
                + verify(path, sha) + " || exit 1; exec sh " + path + " " + action;
        RootShell.Result result = input == null ? shell.execute(command, 20)
                : shell.stream(command, new ByteArrayInputStream(input), action.startsWith("start ") ? 58 : 24);
        if (result.timedOut) return "timeout";
        if (result.outputTruncated || result.streamError != null) return "unknown";
        // The helper prints only structured operation codes. Do not display su or core logs.
        for (String line : result.output.split("\\R")) {
            if (line.matches("proxy=[a-z_]+")) return line.substring("proxy=".length());
        }
        return "unknown";
    }

    private void install() throws Exception {
        String prepare = RootShell.TRUSTED_STORAGE
                + "ensure_trusted_dir /data/cr 711 && ensure_trusted_dir " + DIR + " 700";
        if (!shell.execute(prepare, 12).ok()) throw new IOException("proxy_storage");
        String coreDigest;
        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                context.getAssets().open(ASSETS + BINARY + ".sha256"), StandardCharsets.US_ASCII))) {
            coreDigest = input.readLine();
        }
        if (coreDigest == null || !coreDigest.matches("[a-f0-9]{64}")) throw new IOException("proxy_asset");
        stage(BINARY, coreDigest);
        stageController();
    }

    private void stageController() throws IOException, InterruptedException, NoSuchAlgorithmException {
        stage(ROUTE_CHECK, assetDigest(ROUTE_CHECK));
        stage(SCRIPT, assetDigest(SCRIPT));
    }

    private void stage(String name, String expected) throws IOException, InterruptedException {
        String target = DIR + "/" + name;
        if (shell.execute(TRUSTED + " && " + verify(target, expected), 16).ok()) return;
        String temp = DIR + "/.upload-" + UUID.randomUUID();
        String runningGuard = BINARY.equals(name) ? "for executable in /proc/[0-9]*/exe; do "
                + "[ \"$(readlink \"$executable\" 2>/dev/null)\" != " + target + " ] || exit 1; done; " : "";
        String write = "set -eu; " + TRUSTED + " || exit 1; umask 077; "
                + "trap 'rm -f -- " + temp + "' EXIT; cat > " + temp + "; " + verify(temp, expected) + " || exit 1"
                + "; chmod 700 " + temp + "; exec 9>" + DIR + "/session.lock; timeout 6 flock -x 8 8>&9; "
                + "if " + verify(target, expected) + "; then exit 0; fi; "
                + runningGuard + "mv -f -- " + temp + " " + target;
        try (InputStream input = context.getAssets().open(ASSETS + name)) {
            if (!shell.stream(write, input, 35).ok()) throw new IOException("proxy_asset");
        }
    }

    private String scriptDigest() throws IOException, NoSuchAlgorithmException {
        return assetDigest(SCRIPT);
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
