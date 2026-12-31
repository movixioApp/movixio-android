package androidx.media3.datasource;

import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * The player's web reader (Media3's own) that does not trust a connection nobody has used for a while. While a video is
 * paused or the phone sleeps, the server lets the connection go; a phone asleep never hears of it, and the next read
 * would wait for its whole timeout on a line that is dead, with the ring on the screen. So after a long rest the reader
 * goes on over a new connection from the same byte, and a read that was caught by the sleep is broken off
 * ({@link Factory#cut}). What is loaded stays: for the player it is the same stream.
 *
 * In Media3's package for {@link #openConnection}: only there is the connection to be had.
 */
@UnstableApi
public final class MxHttp extends DefaultHttpDataSource {
    /** A connection at rest for so long is not used again. */
    private static final long REST_MS = 20_000;
    /** The same for one from before the phone slept or the network changed. */
    private static final long DOUBT_MS = 2_000;
    /** After it a new request may still be given an old idle connection of the system's: it has so long to answer, for a while. */
    private static final long NEW_MS = 6_000;
    private static final long NEW_FOR_MS = 60_000;

    @UnstableApi
    public static final class Factory implements HttpDataSource.Factory {
        private final int connectMs;
        private final int readMs;
        private final RequestProperties props = new RequestProperties();
        private final Set<MxHttp> open = new CopyOnWriteArraySet<>();
        @Nullable private String agent;
        private volatile long doubtAt = -NEW_FOR_MS;

        public Factory(int connectMs, int readMs) {
            this.connectMs = connectMs;
            this.readMs = readMs;
        }

        public void setUserAgent(@Nullable String agent) {
            this.agent = agent;
        }

        @Override
        public Factory setDefaultRequestProperties(Map<String, String> p) {
            props.clearAndSet(p);
            return this;
        }

        @Override
        public MxHttp createDataSource() {
            return new MxHttp(this);
        }

        /** The phone has slept, or the network is another one: what is open now may be dead. */
        public void doubt() {
            doubtAt = SystemClock.elapsedRealtime();
        }

        /** Reads that wait on a connection in doubt are broken off: the player asks again at once. Called while it plays. */
        public void cut() {
            long now = SystemClock.elapsedRealtime();
            for (MxHttp s : open) {
                HttpURLConnection c = s.line;
                long since = s.waits;
                if (c == null || since == 0 || now - doubtAt > NEW_FOR_MS) continue;
                if (now - since < (s.openedAt <= doubtAt ? DOUBT_MS : NEW_MS)) continue;
                s.line = null;
                c.disconnect();
            }
        }
    }

    private final Factory own;
    @Nullable private volatile HttpURLConnection line;
    /** Since when a call waits for the network; 0: none does. */
    private volatile long waits;
    private volatile long openedAt;
    private long usedAt;
    @Nullable private DataSpec spec;
    private long got;

    private MxHttp(Factory f) {
        super(f.agent, f.connectMs, f.readMs, true, f.props);
        own = f;
    }

    @Override
    HttpURLConnection openConnection(URL url) throws IOException {
        HttpURLConnection c = super.openConnection(url);
        line = c;
        return c;
    }

    @Override
    public long open(DataSpec s) throws HttpDataSourceException {
        spec = s;
        got = 0;
        return begin(s);
    }

    private long begin(DataSpec s) throws HttpDataSourceException {
        openedAt = waits = SystemClock.elapsedRealtime();
        own.open.add(this);
        try {
            return super.open(s);
        } finally {
            waits = 0;
            usedAt = SystemClock.elapsedRealtime();
        }
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws HttpDataSourceException {
        long now = SystemClock.elapsedRealtime();
        DataSpec s = spec;
        if (length > 0 && s != null && now - usedAt > (openedAt <= own.doubtAt ? DOUBT_MS : REST_MS) && ranges()) {
            DataSpec rest = s.subrange(got);
            if (rest.length != 0) {
                super.close();
                begin(rest);
            }
        }
        waits = SystemClock.elapsedRealtime();
        try {
            int n = super.read(buffer, offset, length);
            if (n != C.RESULT_END_OF_INPUT) got += n;
            return n;
        } finally {
            waits = 0;
            usedAt = SystemClock.elapsedRealtime();
        }
    }

    @Override
    public void close() throws HttpDataSourceException {
        own.open.remove(this);
        spec = null;
        try {
            super.close();
        } finally {
            line = null;
        }
    }

    /** The server gives a file from any byte; one that doesn't would send it all again. */
    private boolean ranges() {
        if (getResponseCode() == 206) return true;
        List<String> h = null;
        for (Map.Entry<String, List<String>> e : getResponseHeaders().entrySet()) {
            if (e.getKey() == null) continue;
            if (e.getKey().equalsIgnoreCase("Content-Encoding")) return false;
            if (e.getKey().equalsIgnoreCase("Accept-Ranges")) h = e.getValue();
        }
        return h != null && h.toString().contains("bytes");
    }
}
