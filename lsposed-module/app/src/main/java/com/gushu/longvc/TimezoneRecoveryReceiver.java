package com.gushu.longvc;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class TimezoneRecoveryReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())
                || !context.getSharedPreferences(RootProxyController.TIMEZONE_BOOT_PREFS, Context.MODE_PRIVATE)
                        .getBoolean(RootProxyController.TIMEZONE_BOOT_ENABLED, false)) return;
        PendingResult pending = goAsync();
        RootProxyController.RECOVERY_WORKER.execute(() -> {
            try {
                new RootProxyController(context).recoverTimezoneAfterBoot();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // Leave the recovery record in place for the next app launch.
            } finally {
                pending.finish();
            }
        });
    }
}
