package com.gushu.longvc;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.VideoView;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.Log;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.AspectRatioFrameLayout;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

@OptIn(markerClass = UnstableApi.class)
final class StudioPreview {
    private static final int PREVIEW_LIMIT = 960;
    static final int LOCAL_NETWORK_REQUEST = 210;
    private static final String URI = "visual_uri";
    private static final String KIND = "visual_kind";
    private static final String SOURCE_ID = "visual_source_id";
    private final Activity activity;
    private final MediaSourceManager mediaSources;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences preferences;
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private final View[] panels;
    private RuntimeState state;
    private Uri recentUri;
    private String recentKind;
    private String recentSourceId;
    private View playingPanel;
    private View player;
    private Future<?> imageTask;
    private ExoPlayer stream;
    private PreviewRtmpSession obsSession;
    private boolean playingObs;
    private boolean renderedObs;
    private boolean waitingForPermission;
    private Runnable streamTimeout;
    private int previewError;
    private boolean busy;
    private long request;

    StudioPreview(Activity activity) {
        this.activity = activity;
        this.mediaSources = new MediaSourceManager(activity, new RootShell());
        preferences = activity.getSharedPreferences("studio_preview", Activity.MODE_PRIVATE);
        String saved = preferences.getString(URI, null);
        recentUri = saved == null ? null : Uri.parse(saved);
        recentKind = preferences.getString(KIND, "");
        recentSourceId = preferences.getString(SOURCE_ID, "");
        panels = new View[]{activity.findViewById(R.id.source_preview)};
        for (View panel : panels) {
            panel.findViewById(R.id.play_preview).setOnClickListener(view -> toggle(panel));
        }
    }

    void remember(Uri uri, RuntimeState imported) {
        if (imported.visualSourceId.isEmpty()) return;
        stop();
        Uri previous = recentUri;
        recentUri = uri;
        recentKind = imported.visualKind;
        recentSourceId = imported.visualSourceId;
        try {
            activity.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            preferences.edit().putString(URI, uri.toString()).putString(KIND, recentKind)
                    .putString(SOURCE_ID, recentSourceId).apply();
        } catch (SecurityException unavailable) {
            preferences.edit().remove(URI).remove(KIND).remove(SOURCE_ID).apply();
        }
        if (previous != null && !previous.equals(uri)) {
            try {
                activity.getContentResolver().releasePersistableUriPermission(previous, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // Some providers only grant access for the active task.
            }
        }
    }

    void render(RuntimeState current) {
        state = current;
        if (playingPanel != null && !(playingObs ? usesObs() : localAvailable())) stop();
        else renderPanels();
    }

    void setBusy(boolean busy) {
        this.busy = busy;
        renderPanels();
    }

    private boolean localAvailable() {
        return recentUri != null && state != null && state.matchesLocalVisual(recentKind, recentSourceId);
    }

    private boolean usesObs() {
        return state != null && state.controllerVerified && state.visualUsesObs() && state.obsConfigured;
    }

    private void renderPanels() {
        boolean obs = usesObs();
        boolean local = localAvailable();
        int title = obs ? R.string.preview_obs : local ? R.string.preview_source_only : R.string.preview_empty;
        int status = obs ? R.string.preview_obs_idle
                : local ? R.string.preview_source_only : R.string.preview_empty;
        for (View panel : panels) {
            TextView previewTitle = panel.findViewById(R.id.preview_title);
            TextView previewState = panel.findViewById(R.id.preview_state);
            TextView note = panel.findViewById(R.id.preview_note);
            Button button = panel.findViewById(R.id.play_preview);
            previewTitle.setText(title);
            if (panel != playingPanel) {
                previewState.setVisibility(View.VISIBLE);
                previewState.setText(status);
            }
            if (local) {
                note.setText(activity.getString(R.string.preview_local_ready,
                        activity.getString("image".equals(recentKind) ? R.string.local_image : R.string.local_video)));
            } else {
                note.setText(obs ? renderedObs ? R.string.preview_obs_live : R.string.preview_obs_note
                        : R.string.preview_local_unavailable);
            }
            if (previewError != 0) note.setText(previewError);
            button.setText(panel == playingPanel ? R.string.preview_stop : R.string.preview_play);
            button.setEnabled(panel == playingPanel || (!busy && (local || obs)));
        }
    }

    private void toggle(View panel) {
        if (playingPanel == panel) {
            stop();
            return;
        }
        if (!usesObs() && !localAvailable()) return;
        stop();
        playingPanel = panel;
        playingObs = usesObs();
        renderPanels();
        TextView status = panel.findViewById(R.id.preview_state);
        long generation = request;
        if (playingObs) {
            status.setText(R.string.preview_obs_connecting);
            startObs(panel, status, generation);
            return;
        }
        status.setText(R.string.preview_loading);
        Uri uri = recentUri;
        if ("image".equals(recentKind)) {
            imageTask = images.submit(() -> {
                try {
                    Bitmap bitmap = loadImage(activity.getContentResolver(), uri);
                    activity.runOnUiThread(() -> {
                        if (generation != request) return;
                        ImageView image = new ImageView(activity);
                        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        image.setImageBitmap(bitmap);
                        mount(panel, image);
                        status.setVisibility(View.GONE);
                    });
                } catch (IOException | RuntimeException error) {
                    activity.runOnUiThread(() -> fail(panel, generation));
                }
            });
        } else {
            VideoView video = new VideoView(activity);
            video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE);
            video.setOnPreparedListener(media -> {
                if (generation != request) return;
                media.setVolume(0, 0);
                status.setVisibility(View.GONE);
                video.start();
            });
            video.setOnErrorListener((media, what, extra) -> {
                fail(panel, generation);
                return true;
            });
            video.setOnCompletionListener(media -> {
                if (generation == request) stop();
            });
            mount(panel, video);
            try {
                video.setVideoURI(uri);
            } catch (RuntimeException error) {
                fail(panel, generation);
            }
        }
    }

    private void startObs(View panel, TextView status, long generation) {
        scheduleStreamTimeout(panel, generation);
        imageTask = images.submit(() -> {
            try {
                Uri address = mediaSources.obsPreviewAddress();
                main.post(() -> openObs(panel, status, generation, address));
            } catch (IOException | RuntimeException unavailable) {
                main.post(() -> fail(panel, generation));
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void openObs(View panel, TextView status, long generation, Uri address) {
        if (generation != request) return;
        if (Build.VERSION.SDK_INT >= 37 && activity.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK)
                != PackageManager.PERMISSION_GRANTED) {
            stop();
            waitingForPermission = true;
            previewError = R.string.preview_obs_permission_required;
            renderPanels();
            activity.requestPermissions(new String[]{Manifest.permission.ACCESS_LOCAL_NETWORK}, LOCAL_NETWORK_REQUEST);
            return;
        }
        // A relay URL can include an access token. Never print player errors or URLs.
        Log.setLogLevel(Log.LOG_LEVEL_OFF);
        AspectRatioFrameLayout display = new AspectRatioFrameLayout(activity);
        display.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        SurfaceView surface = new SurfaceView(activity);
        display.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        mount(panel, display);
        try {
            // Load the native bridge here so a packaging error never reaches the loader thread.
            obsSession = new PreviewRtmpSession();
            stream = new ExoPlayer.Builder(activity).build();
            stream.setTrackSelectionParameters(stream.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build());
            stream.setVideoSurfaceView(surface);
            stream.addListener(new Player.Listener() {
                private boolean rendered;
                private final TextView note = panel.findViewById(R.id.preview_note);

                @Override public void onVideoSizeChanged(VideoSize size) {
                    if (generation == request && size.height > 0) {
                        display.setAspectRatio(size.width * size.pixelWidthHeightRatio / size.height);
                    }
                }

                @Override public void onRenderedFirstFrame() {
                    if (generation != request) return;
                    rendered = true;
                    renderedObs = true;
                    if (streamTimeout != null) main.removeCallbacks(streamTimeout);
                    streamTimeout = null;
                    status.setVisibility(View.GONE);
                    note.setText(R.string.preview_obs_live);
                }

                @Override public void onPlaybackStateChanged(int playbackState) {
                    if (generation != request) return;
                    if (playbackState == Player.STATE_ENDED) {
                        fail(panel, generation);
                    } else if (playbackState == Player.STATE_BUFFERING && streamTimeout == null) {
                        renderedObs = false;
                        status.setText(rendered ? R.string.preview_obs_rebuffering : R.string.preview_obs_connecting);
                        status.setVisibility(View.VISIBLE);
                        if (rendered) note.setText(R.string.preview_obs_rebuffering);
                        scheduleStreamTimeout(panel, generation);
                    } else if (playbackState == Player.STATE_READY && rendered) {
                        if (streamTimeout != null) main.removeCallbacks(streamTimeout);
                        streamTimeout = null;
                        renderedObs = true;
                        status.setVisibility(View.GONE);
                        note.setText(R.string.preview_obs_live);
                    }
                }

                @Override public void onPlayerError(PlaybackException error) {
                    fail(panel, generation);
                }
            });
            stream.setMediaSource(new ProgressiveMediaSource.Factory(obsSession)
                    .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(0))
                    .createMediaSource(MediaItem.fromUri(address)));
            stream.prepare();
            stream.play();
        } catch (RuntimeException | LinkageError unavailable) {
            fail(panel, generation);
        }
    }

    private void scheduleStreamTimeout(View panel, long generation) {
        streamTimeout = () -> fail(panel, generation);
        main.postDelayed(streamTimeout, 15_000);
    }

    void onLocalNetworkPermissionResult(boolean granted) {
        if (!waitingForPermission) return;
        waitingForPermission = false;
        if (granted) toggle(panels[0]);
    }

    private void mount(View panel, View view) {
        FrameLayout frame = panel.findViewById(R.id.preview_canvas);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        frame.addView(view, 0, params);
        player = view;
    }

    private void fail(View panel, long generation) {
        if (generation != request) return;
        int message = playingObs ? R.string.preview_obs_failed : R.string.preview_failed;
        stop();
        previewError = message;
        TextView note = panel.findViewById(R.id.preview_note);
        note.setText(message);
    }

    void stop() {
        ++request;
        if (streamTimeout != null) main.removeCallbacks(streamTimeout);
        streamTimeout = null;
        if (imageTask != null) imageTask.cancel(true);
        imageTask = null;
        if (obsSession != null) obsSession.cancel();
        obsSession = null;
        if (stream != null) stream.release();
        stream = null;
        if (player instanceof VideoView video) video.stopPlayback();
        if (player != null) ((FrameLayout) player.getParent()).removeView(player);
        player = null;
        playingPanel = null;
        playingObs = false;
        renderedObs = false;
        waitingForPermission = false;
        previewError = 0;
        renderPanels();
    }

    void close() {
        stop();
        images.shutdownNow();
    }

    private static Bitmap loadImage(ContentResolver resolver, Uri uri) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri), (decoder, info, source) -> {
                int width = info.getSize().getWidth();
                int height = info.getSize().getHeight();
                float scale = Math.min(1f, (float) PREVIEW_LIMIT / Math.max(width, height));
                decoder.setTargetSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
            });
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(input, null, options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("invalid image");
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > PREVIEW_LIMIT) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        try (InputStream input = resolver.openInputStream(uri)) {
            Bitmap bitmap = BitmapFactory.decodeStream(input, null, options);
            if (bitmap == null) throw new IOException("invalid image");
            return bitmap;
        }
    }
}
