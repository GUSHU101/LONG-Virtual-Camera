package com.gushu.longvc;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LongVcApplication extends Application {
    // One process-wide queue prevents a configuration change from creating a
    // second Activity executor that races an in-flight root transaction.
    private static final ExecutorService ROOT_OPERATIONS =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "longvc-root-operation");
                thread.setDaemon(true);
                return thread;
            });
    // Recovery must never sit behind a multi-gigabyte media import. It gets a
    // dedicated worker and first interrupts the currently running ordinary
    // operation. The device-side controller lock still serializes mutations.
    private static final ExecutorService EMERGENCY_OPERATIONS =
            Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "longvc-emergency-stop");
                thread.setDaemon(true);
                return thread;
            });
    private final StudioOperations studioOperations = new StudioOperations(
            new RootOperations(ROOT_OPERATIONS, EMERGENCY_OPERATIONS),
            new Handler(Looper.getMainLooper())::post);
    private RootProxyController proxyController;
    private ProxyNetworkMonitor proxyNetworkMonitor;

    StudioOperations studioOperations() {
        return studioOperations;
    }

    RootProxyController proxyController() {
        return proxyController;
    }

    void proxySessionChanged() {
        proxyNetworkMonitor.sessionChanged();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        proxyController = new RootProxyController(this);
        proxyNetworkMonitor = new ProxyNetworkMonitor(this, proxyController);
        proxySessionChanged();
    }
}
