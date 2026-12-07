package com.gushu.longvc;

import android.util.Log;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam;

public final class ModuleMain extends XposedModule {
    private static final String TAG = "LONGVirtualCamera";
    private static final String PROXY_INTERFACE = "lvcproxy0";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log(Log.INFO, TAG, "module loaded in " + param.getProcessName());
        log(Log.INFO, TAG, "framework=" + getFrameworkName()
                + " version=" + getFrameworkVersionCode() + " api=" + getApiVersion());
        boolean systemCapable = (getFrameworkProperties() & PROP_CAP_SYSTEM) != 0L;
        log(systemCapable ? Log.INFO : Log.ERROR, TAG,
                "system scope capability=" + systemCapable);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        // Scope is the switch: only apps explicitly selected in LSPosed receive
        // these Java API hooks. The system service keeps its real interface list.
        if (android.os.Process.myUid() < android.os.Process.FIRST_APPLICATION_UID
                || "system".equals(param.getPackageName()) || "android".equals(param.getPackageName())) return;
        try {
            hook(NetworkInterface.class.getMethod("getNetworkInterfaces")).intercept(chain -> {
                @SuppressWarnings("unchecked")
                Enumeration<NetworkInterface> original = (Enumeration<NetworkInterface>) chain.proceed();
                if (original == null) return null;
                ArrayList<NetworkInterface> visible = new ArrayList<>();
                while (original.hasMoreElements()) {
                    NetworkInterface candidate = original.nextElement();
                    if (!PROXY_INTERFACE.equals(candidate.getName())) visible.add(candidate);
                }
                return Collections.enumeration(visible);
            });
            hook(NetworkInterface.class.getMethod("getByName", String.class)).intercept(chain ->
                    PROXY_INTERFACE.equals(chain.getArg(0)) ? null : chain.proceed());
            hook(NetworkInterface.class.getMethod("getByIndex", int.class)).intercept(chain -> {
                NetworkInterface result = (NetworkInterface) chain.proceed();
                return result != null && PROXY_INTERFACE.equals(result.getName()) ? null : result;
            });
            hook(NetworkInterface.class.getMethod("getByInetAddress", InetAddress.class)).intercept(chain -> {
                NetworkInterface result = (NetworkInterface) chain.proceed();
                return result != null && PROXY_INTERFACE.equals(result.getName()) ? null : result;
            });
            log(Log.INFO, TAG, "proxy interface Java API filter active for " + param.getPackageName());
        } catch (ReflectiveOperationException | SecurityException failure) {
            log(Log.ERROR, TAG, "proxy interface filter unavailable", failure);
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        // Deliberately no per-app Java camera hooks. The global media path is the
        // one native cameraserver hook managed by the root control plane.
        log(Log.INFO, TAG, "system_server active; native global control plane ready, classloader="
                + param.getClassLoader());
    }
}
