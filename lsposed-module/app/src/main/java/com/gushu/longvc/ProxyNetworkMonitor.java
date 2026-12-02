package com.gushu.longvc;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class ProxyNetworkMonitor {
    private static final long SETTLE_MILLIS = 900;
    private static final long RETRY_MILLIS = 5000;
    private static final int MAX_RETRIES = 2;

    private final RootProxyController controller;
    private final ProxyProfileStore profiles;
    private final ConnectivityManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable reconcile = this::reconcile;
    private boolean registered;
    private boolean running;
    private boolean pending;
    private int retries;
    private int revision;

    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) { changed(); }
        @Override public void onLost(Network network) { changed(); }
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) { changed(); }
    };

    ProxyNetworkMonitor(Context context, RootProxyController controller) {
        this.controller = controller;
        profiles = new ProxyProfileStore(context);
        manager = context.getSystemService(ConnectivityManager.class);
    }

    void sessionChanged() {
        main.post(() -> {
            if (manager == null) return;
            if (!profiles.hasActiveSnapshot()) {
                if (registered) {
                    registered = false;
                    revision++;
                    pending = false;
                    main.removeCallbacks(reconcile);
                    manager.unregisterNetworkCallback(callback);
                }
                return;
            }
            if (!registered) {
                try {
                    manager.registerDefaultNetworkCallback(callback, main);
                    registered = true;
                } catch (RuntimeException unavailable) {
                    return;
                }
            }
            changed();
        });
    }

    private void changed() {
        if (!registered) return;
        revision++;
        retries = 0;
        schedule(SETTLE_MILLIS);
    }

    private void schedule(long delay) {
        main.removeCallbacks(reconcile);
        main.postDelayed(reconcile, delay);
    }

    private void reconcile() {
        if (!registered) return;
        if (running) {
            pending = true;
            return;
        }
        running = true;
        int expected = revision;
        worker.execute(() -> {
            boolean current = false;
            try {
                current = controller.reconcileDefaultNetwork();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | NoSuchAlgorithmException | SecurityException unavailable) {
                // Retry transient root and network errors while the session is still active.
            } finally {
                boolean retry = !current;
                main.post(() -> finish(expected, retry));
            }
        });
    }

    private void finish(int expected, boolean retry) {
        running = false;
        if (!registered) return;
        if (pending) {
            pending = false;
            schedule(SETTLE_MILLIS);
        } else if (revision == expected && retry && retries < MAX_RETRIES) {
            retries++;
            schedule(RETRY_MILLIS);
        }
    }
}
