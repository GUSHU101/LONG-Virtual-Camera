package com.gushu.longvc;

import android.net.Uri;
import android.os.ParcelFileDescriptor;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** Owns the TCP connection for one on-demand Media3 preview. */
@OptIn(markerClass = UnstableApi.class)
final class PreviewRtmpSession implements DataSource.Factory {
    private static final int CONNECT_TIMEOUT_MS = 3500;

    static {
        System.loadLibrary("rtmp-jni");
    }

    private Socket active;
    private boolean cancelled;

    @Override public DataSource createDataSource() {
        return new Source();
    }

    void cancel() {
        Socket socket;
        synchronized (this) {
            cancelled = true;
            socket = active;
        }
        disconnect(socket);
    }

    private static void disconnect(Socket socket) {
        if (socket == null) return;
        // Native code is reading from a duplicate descriptor. Closing just
        // the Java descriptor would leave its copy connected.
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        try { socket.close(); } catch (IOException ignored) {}
    }

    private final class Source extends BaseDataSource {
        private Uri uri;
        private Socket socket;
        private long connection;
        private boolean opened;

        Source() {
            super(true);
        }

        @Override public long open(DataSpec spec) throws IOException {
            transferInitializing(spec);
            if (spec.position != 0 || !MediaSourceManager.validObsUrl(spec.uri.toString())) {
                throw new IOException("Invalid live preview request");
            }
            try {
                synchronized (PreviewRtmpSession.this) {
                    if (cancelled || active != null) throw new IOException("Preview session unavailable");
                    socket = new Socket();
                    active = socket;
                }
                int port = spec.uri.getPort();
                socket.connect(new InetSocketAddress(spec.uri.getHost(), port < 0 ? 1935 : port), CONNECT_TIMEOUT_MS);
                socket.setTcpNoDelay(true);
                try (ParcelFileDescriptor descriptor = ParcelFileDescriptor.fromSocket(socket)) {
                    connection = openNative(spec.uri.toString(), descriptor.getFd());
                }
                if (connection == 0) throw new IOException("RTMP playback handshake failed");
                uri = spec.uri;
                opened = true;
                transferStarted(spec);
                return C.LENGTH_UNSET;
            } catch (IOException | RuntimeException failure) {
                close();
                // Do not surface a relay hostname or a URL containing credentials.
                throw new IOException("Unable to open the OBS preview stream");
            }
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int count = readNative(connection, buffer, offset, length);
            if (count <= 0) return C.RESULT_END_OF_INPUT;
            bytesTransferred(count);
            return count;
        }

        @Override public Uri getUri() {
            return uri;
        }

        @Override public void close() {
            // Only the loader thread owns and frees the native context.
            // Cancellation on the UI thread shuts down TCP to wake the loader.
            disconnect(socket);
            if (connection != 0) closeNative(connection);
            connection = 0;
            synchronized (PreviewRtmpSession.this) {
                if (active == socket) active = null;
            }
            socket = null;
            uri = null;
            if (opened) {
                opened = false;
                transferEnded();
            }
        }
    }

    private static native long openNative(String uri, int descriptor);
    private static native int readNative(long connection, byte[] data, int offset, int length);
    private static native void closeNative(long connection);
}
