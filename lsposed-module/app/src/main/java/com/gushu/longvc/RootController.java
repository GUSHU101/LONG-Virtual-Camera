package com.gushu.longvc;

import android.content.Context;
import android.net.Uri;

import java.io.IOException;

final class RootController {
    enum Action {
        ARM_CAMERA("arm-camera", true),
        DISARM_CAMERA("disarm-camera", false),
        ARM_PHOTO("arm-photo", true),
        DISARM_PHOTO("disarm-photo", false),
        ARM_MIC("arm-mic", true),
        DISARM_MIC("disarm-mic", false),
        STOP_ALL("stop-all", false);

        final String command;
        final boolean requiresNativePayload;

        Action(String command, boolean requiresNativePayload) {
            this.command = command;
            this.requiresNativePayload = requiresNativePayload;
        }
    }

    static final class CameraActionException extends IOException {
        final int messageResource;

        CameraActionException(String message, int messageResource) {
            super(message);
            this.messageResource = messageResource;
        }
    }

    private static volatile int cameraStartFailure;

    private final RootShell shell = new RootShell();
    private final PayloadInstaller installer;
    private final MediaSourceManager mediaSources;

    RootController(Context context) {
        installer = new PayloadInstaller(context, shell);
        mediaSources = new MediaSourceManager(context, shell);
    }

    RuntimeState requestRootAndReadStatus() throws IOException, InterruptedException {
        RootShell.Result root = shell.execute("id -u", 15L);
        if (!root.ok() || !"0".equals(root.output.trim())) {
            return RuntimeState.noRoot(root.describe());
        }
        return status();
    }

    RuntimeState installAndReadStatus() throws IOException, InterruptedException {
        installer.install();
        return status();
    }

    static boolean isCameraStartPaused() {
        return cameraStartFailure != 0;
    }

    RuntimeState run(Action action) throws IOException, InterruptedException {
        String cameraError = switch (action) {
            case ARM_CAMERA -> "camera_arm_failed";
            case ARM_PHOTO -> "photo_arm_failed";
            default -> null;
        };
        int startupFailure = cameraStartFailure;
        if (cameraError != null && startupFailure != 0) {
            throw new CameraActionException("Camera start is paused", startupFailure);
        }
        if (action.requiresNativePayload) {
            if (!installer.isCurrent()) installer.install();
        } else {
            // An emergency disable/restore must not depend on healthy native
            // binaries. Repair just the audited control script if necessary.
            installer.ensureControlScript();
        }
        RootShell.Result result = shell.execute(
                PayloadInstaller.REMOTE_SCRIPT + " " + action.command, 45L);
        if (!result.ok() || !result.hasLine("result=ok")
                || !result.hasLine("action=" + action.command)) {
            if (cameraError != null) {
                boolean initFailed = result.reportsFailure(cameraError, "cr_injector: FAIL rc=17");
                if (initFailed && result.hasLine("camera_init=output_unavailable")) {
                    startupFailure = R.string.camera_output_unavailable;
                } else if (initFailed && result.hasLine("camera_init=hook_install_failed")) {
                    startupFailure = R.string.camera_hook_install_failed;
                }
                if (startupFailure != 0) cameraStartFailure = startupFailure;
                if (result.reportsFailure(cameraError, "camera_recovery=unverified")) {
                    throw new CameraActionException("Camera recovery could not be verified",
                            R.string.camera_recovery_failed);
                }
                if (startupFailure != 0) {
                    throw new CameraActionException("Camera output setup failed", startupFailure);
                }
                if (result.reportsFailure(cameraError, "camera_devices=not_ready")) {
                    throw new CameraActionException("Camera devices did not become ready",
                            R.string.camera_devices_not_ready);
                }
                if (initFailed) {
                    throw new CameraActionException("Camera module initialization failed (rc=17)",
                            R.string.camera_initialization_failed);
                }
            }
            throw new IOException(action.command + " failed: " + result.describe());
        }
        RuntimeState state = status();
        if (action == Action.STOP_ALL && !state.isStopped()) {
            throw new IOException("stop-all returned but the runtime is still active or unverified");
        }
        return state;
    }

    RuntimeState stageVideo(Uri uri) throws IOException, InterruptedException {
        return replaceMedia(mediaSources.prepareVideo(uri));
    }

    RuntimeState stageImage(Uri uri) throws IOException, InterruptedException {
        return replaceMedia(mediaSources.prepareImage(uri));
    }

    RuntimeState stageAudio(Uri uri) throws IOException, InterruptedException {
        return replaceMedia(mediaSources.prepareAudio(uri));
    }

    private RuntimeState replaceMedia(MediaSourceManager.PreparedMedia media)
            throws IOException, InterruptedException {
        try (media) {
            media.validateDecode(installer);
            RuntimeState state = replaceSource(() -> mediaSources.commitMedia(media));
            if (!media.confirmsVisualImport(state)) {
                throw new IOException("已无法确认导入的画面来源。请刷新状态，核对其他操作是否更换了来源。");
            }
            return state;
        }
    }

    RuntimeState configureObs(String url, boolean obsAudio)
            throws IOException, InterruptedException {
        if (mediaSources.obsSettingsMatch(url, obsAudio)) return status();
        return replaceSource(() -> mediaSources.configureObs(url, obsAudio));
    }

    RuntimeState configureObsAudio(String url) throws IOException, InterruptedException {
        if (mediaSources.obsAudioSettingsMatch(url)) return status();
        return replaceSource(() -> mediaSources.configureObsAudio(url));
    }

    RuntimeState status() throws IOException, InterruptedException {
        // Never execute an unknown/corrupt file as root merely to read status.
        // A degraded but rooted fallback keeps repair and emergency-stop UI
        // available instead of misreporting the device as non-rooted.
        boolean scriptCurrent = installer.isControlScriptCurrent();
        String command;
        if (scriptCurrent) {
            command = PayloadInstaller.REMOTE_SCRIPT + " status";
        } else {
            command = "echo schema=1; echo root=1; echo installed=0; "
                    + "echo source_mode=unknown; echo visual_source_ready=0; "
                    + "echo visual_mode=local; echo audio_mode=local; "
                    + "echo visual_kind=none; "
                    + "echo audio_source_ready=0; echo obs_configured=0; "
                    + "echo obs_pull_running=0; "
                    + "echo camera_enabled=0; echo photo_enabled=0; echo mic_enabled=0; "
                    + "echo video_feeder_ready=0; echo audio_feeder_ready=0; "
                    + "echo camera_hook_ready=0; echo audio_hook_ready=0; "
                    + "echo video_channel_ready=0; echo audio_channel_ready=0; "
                    + "echo abi=$(getprop ro.product.cpu.abi 2>/dev/null); "
                    + "echo selinux=$(getenforce 2>/dev/null); echo result=degraded";
        }
        RootShell.Result result = shell.execute(command, 15L);
        if (!result.ok()) {
            throw new IOException("controller status unavailable: " + result.describe());
        }
        boolean hashesCurrent = installer.isCurrent();
        return RuntimeState.parseController(result.output, scriptCurrent, hashesCurrent);
    }

    String readObsVideoStatus() throws IOException, InterruptedException {
        if (!installer.isControlScriptCurrent()) return "unknown";
        RootShell.Result result = shell.execute(PayloadInstaller.REMOTE_SCRIPT + " obs-video-status", 4L);
        if (!result.ok()) return "unknown";
        String value = result.output.trim();
        return value.equals("waiting") || value.equals("stalled") || value.matches("[0-9]{2,4}x[0-9]{2,4}")
                ? value : "unknown";
    }

    private RuntimeState replaceSource(SourceMutation mutation)
            throws IOException, InterruptedException {
        // Source staging only needs root, but status and rollback must still be
        // driven by the exact audited controller script bundled in this APK.
        installer.ensureControlScript();
        RuntimeState before = status();
        boolean active = before.cameraEnabled || before.photoEnabled || before.micEnabled;
        if (active || !before.modeMarkersClear || !before.feedersIdle) run(Action.STOP_ALL);
        MediaSourceManager.SourceChange change;
        try {
            change = mutation.apply();
        } catch (InterruptedException cancelled) {
            // Emergency stop deliberately interrupts media staging. Restoring
            // the old leases here would race recovery and re-arm replacement.
            Thread.currentThread().interrupt();
            throw cancelled;
        } catch (MediaSourceManager.SourceConflictException conflict) {
            // A concurrent controller owns the new state. Do not re-arm from
            // the snapshot that failed the compare-and-replace.
            throw conflict;
        } catch (IOException failure) {
            if (active && !Thread.currentThread().isInterrupted()) restoreBestEffort(before, failure);
            throw failure;
        } catch (RuntimeException failure) {
            if (active && !Thread.currentThread().isInterrupted()) restoreBestEffort(before, failure);
            throw failure;
        }

        RuntimeState after;
        try {
            restore(before, status());
            after = status();
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw cancelled;
        } catch (IOException | RuntimeException failure) {
            try {
                if (change != null) change.rollback();
                else run(Action.STOP_ALL);
                if (active) restore(before, status());
            } catch (IOException | InterruptedException | RuntimeException cleanup) {
                if (cleanup instanceof InterruptedException) Thread.currentThread().interrupt();
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        if (change != null) change.finish();
        return after;
    }

    private void restore(RuntimeState state, RuntimeState source)
            throws IOException, InterruptedException {
        RootShell.checkCancellation();
        if (!isCameraStartPaused() && state.cameraHookReady && source.visualSourceReady) {
            if (state.cameraEnabled) run(Action.ARM_CAMERA);
            if (state.photoEnabled) run(Action.ARM_PHOTO);
        }
        if (state.micEnabled && state.audioHookReady && source.audioSourceReady) run(Action.ARM_MIC);
    }

    private void restoreBestEffort(RuntimeState state, Throwable failure) {
        try {
            restore(state, state);
        } catch (IOException | InterruptedException | RuntimeException restoreFailure) {
            if (restoreFailure instanceof InterruptedException) Thread.currentThread().interrupt();
            failure.addSuppressed(restoreFailure);
        }
    }

    @FunctionalInterface
    private interface SourceMutation {
        MediaSourceManager.SourceChange apply() throws IOException, InterruptedException;
    }
}
