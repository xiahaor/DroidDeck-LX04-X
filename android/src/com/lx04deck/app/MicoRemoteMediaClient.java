package com.lx04deck.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.MediaMetadata;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only client for Xiaomi MicoLauncher's IMicoRemoteService
 * (getMediaMetadata = tx 4, getPlaybackState = tx 5).
 *
 * Intentionally avoids registerSystemUIMediaPlayerCallback so we never steal
 * SystemUI's single callback slot; lightweight polling works across MicoLauncher
 * restarts and exposes the built-in QQ Music song title, artist, duration, and cover.
 */
final class MicoRemoteMediaClient {
    private static final String TAG = "DroidDeckMicoMeta";
    private static final String PKG = "com.xiaomi.micolauncher";
    private static final String CLS = "com.xiaomi.micolauncher.common.services.MicoRemoteService";
    private static final String ACTION = "com.xiaomi.micolauncher.IMicoRemoteService";
    private static final String DESCRIPTOR = "com.xiaomi.micolauncher.IMicoRemoteService";
    private static final int TX_GET_MEDIA_METADATA = 4;
    private static final int TX_GET_PLAYBACK_STATE = 5;
    private static final String HELPER_HOST = "127.0.0.1";
    private static final int HELPER_PORT = 18199;
    private static final int MAX_COVER_PX = 256;
    private static final int MAX_COVER_BYTES = 4 * 1024 * 1024;
    private static final long MAX_DISK_CACHE_BYTES = 5L * 1024L * 1024L;
    private static final long INCOMPLETE_RETRY_COOLDOWN_MS = 30L * 60L * 1000L;
    private static final int CACHE_SCHEMA_VERSION = 11;
    private static final Pattern LRC_TIME_PAT = Pattern.compile("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?\\]");
    private static final Pattern PART_NUM_PAT = Pattern.compile("(?:\\bpart|\\bpt|\\bvol|第)[\\s.\\-_]*([0-9]+|[ivx]+)(?![a-z0-9])");

    static final class LyricLine {
        final long timeMs;
        final String text;
        final String trans;

        LyricLine(long timeMs, String text) {
            this(timeMs, text, "");
        }

        LyricLine(long timeMs, String text, String trans) {
            this.timeMs = timeMs;
            this.text = text;
            this.trans = trans != null ? trans : "";
        }
    }

    static final class LyricSlice {
        final String prev;
        final String cur;
        final String next;
        final String next2;

        LyricSlice(String prev, String cur, String next, String next2) {
            this.prev = prev;
            this.cur = cur;
            this.next = next;
            this.next2 = next2;
        }
    }

    interface Listener {
        void onLocalMediaUpdated();
    }

    static final class Snapshot {
        final String title;
        final String artist;
        final String album;
        final long durationMs;
        final int playbackState;
        final String coverId;
        final String coverColor;
        final Bitmap coverBitmap;
        final List<LyricLine> lyrics;

        Snapshot(String title, String artist, String album, long durationMs,
                 int playbackState, String coverId, String coverColor, Bitmap coverBitmap,
                 List<LyricLine> lyrics) {
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.durationMs = durationMs;
            this.playbackState = playbackState;
            this.coverId = coverId;
            this.coverColor = coverColor;
            this.coverBitmap = coverBitmap;
            this.lyrics = lyrics != null ? lyrics : Collections.emptyList();
        }

        boolean hasLyrics() {
            return lyrics != null && !lyrics.isEmpty();
        }

        long nextLineDelayMs(long posMs) {
            if (!hasLyrics()) return -1L;
            for (int i = 0; i < lyrics.size(); i++) {
                long t = lyrics.get(i).timeMs;
                if (t > posMs) return t - posMs;
            }
            return -1L;
        }

        LyricSlice sliceAt(long posMs) {
            if (!hasLyrics()) return new LyricSlice("", "", "", "");
            int idx = -1;
            for (int i = 0; i < lyrics.size(); i++) {
                if (lyrics.get(i).timeMs <= posMs) idx = i;
                else break;
            }
            if (idx < 0) {
                LyricLine first = lyrics.get(0);
                String n1 = !first.trans.isEmpty() ? first.trans : (lyrics.size() > 1 ? lyrics.get(1).text : "");
                String n2 = !first.trans.isEmpty()
                        ? (lyrics.size() > 1 ? lyrics.get(1).text : "")
                        : (lyrics.size() > 2 ? lyrics.get(2).text : "");
                return new LyricSlice("", first.text, n1, n2);
            }
            LyricLine cur = lyrics.get(idx);
            boolean hasTrans = !cur.trans.isEmpty() && !cur.trans.equals(cur.text);
            String n1 = hasTrans ? cur.trans : (idx + 1 < lyrics.size() ? lyrics.get(idx + 1).text : "");
            String n2 = hasTrans
                    ? (idx + 1 < lyrics.size() ? lyrics.get(idx + 1).text : "")
                    : (idx + 2 < lyrics.size() ? lyrics.get(idx + 2).text : "");
            return new LyricSlice(
                    idx > 0 ? lyrics.get(idx - 1).text : "",
                    cur.text,
                    n1,
                    n2
            );
        }
    }

    private final Context appCtx;
    private final Handler mainUi;
    private final Listener listener;
    private HandlerThread workerThread;
    private Handler worker;
    private ExecutorService fetchPool;
    private ExecutorService audioPosPool;
    private volatile boolean audioPosInFlight = false;
    private final AtomicLong lookupGen = new AtomicLong(0L);
    private volatile boolean started = false;
    private volatile boolean bound = false;
    private volatile IBinder remote;

    private volatile Snapshot latest = null;
    private String lastLogKey = "";
    private String cachedCoverUri = "";
    private Bitmap cachedUriBitmap = null;
    private String cachedUriColor = "#1D4ED8";
    private String cachedInlineKey = "";
    private Bitmap cachedInlineBitmap = null;
    private String cachedInlineColor = "#1D4ED8";
    private String cachedLookupKey = "";
    private String cachedLookupCoverId = "";
    private Bitmap cachedLookupBitmap = null;
    private String cachedLookupColor = "#1D4ED8";
    private long cachedLookupDurMs = 0L;
    private List<LyricLine> cachedLookupLyrics = Collections.emptyList();
    private String posTrackKey = "";
    private long accumulatedPosMs = 0L;
    private long playingSinceElapsedMs = 0L;
    private boolean posIsPlaying = false;
    private long lastAudioPosSyncElapsedMs = 0L;
    private long lastBindAttemptMs = 0L;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            remote = service;
            Log.i(TAG, "connected to MicoRemoteService");
            if (worker != null) {
                worker.removeCallbacks(pollTask);
                worker.post(pollTask);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            remote = null;
            latest = null;
            lastLogKey = "";
            posTrackKey = "";
            accumulatedPosMs = 0L;
            playingSinceElapsedMs = 0L;
            posIsPlaying = false;
            Log.w(TAG, "MicoRemoteService disconnected, cleared stale snapshot and will rebind");
            notifyUi();
            scheduleRebind();
        }
    };

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            if (!started) return;
            try {
                if (remote == null) {
                    maybeBind();
                } else {
                    pollOnce();
                }
            } catch (Throwable t) {
                Log.w(TAG, "poll error: " + t.getMessage());
            }
            if (started && worker != null) {
                long delay = (remote == null) ? 2500L : 700L;
                worker.postDelayed(this, delay);
            }
        }
    };

    private final Runnable burstPollTask = new Runnable() {
        @Override
        public void run() {
            if (!started || remote == null) return;
            try {
                pollOnce();
            } catch (Throwable t) {
                Log.w(TAG, "burst poll error: " + t.getMessage());
            }
        }
    };

    /** Trigger a quick burst of polls right after user taps next/prev/play_pause. */
    void nudgePollSoon() {
        Handler w = worker;
        if (!started || w == null) return;
        w.removeCallbacks(burstPollTask);
        w.postDelayed(burstPollTask, 120L);
        w.postDelayed(burstPollTask, 350L);
        w.postDelayed(burstPollTask, 650L);
    }

    MicoRemoteMediaClient(Context ctx, Handler mainUi, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.mainUi = mainUi;
        this.listener = listener;
    }

    Snapshot getLatest() {
        return latest;
    }

    synchronized long getEstimatedPositionMs() {
        long pos = accumulatedPosMs;
        if (posIsPlaying && playingSinceElapsedMs > 0L) {
            pos += Math.max(0L, SystemClock.elapsedRealtime() - playingSinceElapsedMs);
        }
        Snapshot s = latest;
        if (s != null && s.durationMs > 0L && pos > s.durationMs) {
            pos = s.durationMs;
        }
        return pos;
    }

    private synchronized void updatePositionClock(String trackKey, boolean playingNow) {
        long now = SystemClock.elapsedRealtime();
        boolean trackChanged = !trackKey.equals(posTrackKey);
        if (trackChanged) {
            posTrackKey = trackKey;
            accumulatedPosMs = 0L;
            posIsPlaying = playingNow;
            playingSinceElapsedMs = playingNow ? now : 0L;
            lastAudioPosSyncElapsedMs = 0L;
            return;
        }
        if (playingNow && !posIsPlaying) {
            posIsPlaying = true;
            playingSinceElapsedMs = now;
            lastAudioPosSyncElapsedMs = 0L;
        } else if (!playingNow && posIsPlaying) {
            if (playingSinceElapsedMs > 0L) {
                accumulatedPosMs += Math.max(0L, now - playingSinceElapsedMs);
            }
            posIsPlaying = false;
            playingSinceElapsedMs = 0L;
        }
    }

    private void maybeSyncAudioFlingerPosition(long durationMs, boolean playingNow, boolean force) {
        long now = SystemClock.elapsedRealtime();
        if (!force && lastAudioPosSyncElapsedMs > 0L && now - lastAudioPosSyncElapsedMs < 3500L) {
            return;
        }
        if (audioPosInFlight) return;
        ExecutorService exec = audioPosPool;
        if (exec == null || exec.isShutdown()) return;
        audioPosInFlight = true;
        final String trackKeyAtStart = posTrackKey;
        exec.execute(() -> {
            try {
                long t0 = SystemClock.elapsedRealtime();
                long hwPosMs = queryAudioFlingerPosMs();
                long t1 = SystemClock.elapsedRealtime();
                if (!trackKeyAtStart.equals(posTrackKey)) return;
                if (hwPosMs < 0L) {
                    lastAudioPosSyncElapsedMs = t1 - 2500L;
                    return;
                }
                lastAudioPosSyncElapsedMs = t1;
                long halfRtt = Math.max(0L, Math.min(150L, (t1 - t0) / 2L));
                if (playingNow) hwPosMs += halfRtt;
                if (durationMs > 45000L && hwPosMs > durationMs + 5000L) return;
                if (durationMs > 45000L && hwPosMs > durationMs) hwPosMs = durationMs;
                long est = getEstimatedPositionMs();
                synchronized (MicoRemoteMediaClient.this) {
                    if (!trackKeyAtStart.equals(posTrackKey)) return;
                    accumulatedPosMs = hwPosMs;
                    posIsPlaying = playingNow;
                    playingSinceElapsedMs = playingNow ? t1 : 0L;
                }
                if (force || Math.abs(hwPosMs - est) >= 600L) {
                    Log.i(TAG, "audiopos synced hwPosMs=" + hwPosMs + " (was est=" + est + " rtt=" + (t1 - t0) + "ms)");
                    notifyUi();
                }
            } finally {
                audioPosInFlight = false;
            }
        });
    }

    private static Socket connectHelperWithRetry(int connectTimeoutMs, int soTimeoutMs) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            Socket sock = new Socket();
            try {
                sock.connect(new InetSocketAddress(HELPER_HOST, HELPER_PORT), connectTimeoutMs);
                sock.setSoTimeout(soTimeoutMs);
                return sock;
            } catch (Exception e) {
                try { sock.close(); } catch (Exception ignored) {}
                if (attempt == 2) throw e;
                // toybox nc -l has a brief ~5-30ms rebind window between sequential requests.
                try { Thread.sleep(60L + attempt * 60L); } catch (InterruptedException ie) { throw e; }
            }
        }
        throw new java.io.IOException("helper connect failed");
    }

    private static long queryAudioFlingerPosMs() {
        Socket sock = null;
        try {
            sock = connectHelperWithRetry(350, 900);
            OutputStream out = sock.getOutputStream();
            out.write("__shell__|audiopos\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String trackLine = null;
            String line;
            while ((line = br.readLine()) != null) {
                if ("__END__".equals(line)) break;
                if (trackLine == null && !line.trim().isEmpty()) trackLine = line.trim();
            }
            if (trackLine == null) return -1L;
            String[] cols = trackLine.split("\\s+");
            int off = (cols.length > 0 && "T".equals(cols[0])) ? 1 : 0;
            if (cols.length <= 13 + off) return -1L;
            String active = cols[1 + off];
            if (!"yes".equals(active) && !"no".equals(active)) return -1L;
            if (!"3".equals(cols[9 + off])) return -1L;
            long srate = Long.parseLong(cols[8 + off]);
            long serverFrames = Long.parseLong(cols[13 + off], 16);
            if (srate < 8000L || serverFrames < 0L) return -1L;
            return (serverFrames * 1000L) / srate;
        } catch (Exception ignored) {
            return -1L;
        } finally {
            if (sock != null) try { sock.close(); } catch (Exception ignored) {}
        }
    }

    void start() {
        if (started) return;
        started = true;
        workerThread = new HandlerThread("DDMicoRemoteMedia");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        fetchPool = Executors.newFixedThreadPool(4);
        audioPosPool = Executors.newSingleThreadExecutor();
        worker.post(this::purgeOutdatedCacheEntries);
        worker.post(pollTask);
    }

    void stop() {
        started = false;
        lookupGen.incrementAndGet();
        remote = null;
        if (fetchPool != null) {
            fetchPool.shutdownNow();
            fetchPool = null;
        }
        if (audioPosPool != null) {
            audioPosPool.shutdownNow();
            audioPosPool = null;
        }
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            worker = null;
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
        if (bound) {
            bound = false;
            try {
                appCtx.unbindService(conn);
            } catch (Exception ignored) {
            }
        }
    }

    private void scheduleRebind() {
        if (!started || worker == null) return;
        worker.removeCallbacks(pollTask);
        worker.postDelayed(pollTask, 2000L);
    }

    private void maybeBind() {
        long now = System.currentTimeMillis();
        if (now - lastBindAttemptMs < 2000L) return;
        lastBindAttemptMs = now;
        if (bound) {
            try {
                appCtx.unbindService(conn);
            } catch (Exception ignored) {
            }
            bound = false;
        }
        try {
            Intent intent = new Intent(ACTION);
            intent.setComponent(new ComponentName(PKG, CLS));
            bound = appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE);
            if (!bound) {
                Log.w(TAG, "bindService returned false for MicoRemoteService");
            }
        } catch (Exception e) {
            Log.w(TAG, "bindService failed: " + e.getMessage());
        }
    }

    private void pollOnce() {
        IBinder b = remote;
        if (b == null) return;
        int pbState = queryPlaybackState(b);
        MediaMetadata md = queryMediaMetadata(b);
        if (md == null) {
            updatePositionClock(posTrackKey, pbState == 3);
            if (pbState == 0 || pbState == 1 || pbState == 7) {
                if (latest != null) {
                    latest = null;
                    posTrackKey = "";
                    accumulatedPosMs = 0L;
                    playingSinceElapsedMs = 0L;
                    posIsPlaying = false;
                    notifyUi();
                }
            } else if (latest != null && latest.playbackState != pbState) {
                latest = new Snapshot(latest.title, latest.artist, latest.album,
                        latest.durationMs, pbState, latest.coverId, latest.coverColor,
                        latest.coverBitmap, latest.lyrics);
                notifyUi();
            }
            if (!"null".equals(lastLogKey)) {
                lastLogKey = "null";
                Log.i(TAG, "getMediaMetadata()=null pbState=" + pbState);
            }
            return;
        }

        String title = firstNonEmpty(
                safeStr(md, MediaMetadata.METADATA_KEY_TITLE),
                safeStr(md, MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
        String artist = firstNonEmpty(
                safeStr(md, MediaMetadata.METADATA_KEY_ARTIST),
                safeStr(md, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                safeStr(md, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE));
        String album = firstNonEmpty(
                safeStr(md, MediaMetadata.METADATA_KEY_ALBUM),
                safeStr(md, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION));
        long durMs = 0L;
        try {
            durMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        } catch (Exception ignored) {
        }
        String coverUri = firstNonEmpty(
                safeStr(md, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
                safeStr(md, MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
                safeStr(md, MediaMetadata.METADATA_KEY_ART_URI));
        Bitmap inlineBmp = firstNonNullBmp(md);

        String coverId = "";
        String coverColor = "#1D4ED8";
        Bitmap finalBmp = null;

        String trackKey = title + "|" + artist + "|" + album;
        boolean forcePosSync = !trackKey.equals(posTrackKey) || (pbState == 3 && !posIsPlaying);
        updatePositionClock(trackKey, pbState == 3);
        List<LyricLine> lyrics = Collections.emptyList();

        if (inlineBmp != null && !inlineBmp.isRecycled()) {
            String inlineKey = "mico_bmp:" + title + "|" + artist + "|" + inlineBmp.getWidth() + "x" + inlineBmp.getHeight();
            if (!inlineKey.equals(cachedInlineKey) || cachedInlineBitmap == null || cachedInlineBitmap.isRecycled()) {
                Bitmap scaled = scaleDown(inlineBmp, MAX_COVER_PX);
                cachedInlineBitmap = scaled;
                cachedInlineColor = extractAccentHex(scaled, "#1D4ED8");
                cachedInlineKey = inlineKey;
            }
            finalBmp = cachedInlineBitmap;
            coverColor = cachedInlineColor;
            coverId = cachedInlineKey;
        } else if (!coverUri.isEmpty()) {
            if (!coverUri.equals(cachedCoverUri) || cachedUriBitmap == null || cachedUriBitmap.isRecycled()) {
                cachedCoverUri = coverUri;
                cachedUriBitmap = null;
                cachedUriColor = "#1D4ED8";
                if (coverUri.startsWith("http://") || coverUri.startsWith("https://")) {
                    Bitmap fetched = fetchCoverBitmap(coverUri);
                    if (fetched != null) {
                        cachedUriBitmap = fetched;
                        cachedUriColor = extractAccentHex(fetched, "#1D4ED8");
                    }
                }
            }
            if (cachedUriBitmap != null && !cachedUriBitmap.isRecycled()) {
                finalBmp = cachedUriBitmap;
                coverColor = cachedUriColor;
                coverId = "mico_uri:" + coverUri;
            }
        } else if (!title.isEmpty()) {
            String lookupKey = title + "|" + artist + "|" + album;
            if (!lookupKey.equals(cachedLookupKey)) {
                cachedLookupKey = lookupKey;
                cachedLookupCoverId = "";
                cachedLookupBitmap = null;
                cachedLookupColor = "#1D4ED8";
                cachedLookupDurMs = 0L;
                cachedLookupLyrics = Collections.emptyList();
                // 1) Check local disk cache first (<10ms, works offline for previously played songs)
                DiskCacheEntry disk = loadDiskCache(lookupKey);
                boolean needNetwork = (disk == null);
                if (disk != null) {
                    cachedLookupDurMs = disk.durationMs;
                    cachedLookupLyrics = disk.lyrics;
                    if (disk.coverBitmap != null) {
                        cachedLookupBitmap = disk.coverBitmap;
                        cachedLookupColor = extractAccentHex(disk.coverBitmap, "#1D4ED8");
                        cachedLookupCoverId = "mico_cache:" + lookupKey;
                    }
                    boolean incomplete = (disk.coverBitmap == null || disk.lyrics.isEmpty());
                    long nowMs = System.currentTimeMillis();
                    if (incomplete && nowMs - disk.lastTryMs >= INCOMPLETE_RETRY_COOLDOWN_MS) {
                        needNetwork = true;
                    }
                    Log.i(TAG, "disk cache hit durMs=" + disk.durationMs
                            + " hasCover=" + (disk.coverBitmap != null)
                            + " lyricLines=" + disk.lyrics.size()
                            + (needNetwork ? " (retrying incomplete)" : ""));
                }
                if (needNetwork) {
                    long gen = lookupGen.incrementAndGet();
                    startAsyncLookup(gen, lookupKey, title, artist, album,
                            cachedLookupDurMs, cachedLookupLyrics, cachedLookupBitmap);
                } else {
                    lookupGen.incrementAndGet();
                }
            }
            if (durMs <= 0 && cachedLookupDurMs > 0) {
                durMs = cachedLookupDurMs;
            }
            if (!cachedLookupLyrics.isEmpty()) {
                lyrics = cachedLookupLyrics;
            }
            if (cachedLookupBitmap != null && !cachedLookupBitmap.isRecycled()) {
                finalBmp = cachedLookupBitmap;
                coverColor = cachedLookupColor;
                coverId = cachedLookupCoverId;
            }
        }

        String logKey = title + "|" + artist + "|" + durMs + "|" + coverId + "|" + pbState + "|" + lyrics.size();
        boolean changed = !logKey.equals(lastLogKey);
        if (changed) {
            lastLogKey = logKey;
            Log.i(TAG, "meta title=" + title + " artist=" + artist + " album=" + album
                    + " dur=" + durMs + " pb=" + pbState + " hasCover=" + (finalBmp != null)
                    + " lyricLines=" + lyrics.size());
        }

        Snapshot prev = latest;
        boolean snapChanged = changed || (prev == null && !title.isEmpty())
                || (prev != null && !coverId.equals(prev.coverId));
        latest = new Snapshot(title, artist, album, durMs, pbState, coverId, coverColor, finalBmp, lyrics);
        if (snapChanged) {
            notifyUi();
        }
        if (!title.isEmpty() && (pbState == 3 || forcePosSync)) {
            maybeSyncAudioFlingerPosition(durMs, pbState == 3, forcePosSync);
        }
    }

    private int queryPlaybackState(IBinder b) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            b.transact(TX_GET_PLAYBACK_STATE, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Exception e) {
            Log.w(TAG, "getPlaybackState failed: " + e.getMessage());
            remote = null;
            return 0;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private MediaMetadata queryMediaMetadata(IBinder b) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            b.transact(TX_GET_MEDIA_METADATA, data, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) {
                return MediaMetadata.CREATOR.createFromParcel(reply);
            }
            return null;
        } catch (Exception e) {
            Log.w(TAG, "getMediaMetadata failed: " + e.getMessage());
            remote = null;
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private void notifyUi() {
        if (mainUi != null && listener != null) {
            mainUi.post(listener::onLocalMediaUpdated);
        }
    }

    private static boolean hasVariantTag(String s, String tagRegex) {
        if (s == null || s.isEmpty()) return false;
        return Pattern.compile(tagRegex, Pattern.CASE_INSENSITIVE).matcher(s).find();
    }

    private static int scoreQqCandidate(JSONObject item, String wantTitle, String wantArtist, String wantAlbum) {
        String candTitle = item.optString("songname", "");
        String candAlbum = item.optString("albumname", "");
        String wantExact = wantTitle.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
        String candExact = candTitle.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
        String wantBase = normalizeTitleBase(wantTitle);
        String candBase = normalizeTitleBase(candTitle);
        String wantPart = extractPartToken(wantTitle);
        String candPart = extractPartToken(candTitle);

        int score = 0;
        if (!wantExact.isEmpty() && candExact.equals(wantExact)) {
            score += 140;
        } else if (!wantBase.isEmpty() && candBase.equals(wantBase)) {
            score += 90;
        } else if (!wantBase.isEmpty() && (candBase.contains(wantBase) || wantBase.contains(candBase))) {
            score += 30;
        } else {
            score -= 50;
        }

        // Part/sequel numbers must agree
        if (!wantPart.isEmpty() || !candPart.isEmpty()) {
            score += wantPart.equals(candPart) ? 60 : -180;
        }

        // Heavily penalize unrequested variants (Remix, Instrumental, Live, DJ, Cover, Acoustic, Slowed/降调)
        String[] variantTags = {
                "\\bremix\\b",
                "\\binstrumental\\b|纯音乐|伴奏|karaoke|消音",
                "\\blive\\b|现场",
                "\\bdj\\b",
                "\\bcover\\b|翻唱",
                "\\bacoustic\\b",
                "\\bdemo\\b",
                "\\bspeed\\s*up\\b|\\bsped\\s*up\\b|\\bslowed\\b|\\bnightcore\\b|降调|升调|0\\.\\d+x|1\\.\\d+x"
        };
        for (String tag : variantTags) {
            boolean wantHas = hasVariantTag(wantTitle, tag);
            boolean candHas = hasVariantTag(candTitle, tag);
            if (candHas && !wantHas) score -= 150;
            else if (wantHas && !candHas) score -= 120;
        }

        // Avoid 30s preview/snippet entries masquerading as full tracks
        long candDurSec = item.optLong("interval", 0L);
        if (candDurSec > 0L && candDurSec <= 45L) {
            score -= 120;
        }
        if (candAlbum == null || candAlbum.isEmpty()) {
            score -= 15;
        }

        // Album match (strong signal since XiaoAi plays from the exact QQ Music album)
        if (wantAlbum != null && !wantAlbum.isEmpty() && !candAlbum.isEmpty()) {
            String waExact = wantAlbum.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
            String caExact = candAlbum.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
            String waBase = normalizeTitleBase(wantAlbum);
            String caBase = normalizeTitleBase(candAlbum);
            if (!waExact.isEmpty() && caExact.equals(waExact)) {
                score += 80;
            } else if (!waBase.isEmpty() && caBase.equals(waBase)) {
                score += 45;
            } else if (!waBase.isEmpty() && (caBase.contains(waBase) || waBase.contains(caBase))) {
                score += 20;
            }
        }

        // Singer match
        if (wantArtist != null && !wantArtist.isEmpty()) {
            JSONArray singers = item.optJSONArray("singer");
            String waNorm = wantArtist.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
            if (singers != null && singers.length() > 0) {
                StringBuilder allSingers = new StringBuilder();
                boolean anyHit = false;
                for (int i = 0; i < singers.length(); i++) {
                    JSONObject sObj = singers.optJSONObject(i);
                    if (sObj == null) continue;
                    String sn = sObj.optString("name", "")
                            .toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                    if (!sn.isEmpty()) {
                        allSingers.append(sn);
                        if (waNorm.contains(sn) || sn.contains(waNorm)) anyHit = true;
                    }
                }
                if (allSingers.toString().equals(waNorm)) {
                    score += 50;
                } else if (anyHit) {
                    score += 25;
                    if (singers.length() > 1 && !wantArtist.contains(";") && !wantArtist.contains("/") && !wantArtist.contains(",")) {
                        score -= 25;
                    }
                } else {
                    score -= 40;
                }
            }
        }
        return score;
    }

    private static final class MicoAudioInfo {
        final String name;
        final String artistName;
        final String albumName;
        final String cover;
        final String cpId;
        final String cpName;
        final long durationMs;

        MicoAudioInfo(String name, String artistName, String albumName,
                      String cover, String cpId, String cpName, long durationMs) {
            this.name = name != null ? name : "";
            this.artistName = artistName != null ? artistName : "";
            this.albumName = albumName != null ? albumName : "";
            this.cover = cover != null ? cover : "";
            this.cpId = cpId != null ? cpId : "";
            this.cpName = cpName != null ? cpName : "";
            this.durationMs = durationMs;
        }
    }

    private static int readU16BE(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    private static long readI64BE(byte[] b, int p) {
        long v = 0L;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[p + i] & 0xffL);
        return v;
    }

    /** Minimal dynamic Java Serializable parser for MicoLauncher's Music$AudioInfo. */
    private static MicoAudioInfo parseMicoAudioInfo(byte[] b) {
        try {
            if (b == null || b.length < 32) return null;
            if ((b[0] & 0xff) != 0xac || (b[1] & 0xff) != 0xed || b[2] != 0 || b[3] != 5) return null;
            int p = 4;
            if ((b[p++] & 0xff) != 0x73) return null; // TC_OBJECT
            if ((b[p++] & 0xff) != 0x72) return null; // TC_CLASSDESC
            int clen = readU16BE(b, p); p += 2;
            String cname = new String(b, p, clen, StandardCharsets.UTF_8); p += clen;
            if (!cname.contains("AudioInfo")) return null;
            p += 8 + 1; // serialVersionUID + flags
            int nfields = readU16BE(b, p); p += 2;
            char[] tcs = new char[nfields];
            String[] fnames = new String[nfields];
            for (int i = 0; i < nfields; i++) {
                char tc = (char) (b[p++] & 0xff);
                int flen = readU16BE(b, p); p += 2;
                String fn = new String(b, p, flen, StandardCharsets.UTF_8); p += flen;
                if (tc == 'L' || tc == '[') {
                    int tag = b[p++] & 0xff;
                    if (tag == 0x74) {
                        int slen = readU16BE(b, p); p += 2 + slen;
                    } else if (tag == 0x71) {
                        p += 4;
                    }
                }
                tcs[i] = tc;
                fnames[i] = fn;
            }
            if ((b[p++] & 0xff) != 0x78) return null; // TC_ENDBLOCKDATA
            int supTag = b[p++] & 0xff;
            if (supTag != 0x70) return null; // TC_NULL (no superclass)

            long durSec = 0L;
            for (int i = 0; i < nfields; i++) {
                char tc = tcs[i];
                String fn = fnames[i];
                if (tc == 'I' || tc == 'F') {
                    if ("duration".equals(fn)) {
                        durSec = ((b[p] & 0xffL) << 24) | ((b[p + 1] & 0xffL) << 16)
                                | ((b[p + 2] & 0xffL) << 8) | (b[p + 3] & 0xffL);
                    }
                    p += 4;
                } else if (tc == 'J' || tc == 'D') {
                    if ("duration".equals(fn)) durSec = readI64BE(b, p);
                    p += 8;
                } else if (tc == 'S' || tc == 'C') {
                    p += 2;
                } else if (tc == 'Z' || tc == 'B') {
                    p += 1;
                }
            }
            String name = "", artist = "", album = "", cover = "", cpId = "", cpName = "";
            for (int i = 0; i < nfields; i++) {
                char tc = tcs[i];
                if (tc != 'L' && tc != '[') continue;
                int tag = b[p++] & 0xff;
                String val = "";
                if (tag == 0x74) {
                    int slen = readU16BE(b, p); p += 2;
                    val = new String(b, p, slen, StandardCharsets.UTF_8); p += slen;
                } else if (tag == 0x71) {
                    p += 4;
                } else if (tag != 0x70) {
                    break;
                }
                String fn = fnames[i];
                if ("name".equals(fn)) name = val;
                else if ("artistName".equals(fn)) artist = val;
                else if ("albumName".equals(fn)) album = val;
                else if ("cover".equals(fn)) cover = val;
                else if ("cpID".equals(fn)) cpId = val;
                else if ("cpName".equals(fn)) cpName = val;
            }
            long durMs = durSec > 0L ? (durSec < 10000L ? durSec * 1000L : durSec) : 0L;
            if (name.isEmpty() && cpId.isEmpty() && cover.isEmpty()) return null;
            return new MicoAudioInfo(name, artist, album, cover, cpId, cpName, durMs);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static MicoAudioInfo queryMicoAudioInfo(String title, String artist, String album) {
        if (title == null || title.isEmpty()) return null;
        // Strip parenthetical suffix so full-width/half-width brackets don't miss in grep -F
        String needle = title.replaceAll("[(\\[（【].*$", "").trim();
        if (needle.isEmpty()) needle = title.trim();
        if (needle.length() > 40) needle = needle.substring(0, 40);
        String b64Needle = Base64.encodeToString(needle.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        Socket sock = null;
        try {
            sock = connectHelperWithRetry(350, 1800);
            OutputStream out = sock.getOutputStream();
            out.write(("__shell__|micoinfo|" + b64Needle + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            List<MicoAudioInfo> cands = new ArrayList<>();
            StringBuilder curB64 = null;
            String line;
            while ((line = br.readLine()) != null) {
                if ("__END__".equals(line)) break;
                if ("__FILE__".equals(line)) {
                    if (curB64 != null && curB64.length() > 0) {
                        MicoAudioInfo parsed = parseMicoAudioInfo(Base64.decode(curB64.toString(), Base64.DEFAULT));
                        if (parsed != null) cands.add(parsed);
                    }
                    curB64 = new StringBuilder();
                } else if (curB64 != null) {
                    curB64.append(line.trim());
                }
            }
            if (curB64 != null && curB64.length() > 0) {
                MicoAudioInfo parsed = parseMicoAudioInfo(Base64.decode(curB64.toString(), Base64.DEFAULT));
                if (parsed != null) cands.add(parsed);
            }
            if (cands.isEmpty()) return null;

            String wantN = title.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
            String wantA = artist != null ? artist.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "") : "";
            String wantAl = album != null ? album.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "") : "";
            MicoAudioInfo best = null;
            int bestScore = Integer.MIN_VALUE;
            for (MicoAudioInfo c : cands) {
                String cn = c.name.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                String ca = c.artistName.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                String cal = c.albumName.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                int sc = 0;
                if (!wantN.isEmpty() && cn.equals(wantN)) sc += 120;
                else if (!wantN.isEmpty() && (cn.contains(wantN) || wantN.contains(cn))) sc += 50;
                else sc -= 80;
                if (!wantA.isEmpty() && !ca.isEmpty()) {
                    if (ca.equals(wantA)) sc += 80;
                    else if (wantA.contains(ca) || ca.contains(wantA)) sc += 45;
                    else sc -= 40;
                }
                if (!wantAl.isEmpty() && !cal.isEmpty()) {
                    if (cal.equals(wantAl)) sc += 60;
                    else if (wantAl.contains(cal) || cal.contains(wantAl)) sc += 25;
                }
                if (sc > bestScore) {
                    bestScore = sc;
                    best = c;
                }
            }
            if (best != null && bestScore >= 40) {
                Log.i(TAG, "micoinfo hit name=" + best.name + " cpName=" + best.cpName
                        + " cpID=" + best.cpId + " durMs=" + best.durationMs
                        + " hasCover=" + !best.cover.isEmpty() + " score=" + bestScore);
                return best;
            }
        } catch (Exception e) {
            Log.w(TAG, "micoinfo query failed: " + e.getMessage());
        } finally {
            if (sock != null) try { sock.close(); } catch (Exception ignored) {}
        }
        return null;
    }

    private void startAsyncLookup(long gen, String lookupKey, String title, String artist, String album,
                                  long existingDurMs, List<LyricLine> existingLyrics, Bitmap existingBmp) {
        ExecutorService pool = fetchPool;
        if (pool == null || pool.isShutdown()) return;
        pool.execute(() -> {
            long startMs = SystemClock.elapsedRealtime();
            String query = (artist != null && !artist.isEmpty()) ? (artist + " " + title) : title;
            String qqAlbummid = "";
            String qqSongmid = "";
            String qqMusicId = "";
            String qqCoverUrl = "";
            String qqReferer = null;
            long qqDurMs = 0L;

            // 0) Ground truth from MicoLauncher's own audio_info_cache (exact cpID, 500x500 cover, exact duration!)
            MicoAudioInfo micoInfo = queryMicoAudioInfo(title, artist, album);
            if (!started || gen != lookupGen.get()) return;
            boolean qqConfident = false;
            if (micoInfo != null) {
                if (micoInfo.durationMs > 0L) qqDurMs = micoInfo.durationMs;
                if (micoInfo.cover.startsWith("http://") || micoInfo.cover.startsWith("https://")) {
                    qqCoverUrl = micoInfo.cover;
                    qqReferer = qqCoverUrl.contains("gtimg.cn") ? "https://y.qq.com/" : null;
                }
                if (micoInfo.cpId.matches("\\d{1,20}")) {
                    qqMusicId = micoInfo.cpId;
                    qqConfident = true;
                }
            }

            // 1) Fallback QQ Music search only if MicoLauncher cache didn't give exact musicid/cover
            if (qqMusicId.isEmpty() || qqCoverUrl.isEmpty()) {
                try {
                    JSONObject bestItem = null;
                    int bestScore = Integer.MIN_VALUE;
                    String cleanTitle = title.replaceAll("[(\\[（【)\\]）】]", " ").replaceAll("\\s+", " ").trim();
                    String[] queries = cleanTitle.isEmpty() ? new String[]{query} : new String[]{query, cleanTitle};
                    for (int qi = 0; qi < queries.length; qi++) {
                        String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=6&format=json&w="
                                + URLEncoder.encode(queries[qi], "UTF-8");
                        String body = httpGetString(url, "https://y.qq.com/");
                        if (body != null && !body.isEmpty()) {
                            JSONObject root = new JSONObject(body);
                            JSONObject data = root.optJSONObject("data");
                            JSONObject songObj = data != null ? data.optJSONObject("song") : null;
                            JSONArray list = songObj != null ? songObj.optJSONArray("list") : null;
                            if (list != null && list.length() > 0) {
                                for (int i = 0; i < list.length(); i++) {
                                    JSONObject c = list.getJSONObject(i);
                                    int sc = scoreQqCandidate(c, title, artist, album) - i;
                                    if (sc > bestScore) {
                                        bestScore = sc;
                                        bestItem = c;
                                    }
                                }
                            }
                        }
                        if (bestScore >= 30) break;
                    }
                    if (bestItem != null && bestScore >= 30) {
                        if (qqMusicId.isEmpty()) {
                            qqSongmid = bestItem.optString("songmid", "").trim();
                            qqConfident = true;
                        }
                        if (qqDurMs <= 0L) qqDurMs = bestItem.optLong("interval", 0L) * 1000L;
                        if (qqCoverUrl.isEmpty()) {
                            qqAlbummid = bestItem.optString("albummid", "").trim();
                            if (qqAlbummid.matches("[A-Za-z0-9]{1,32}")) {
                                qqCoverUrl = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + qqAlbummid + ".jpg";
                                qqReferer = "https://y.qq.com/";
                            }
                        }
                        Log.i(TAG, "QQ picked name=" + bestItem.optString("songname", "")
                                + " mid=" + bestItem.optString("songmid", "")
                                + " durMs=" + (bestItem.optLong("interval", 0L) * 1000L)
                                + " score=" + bestScore);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "QQ search failed: " + e.getMessage());
                }
            }
            if (!started || gen != lookupGen.get()) return;

            final long targetDurMs = existingDurMs > 0L ? existingDurMs : qqDurMs;
            final String fCoverUrl = qqCoverUrl;
            final String fReferer = qqReferer;
            final String fMusicId = qqMusicId;
            final String fSongmid = qqConfident ? qqSongmid : "";
            final boolean needCover = (existingBmp == null);
            final boolean needLyrics = (existingLyrics == null || existingLyrics.isEmpty());

            // 2) Fire cover, QQ lyrics, and NetEase bilingual lookup IN PARALLEL
            Future<Bitmap> coverFut = needCover ? pool.submit(() -> {
                if (!fCoverUrl.isEmpty()) {
                    Bitmap b = fetchCoverBitmap(fCoverUrl, fReferer);
                    if (b != null) {
                        postLookupPatch(gen, lookupKey, targetDurMs, b, null);
                        return b;
                    }
                }
                // Fallback: iTunes cover
                try {
                    String url = "https://itunes.apple.com/search?media=music&limit=1&term="
                            + URLEncoder.encode(query, "UTF-8");
                    String body = httpGetString(url, null);
                    if (body != null && !body.isEmpty()) {
                        JSONObject root = new JSONObject(body);
                        JSONArray arr = root.optJSONArray("results");
                        if (arr != null && arr.length() > 0) {
                            String art = arr.getJSONObject(0).optString("artworkUrl100", "").trim();
                            if (!art.isEmpty()) {
                                Bitmap b = fetchCoverBitmap(art.replace("100x100bb", "300x300bb"), null);
                                if (b != null) {
                                    postLookupPatch(gen, lookupKey, targetDurMs, b, null);
                                    return b;
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "iTunes fallback failed: " + e.getMessage());
                }
                return null;
            }) : null;

            Future<String[]> qqLrcFut = (needLyrics && (!fMusicId.isEmpty() || (!fSongmid.isEmpty() && fSongmid.matches("[A-Za-z0-9]{1,32}"))))
                    ? pool.submit(() -> {
                        String[] pair = fetchQqLyricsMusicu(fMusicId, fSongmid);
                        if (pair[0].isEmpty()) {
                            pair = !fMusicId.isEmpty()
                                    ? fetchQqLyricsByMusicId(fMusicId)
                                    : fetchQqLyricsRaw(fSongmid);
                        }
                        if (!pair[0].isEmpty()) {
                            List<LyricLine> quickLines = !pair[1].isEmpty()
                                    ? mergeLyricsWithTrans(parseLrc(pair[0]), parseLrc(pair[1]), 250L)
                                    : parseLrc(pair[0]);
                            if (!quickLines.isEmpty()) {
                                postLookupPatch(gen, lookupKey, targetDurMs, null, quickLines);
                            }
                        }
                        return pair;
                    }) : null;

            Bitmap finalBmp = existingBmp;
            List<LyricLine> finalLyrics = existingLyrics != null ? existingLyrics : Collections.emptyList();
            try {
                String[] qqPair = qqLrcFut != null ? qqLrcFut.get() : new String[]{"", ""};
                if (needLyrics && started && gen == lookupGen.get()) {
                    List<LyricLine> merged = Collections.emptyList();
                    if (!qqPair[0].isEmpty() && !qqPair[1].isEmpty()) {
                        // Official QQ musicu.fcg lyric + trans share identical timestamps (0ms drift).
                        merged = mergeLyricsWithTrans(parseLrc(qqPair[0]), parseLrc(qqPair[1]), 250L);
                        int hits = 0;
                        for (LyricLine ln : merged) if (!ln.trans.isEmpty()) hits++;
                        Log.i(TAG, "QQ musicu bilingual hit lines=" + merged.size()
                                + " transHits=" + hits + " cost=" + (SystemClock.elapsedRealtime() - startMs) + "ms");
                    } else if (qqPair[0].isEmpty() || qqPair[1].isEmpty()) {
                        // Fallback to NetEase only when QQ lacks lyrics or official translation.
                        String[] nePair = fetchNeteaseLyricsRaw(title, artist, targetDurMs);
                        List<LyricLine> neMerged = !nePair[0].isEmpty()
                                ? mergeLyricsWithTrans(parseLrc(nePair[0]), parseLrc(nePair[1]), 500L)
                                : Collections.emptyList();
                        if (!qqPair[0].isEmpty()) {
                            List<LyricLine> qqLines = parseLrc(qqPair[0]);
                            if (!neMerged.isEmpty() && !nePair[1].isEmpty()) {
                                merged = projectTransOntoMaster(qqLines, neMerged);
                                int hits = 0;
                                for (LyricLine ln : merged) if (!ln.trans.isEmpty()) hits++;
                                Log.i(TAG, "QQ+NetEase fallback merge lines=" + merged.size()
                                        + " transHits=" + hits + " cost=" + (SystemClock.elapsedRealtime() - startMs) + "ms");
                            } else {
                                merged = qqLines;
                            }
                        } else if (!neMerged.isEmpty()) {
                            merged = neMerged;
                        }
                    }
                    if (!merged.isEmpty()) {
                        finalLyrics = merged;
                        postLookupPatch(gen, lookupKey, targetDurMs, null, finalLyrics);
                    }
                }
                if (coverFut != null) {
                    Bitmap b = coverFut.get();
                    if (b != null) finalBmp = b;
                }
            } catch (Exception e) {
                Log.w(TAG, "parallel lookup failed: " + e.getMessage());
            }

            if (!started || gen != lookupGen.get()) return;
            if (finalBmp != null || !finalLyrics.isEmpty() || targetDurMs > 0L) {
                saveDiskCache(lookupKey, targetDurMs, finalLyrics, finalBmp);
            }
            Log.i(TAG, "async lookup done durMs=" + targetDurMs
                    + " hasCover=" + (finalBmp != null)
                    + " lyricLines=" + finalLyrics.size()
                    + " totalCost=" + (SystemClock.elapsedRealtime() - startMs) + "ms");
        });
    }

    private void postLookupPatch(long gen, String lookupKey, long durMs, Bitmap bmp, List<LyricLine> lyrics) {
        Handler w = worker;
        if (!started || w == null || gen != lookupGen.get()) return;
        w.post(() -> {
            if (!started || gen != lookupGen.get() || !lookupKey.equals(cachedLookupKey)) return;
            if (durMs > 0L && cachedLookupDurMs <= 0L) cachedLookupDurMs = durMs;
            if (bmp != null && !bmp.isRecycled()) {
                cachedLookupBitmap = bmp;
                cachedLookupColor = extractAccentHex(bmp, "#1D4ED8");
                cachedLookupCoverId = "mico_lookup:" + lookupKey;
            }
            if (lyrics != null && !lyrics.isEmpty()) {
                cachedLookupLyrics = lyrics;
            }
            Snapshot cur = latest;
            if (cur != null && (cur.title + "|" + cur.artist + "|" + cur.album).equals(lookupKey)) {
                long showDur = cur.durationMs > 0L ? cur.durationMs : cachedLookupDurMs;
                Bitmap showBmp = (cachedLookupBitmap != null && !cachedLookupBitmap.isRecycled())
                        ? cachedLookupBitmap : cur.coverBitmap;
                String showCoverId = !cachedLookupCoverId.isEmpty() ? cachedLookupCoverId : cur.coverId;
                String showColor = !cachedLookupCoverId.isEmpty() ? cachedLookupColor : cur.coverColor;
                List<LyricLine> showLyrics = !cachedLookupLyrics.isEmpty() ? cachedLookupLyrics : cur.lyrics;
                latest = new Snapshot(cur.title, cur.artist, cur.album, showDur,
                        cur.playbackState, showCoverId, showColor, showBmp, showLyrics);
                notifyUi();
            }
        });
    }

    private static final class CoverLookupResult {
        final String coverUrl;
        final String referer;
        final long durationMs;
        final List<LyricLine> lyrics;

        CoverLookupResult(String coverUrl, String referer, long durationMs, List<LyricLine> lyrics) {
            this.coverUrl = coverUrl;
            this.referer = referer;
            this.durationMs = durationMs;
            this.lyrics = lyrics != null ? lyrics : Collections.emptyList();
        }
    }

    private static final class DiskCacheEntry {
        final long durationMs;
        final List<LyricLine> lyrics;
        final Bitmap coverBitmap;
        final long lastTryMs;

        DiskCacheEntry(long durationMs, List<LyricLine> lyrics, Bitmap coverBitmap, long lastTryMs) {
            this.durationMs = durationMs;
            this.lyrics = lyrics != null ? lyrics : Collections.emptyList();
            this.coverBitmap = coverBitmap;
            this.lastTryMs = lastTryMs;
        }
    }

    private void purgeOutdatedCacheEntries() {
        try {
            File dir = getCacheDir();
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) return;
            int removed = 0;
            for (File f : files) {
                String name = f.getName();
                if (!name.endsWith(".json")) continue;
                boolean outdated = false;
                try {
                    JSONObject obj = new JSONObject(readFileString(f));
                    if (obj.optInt("v", 1) < CACHE_SCHEMA_VERSION) outdated = true;
                } catch (Exception ignored) {
                    outdated = true;
                }
                if (outdated) {
                    String base = name.substring(0, name.length() - 5);
                    if (f.delete()) removed++;
                    File img = new File(dir, base + ".jpg");
                    if (img.isFile() && img.delete()) removed++;
                }
            }
            if (removed > 0) {
                Log.i(TAG, "purged outdated disk cache files=" + removed);
            }
        } catch (Exception e) {
            Log.w(TAG, "disk cache purge failed: " + e.getMessage());
        }
    }

    private File getCacheDir() {
        File dir = new File(appCtx.getCacheDir(), "mico_media_cache");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] dig = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception ignored) {
            return String.valueOf(s.hashCode());
        }
    }

    private DiskCacheEntry loadDiskCache(String lookupKey) {
        try {
            File dir = getCacheDir();
            String key = md5Hex(lookupKey);
            File metaFile = new File(dir, key + ".json");
            File imgFile = new File(dir, key + ".jpg");
            if (!metaFile.isFile() && !imgFile.isFile()) return null;
            long now = System.currentTimeMillis();
            long durMs = 0L;
            long lastTryMs = 0L;
            List<LyricLine> lyrics = Collections.emptyList();
            if (metaFile.isFile()) {
                metaFile.setLastModified(now);
                lastTryMs = metaFile.lastModified();
                JSONObject obj = new JSONObject(readFileString(metaFile));
                if (obj.optInt("v", 1) < CACHE_SCHEMA_VERSION) {
                    metaFile.delete();
                    imgFile.delete();
                    return null;
                }
                durMs = obj.optLong("durMs", 0L);
                lastTryMs = obj.optLong("ts", lastTryMs);
                JSONArray linesArr = obj.optJSONArray("lines");
                if (linesArr != null && linesArr.length() > 0) {
                    List<LyricLine> parsed = new ArrayList<>(linesArr.length());
                    for (int i = 0; i < linesArr.length(); i++) {
                        JSONArray row = linesArr.optJSONArray(i);
                        if (row == null || row.length() < 2) continue;
                        parsed.add(new LyricLine(row.optLong(0, 0L), row.optString(1, ""), row.optString(2, "")));
                    }
                    lyrics = parsed;
                }
            }
            Bitmap bmp = null;
            if (imgFile.isFile()) {
                imgFile.setLastModified(now);
                bmp = BitmapFactory.decodeFile(imgFile.getAbsolutePath());
            }
            if (bmp == null && lyrics.isEmpty() && durMs <= 0L) return null;
            return new DiskCacheEntry(durMs, lyrics, bmp, lastTryMs);
        } catch (Exception e) {
            Log.w(TAG, "disk cache read failed: " + e.getMessage());
            return null;
        }
    }

    private void saveDiskCache(String lookupKey, long durMs, List<LyricLine> lyrics, Bitmap bmp) {
        try {
            File dir = getCacheDir();
            String key = md5Hex(lookupKey);
            File metaFile = new File(dir, key + ".json");
            JSONObject obj = new JSONObject();
            obj.put("v", CACHE_SCHEMA_VERSION);
            obj.put("ts", System.currentTimeMillis());
            obj.put("durMs", durMs);
            JSONArray linesArr = new JSONArray();
            if (lyrics != null) {
                for (LyricLine ln : lyrics) {
                    JSONArray row = new JSONArray();
                    row.put(ln.timeMs);
                    row.put(ln.text != null ? ln.text : "");
                    row.put(ln.trans != null ? ln.trans : "");
                    linesArr.put(row);
                }
            }
            obj.put("lines", linesArr);
            try (FileOutputStream fos = new FileOutputStream(metaFile)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (bmp != null && !bmp.isRecycled()) {
                File imgFile = new File(dir, key + ".jpg");
                try (FileOutputStream fos = new FileOutputStream(imgFile)) {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 86, fos);
                }
            }
            trimDiskCache(dir);
        } catch (Exception e) {
            Log.w(TAG, "disk cache write failed: " + e.getMessage());
        }
    }

    private static void trimDiskCache(File dir) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        long total = 0L;
        for (File f : files) total += f.length();
        if (total <= MAX_DISK_CACHE_BYTES) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File f : files) {
            if (total <= MAX_DISK_CACHE_BYTES) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }

    private static String readFileString(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) >= 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static CoverLookupResult lookupCoverAndDuration(String title, String artist) {
        String query = (artist != null && !artist.isEmpty()) ? (artist + " " + title) : title;
        String cover = "";
        String referer = null;
        long durMs = 0L;
        String qqLrcRaw = "";
        String qqTransRaw = "";

        // 1) QQ Music public search (exact match with XiaoAi's built-in QQ Music catalog)
        try {
            String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?p=1&n=1&format=json&w="
                    + URLEncoder.encode(query, "UTF-8");
            String body = httpGetString(url, "https://y.qq.com/");
            if (body != null && !body.isEmpty()) {
                JSONObject root = new JSONObject(body);
                JSONObject data = root.optJSONObject("data");
                JSONObject songObj = data != null ? data.optJSONObject("song") : null;
                JSONArray list = songObj != null ? songObj.optJSONArray("list") : null;
                if (list != null && list.length() > 0) {
                    JSONObject item = list.getJSONObject(0);
                    String albummid = item.optString("albummid", "").trim();
                    String songmid = item.optString("songmid", "").trim();
                    durMs = item.optLong("interval", 0L) * 1000L;
                    if (albummid.matches("[A-Za-z0-9]{1,32}")) {
                        cover = "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + albummid + ".jpg";
                        referer = "https://y.qq.com/";
                    }
                    if (songmid.matches("[A-Za-z0-9]{1,32}")) {
                        String[] qqPair = fetchQqLyricsRaw(songmid);
                        qqLrcRaw = qqPair[0];
                        qqTransRaw = qqPair[1];
                    }
                    Log.i(TAG, "QQ hit albummid=" + albummid + " songmid=" + songmid
                            + " durMs=" + durMs + " lrcLen=" + qqLrcRaw.length() + " transLen=" + qqTransRaw.length());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "QQ lookup failed: " + e.getMessage());
        }

        List<LyricLine> merged = Collections.emptyList();
        if (!qqLrcRaw.isEmpty() && !qqTransRaw.isEmpty()) {
            merged = mergeLyricsWithTrans(parseLrc(qqLrcRaw), parseLrc(qqTransRaw));
        } else {
            // 2) NetEase public lyric API for bilingual translations (and fallback lyrics).
            //    When QQ has its own LRC, keep QQ's timestamps as the master clock (matching XiaoAi's QQ audio)
            //    and project NetEase's exact-paired translations onto QQ lines by text similarity + time window.
            String[] nePair = fetchNeteaseLyricsRaw(title, artist, durMs);
            List<LyricLine> neMerged = !nePair[0].isEmpty()
                    ? mergeLyricsWithTrans(parseLrc(nePair[0]), parseLrc(nePair[1]), 500L)
                    : Collections.emptyList();
            if (!qqLrcRaw.isEmpty()) {
                List<LyricLine> qqLines = parseLrc(qqLrcRaw);
                if (!neMerged.isEmpty() && !nePair[1].isEmpty()) {
                    merged = projectTransOntoMaster(qqLines, neMerged);
                    int hits = 0;
                    for (LyricLine ln : merged) if (!ln.trans.isEmpty()) hits++;
                    Log.i(TAG, "QQ-clocked bilingual merge lines=" + merged.size() + " transHits=" + hits);
                } else {
                    merged = qqLines;
                }
            } else if (!neMerged.isEmpty()) {
                merged = neMerged;
                Log.i(TAG, "NetEase fallback lyrics lines=" + merged.size());
            }
        }

        // 3) Fallback: iTunes Search API for cover + duration if QQ missed
        if (cover.isEmpty()) {
            try {
                String url = "https://itunes.apple.com/search?media=music&limit=1&term="
                        + URLEncoder.encode(query, "UTF-8");
                String body = httpGetString(url, null);
                if (body != null && !body.isEmpty()) {
                    JSONObject root = new JSONObject(body);
                    JSONArray arr = root.optJSONArray("results");
                    if (arr != null && arr.length() > 0) {
                        JSONObject item = arr.getJSONObject(0);
                        String art = item.optString("artworkUrl100", "").trim();
                        if (durMs <= 0L) durMs = item.optLong("trackTimeMillis", 0L);
                        if (!art.isEmpty()) {
                            cover = art.replace("100x100bb", "300x300bb");
                            referer = null;
                            Log.i(TAG, "iTunes cover hit durMs=" + durMs);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "iTunes cover lookup failed: " + e.getMessage());
            }
        }

        if (cover.isEmpty() && merged.isEmpty() && durMs <= 0L) return null;
        return new CoverLookupResult(cover, referer, durMs, merged);
    }

    private static String[] fetchQqLyricsMusicu(String musicId, String songmid) {
        try {
            JSONObject param = new JSONObject();
            if (musicId != null && musicId.matches("\\d{1,20}")) {
                param.put("songID", Long.parseLong(musicId));
            } else if (songmid != null && songmid.matches("[A-Za-z0-9]{1,32}")) {
                param.put("songMID", songmid);
            } else {
                return new String[]{"", ""};
            }
            param.put("trans", 1);
            param.put("roma", 0);
            param.put("qrc", 0);
            JSONObject comm = new JSONObject().put("ct", 24).put("cv", 0);
            JSONObject reqObj = new JSONObject()
                    .put("module", "music.musichallSong.PlayLyricInfo")
                    .put("method", "GetPlayLyricInfo")
                    .put("param", param);
            String payload = new JSONObject().put("comm", comm).put("req", reqObj).toString();
            String body = httpPostJson("https://u.y.qq.com/cgi-bin/musicu.fcg", payload, "https://y.qq.com/");
            if (body == null || body.isEmpty()) return new String[]{"", ""};
            JSONObject root = new JSONObject(body);
            JSONObject r = root.optJSONObject("req");
            JSONObject data = (r != null && r.optInt("code", -1) == 0) ? r.optJSONObject("data") : null;
            if (data == null) return new String[]{"", ""};
            String lrcB64 = data.optString("lyric", "");
            String transB64 = data.optString("trans", "");
            String lrc = !lrcB64.isEmpty()
                    ? decodeHtmlEntities(new String(Base64.decode(lrcB64, Base64.DEFAULT), StandardCharsets.UTF_8))
                    : "";
            String trans = !transB64.isEmpty()
                    ? decodeHtmlEntities(new String(Base64.decode(transB64, Base64.DEFAULT), StandardCharsets.UTF_8))
                    : "";
            if (lrc.contains("没有填词的纯音乐") || lrc.contains("纯音乐，请欣赏")) {
                return new String[]{"", ""};
            }
            if (!trans.isEmpty()) {
                // Drop QQ/TME copyright banner lines in translation track
                StringBuilder clean = new StringBuilder(trans.length());
                for (String row : trans.split("\\r?\\n")) {
                    if (row.contains("享有本翻译作品的著作权") || row.contains("以下歌词翻译由") || row.contains("翻译由")) {
                        continue;
                    }
                    clean.append(row).append('\n');
                }
                trans = clean.toString();
            }
            return new String[]{lrc, trans};
        } catch (Exception e) {
            Log.w(TAG, "QQ musicu lyric fetch failed: " + e.getMessage());
            return new String[]{"", ""};
        }
    }

    private static String httpPostJson(String urlStr, String jsonBody, String referer) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            conn.setRequestProperty("Content-Type", "application/json");
            if (referer != null) conn.setRequestProperty("Referer", referer);
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            if (conn.getResponseCode() != 200) return null;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > 512 * 1024) return null;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "httpPostJson failed: " + e.getMessage());
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static String[] fetchQqLyricsByMusicId(String musicId) {
        try {
            String url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?musicid="
                    + URLEncoder.encode(musicId, "UTF-8") + "&format=json&nobase64=1";
            String body = httpGetString(url, "https://y.qq.com/");
            if (body == null || body.isEmpty()) return new String[]{"", ""};
            JSONObject obj = new JSONObject(body);
            String lrc = decodeHtmlEntities(obj.optString("lyric", ""));
            String trans = decodeHtmlEntities(obj.optString("trans", ""));
            if (lrc.contains("没有填词的纯音乐") || lrc.contains("纯音乐，请欣赏")) {
                return new String[]{"", ""};
            }
            return new String[]{lrc, trans};
        } catch (Exception e) {
            Log.w(TAG, "QQ musicid lyric fetch failed: " + e.getMessage());
            return new String[]{"", ""};
        }
    }

    private static String[] fetchQqLyricsRaw(String songmid) {
        try {
            String url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid="
                    + URLEncoder.encode(songmid, "UTF-8") + "&format=json&nobase64=1";
            String body = httpGetString(url, "https://y.qq.com/");
            if (body == null || body.isEmpty()) return new String[]{"", ""};
            JSONObject obj = new JSONObject(body);
            String lrc = decodeHtmlEntities(obj.optString("lyric", ""));
            String trans = decodeHtmlEntities(obj.optString("trans", ""));
            if (lrc.contains("没有填词的纯音乐") || lrc.contains("纯音乐，请欣赏")) {
                return new String[]{"", ""};
            }
            return new String[]{lrc, trans};
        } catch (Exception e) {
            Log.w(TAG, "QQ lyric fetch failed: " + e.getMessage());
            return new String[]{"", ""};
        }
    }

    private static String normalizeTitleBase(String s) {
        if (s == null) return "";
        String t = s.toLowerCase();
        // Remove parenthetical edition tags such as "(Original Version)", "(feat. ...)", "(Explicit)", "(Clean)"
        // Intentionally keeps Remix / Live / Instrumental / Acoustic / 降调 so variants never hijack originals.
        t = t.replaceAll("[(\\[（【][^)\\]）】]*(original\\s*version|album\\s*version|radio\\s*edit|ver\\.?|feat\\.?|ft\\.?|remaster|mono|stereo|deluxe|bonus|explicit|clean|anniversary|from\\s+the\\s+)[^)\\]）】]*[)\\]）】]", " ");
        t = t.replaceAll("\\bpart\\b", "pt");
        return t.replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
    }

    private static String cleanNeteaseQuery(String title, String artist) {
        String cleanArtist = artist != null
                ? artist.replaceAll("[;/、,]+", " ").replaceAll("\\s+", " ").trim()
                : "";
        String cleanTitle = title != null
                ? title.replaceAll("(?i)[(\\[（【][^)\\]）】]*(original\\s*version|album\\s*version|radio\\s*edit|feat\\.?|ft\\.?|remaster|mono|stereo|deluxe|bonus|explicit|clean|anniversary|from\\s+the\\s+)[^)\\]）】]*[)\\]）】]", " ")
                        .replaceAll("\\s+", " ").trim()
                : "";
        if (cleanTitle.isEmpty()) cleanTitle = title != null ? title : "";
        return !cleanArtist.isEmpty() ? (cleanArtist + " " + cleanTitle) : cleanTitle;
    }

    private static String extractPartToken(String s) {
        if (s == null) return "";
        Matcher m = PART_NUM_PAT.matcher(s.toLowerCase());
        if (!m.find()) return "";
        String tok = m.group(1);
        if ("i".equals(tok)) return "1";
        if ("ii".equals(tok)) return "2";
        if ("iii".equals(tok)) return "3";
        if ("iv".equals(tok)) return "4";
        if ("v".equals(tok)) return "5";
        if ("vi".equals(tok)) return "6";
        return tok;
    }

    private static String[] fetchNeteaseLyricsRaw(String title, String artist, long targetDurMs) {
        try {
            String query = cleanNeteaseQuery(title, artist);
            String surl = "https://music.163.com/api/search/get?type=1&limit=6&s="
                    + URLEncoder.encode(query, "UTF-8");
            String sbody = httpGetString(surl, "https://music.163.com/");
            if (sbody == null || sbody.isEmpty()) return new String[]{"", ""};
            JSONObject root = new JSONObject(sbody);
            JSONObject res = root.optJSONObject("result");
            JSONArray songs = res != null ? res.optJSONArray("songs") : null;
            if (songs == null || songs.length() == 0) return new String[]{"", ""};

            String wantTitleExact = title.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
            String wantTitleBase = normalizeTitleBase(title);
            String wantPart = extractPartToken(title);
            String wantArtist = artist != null ? artist.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "") : "";

            long pickedId = 0L;
            String pickedName = "";
            long pickedDur = 0L;
            int bestScore = Integer.MIN_VALUE;

            for (int i = 0; i < songs.length(); i++) {
                JSONObject s = songs.getJSONObject(i);
                long id = s.optLong("id", 0L);
                if (id <= 0L) continue;
                String rawName = s.optString("name", "");
                String candExact = rawName.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                String candBase = normalizeTitleBase(rawName);
                String candPart = extractPartToken(rawName);
                long candDur = s.optLong("duration", 0L);

                int score = 0;
                // Title match (avoid short prefix like "luvsic" hijacking "luvsicpart2")
                if (!wantTitleExact.isEmpty() && candExact.equals(wantTitleExact)) {
                    score += 120;
                } else if (!wantTitleBase.isEmpty() && candBase.equals(wantTitleBase)) {
                    score += 100;
                } else if (!wantTitleBase.isEmpty() && !candBase.isEmpty()) {
                    int minLen = Math.min(wantTitleBase.length(), candBase.length());
                    int maxLen = Math.max(wantTitleBase.length(), candBase.length());
                    if ((candBase.contains(wantTitleBase) || wantTitleBase.contains(candBase)) && minLen * 10 >= maxLen * 6) {
                        score += 55;
                    } else if (candBase.contains(wantTitleBase) || wantTitleBase.contains(candBase)) {
                        score += 15;
                    } else {
                        score -= 40;
                    }
                }

                // Part/sequel number must agree so Part 1 never hijacks Part 2
                if (!wantPart.isEmpty() || !candPart.isEmpty()) {
                    if (wantPart.equals(candPart)) {
                        score += 80;
                    } else {
                        score -= 200;
                    }
                }

                // Artist match
                if (!wantArtist.isEmpty()) {
                    JSONArray arts = s.optJSONArray("artists");
                    boolean artistHit = false;
                    if (arts != null) {
                        for (int j = 0; j < arts.length(); j++) {
                            String an = arts.getJSONObject(j).optString("name", "")
                                    .toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
                            if (!an.isEmpty() && (an.equals(wantArtist) || an.contains(wantArtist) || wantArtist.contains(an))) {
                                artistHit = true;
                                break;
                            }
                        }
                    }
                    score += artistHit ? 40 : -30;
                }

                // Duration closeness
                if (targetDurMs > 0L && candDur > 0L) {
                    long diff = Math.abs(candDur - targetDurMs);
                    if (diff <= 2000L) score += 60;
                    else if (diff <= 5000L) score += 35;
                    else if (diff <= 10000L) score += 10;
                    else if (diff > 15000L) score -= 60;
                }

                // Penalize karaoke / tribute / cover uploads
                String rnLow = rawName.toLowerCase();
                if (rnLow.contains("originally performed by") || rnLow.contains("tribute version") || rnLow.contains("karaoke")) {
                    score -= 180;
                }

                // Tie-break slightly toward earlier search rank
                score -= i;
                if (score > bestScore) {
                    bestScore = score;
                    pickedId = id;
                    pickedName = rawName;
                    pickedDur = candDur;
                }
            }

            // Require confident match on NetEase too (avoid matching normal-speed original to 降调版)
            if (pickedId <= 0L || bestScore < 40) {
                Log.w(TAG, "NetEase no confident match for title=" + title + " bestScore=" + bestScore);
                return new String[]{"", ""};
            }
            Log.i(TAG, "NetEase picked id=" + pickedId + " name=" + pickedName
                    + " dur=" + pickedDur + " score=" + bestScore);
            String lurl = "https://music.163.com/api/song/lyric?id=" + pickedId + "&lv=1&tv=1";
            String lbody = httpGetString(lurl, "https://music.163.com/");
            if (lbody == null || lbody.isEmpty()) return new String[]{"", ""};
            JSONObject lroot = new JSONObject(lbody);
            JSONObject lrcObj = lroot.optJSONObject("lrc");
            JSONObject tlObj = lroot.optJSONObject("tlyric");
            String lrc = lrcObj != null ? lrcObj.optString("lyric", "") : "";
            String trans = tlObj != null ? tlObj.optString("lyric", "") : "";
            return new String[]{lrc, trans};
        } catch (Exception e) {
            Log.w(TAG, "NetEase lyric fetch failed: " + e.getMessage());
            return new String[]{"", ""};
        }
    }

    private static double lyricTextSimilarity(String a, String b) {
        if (a == null || b == null) return 0.0;
        String na = a.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
        String nb = b.toLowerCase().replaceAll("[^a-z0-9\\u4e00-\\u9fa5]", "");
        if (na.isEmpty() || nb.isEmpty()) return 0.0;
        if (na.equals(nb)) return 1.0;
        int minLen = Math.min(na.length(), nb.length());
        int maxLen = Math.max(na.length(), nb.length());
        if (na.contains(nb) || nb.contains(na)) {
            return (double) minLen / (double) maxLen;
        }
        String[] wa = a.toLowerCase().split("[^a-z0-9]+");
        String[] wb = b.toLowerCase().split("[^a-z0-9]+");
        java.util.HashSet<String> sa = new java.util.HashSet<>();
        java.util.HashSet<String> sb = new java.util.HashSet<>();
        for (String w : wa) if (!w.isEmpty()) sa.add(w);
        for (String w : wb) if (!w.isEmpty()) sb.add(w);
        if (!sa.isEmpty() && !sb.isEmpty()) {
            int inter = 0;
            for (String w : sa) if (sb.contains(w)) inter++;
            return (double) inter / (double) Math.max(sa.size(), sb.size());
        }
        return 0.0;
    }

    private static List<LyricLine> projectTransOntoMaster(List<LyricLine> master, List<LyricLine> sourceWithTrans) {
        if (master == null || master.isEmpty()) return Collections.emptyList();
        if (sourceWithTrans == null || sourceWithTrans.isEmpty()) return master;
        String[] assigned = new String[master.size()];
        Arrays.fill(assigned, "");
        int lastQ = 0;
        for (LyricLine ne : sourceWithTrans) {
            if (ne.trans == null || ne.trans.isEmpty()) continue;
            int bestStart = -1;
            int bestSpan = 0;
            double bestScore = 0.0;
            for (int i = lastQ; i < master.size(); i++) {
                long d = master.get(i).timeMs - ne.timeMs;
                if (d > 4500L) break;
                if (d < -4500L) continue;
                StringBuilder joined = new StringBuilder();
                for (int span = 1; span <= 3; span++) {
                    int j = i + span - 1;
                    if (j >= master.size()) break;
                    if (span > 1 && master.get(j).timeMs - master.get(i).timeMs > 6500L) break;
                    if (joined.length() > 0) joined.append(' ');
                    joined.append(master.get(j).text);
                    double sim = lyricTextSimilarity(joined.toString(), ne.text);
                    if (sim < 0.50) continue;
                    double score = sim * 100.0 - Math.abs(d) / 1000.0 * 3.0 - (span - 1) * 1.5;
                    if (bestStart < 0 || score > bestScore) {
                        bestScore = score;
                        bestStart = i;
                        bestSpan = span;
                    }
                }
            }
            if (bestStart >= 0) {
                for (int k = bestStart; k < bestStart + bestSpan; k++) {
                    assigned[k] = ne.trans;
                }
                lastQ = bestStart + bestSpan;
            }
        }
        List<LyricLine> out = new ArrayList<>(master.size());
        for (int i = 0; i < master.size(); i++) {
            LyricLine o = master.get(i);
            out.add(new LyricLine(o.timeMs, o.text, assigned[i]));
        }
        return out;
    }

    private static List<LyricLine> mergeLyricsWithTrans(List<LyricLine> orig, List<LyricLine> trans) {
        return mergeLyricsWithTrans(orig, trans, 1800L);
    }

    private static List<LyricLine> mergeLyricsWithTrans(List<LyricLine> orig, List<LyricLine> trans, long toleranceMs) {
        if (orig == null || orig.isEmpty()) return Collections.emptyList();
        if (trans == null || trans.isEmpty()) return orig;
        List<LyricLine> merged = new ArrayList<>(orig.size());
        int lastUsedTr = -1;
        for (LyricLine o : orig) {
            int bestIdx = -1;
            long bestDiff = toleranceMs + 1L;
            for (int j = lastUsedTr + 1; j < trans.size(); j++) {
                LyricLine tr = trans.get(j);
                long diff = tr.timeMs - o.timeMs;
                if (diff > toleranceMs) break;
                long absDiff = Math.abs(diff);
                if (absDiff < bestDiff) {
                    String tt = tr.text != null ? tr.text.trim() : "";
                    if (!tt.isEmpty() && !"//".equals(tt)) {
                        bestDiff = absDiff;
                        bestIdx = j;
                    }
                }
            }
            String bestTrans = "";
            if (bestIdx >= 0) {
                bestTrans = trans.get(bestIdx).text.trim();
                lastUsedTr = bestIdx;
            }
            merged.add(new LyricLine(o.timeMs, o.text, bestTrans));
        }
        return merged;
    }

    private static List<LyricLine> parseLrc(String lrc) {
        List<LyricLine> out = new ArrayList<>();
        String[] rows = lrc.split("\\r?\\n");
        for (String row : rows) {
            Matcher m = LRC_TIME_PAT.matcher(row);
            List<Long> times = new ArrayList<>();
            int lastEnd = 0;
            while (m.find()) {
                long min = Long.parseLong(m.group(1));
                long sec = Long.parseLong(m.group(2));
                String frac = m.group(3);
                long ms = 0L;
                if (frac != null) {
                    if (frac.length() == 1) ms = Long.parseLong(frac) * 100L;
                    else if (frac.length() == 2) ms = Long.parseLong(frac) * 10L;
                    else ms = Long.parseLong(frac);
                }
                times.add(min * 60000L + sec * 1000L + ms);
                lastEnd = m.end();
            }
            if (times.isEmpty()) continue;
            String text = row.substring(lastEnd).trim();
            if (text.isEmpty()) continue;
            for (long t : times) {
                out.add(new LyricLine(t, text));
            }
        }
        Collections.sort(out, Comparator.comparingLong(a -> a.timeMs));
        return out;
    }

    private static String decodeHtmlEntities(String s) {
        return s.replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&#10;", "\n")
                .replace("&#13;", "");
    }

    private static String httpGetString(String urlStr, String referer) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null) conn.setRequestProperty("Referer", referer);
            conn.connect();
            if (conn.getResponseCode() != 200) return null;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > 512 * 1024) return null;
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.w(TAG, "httpGetString failed: " + e.getMessage());
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static Bitmap fetchCoverBitmap(String urlStr) {
        return fetchCoverBitmap(urlStr, null);
    }

    private static Bitmap fetchCoverBitmap(String urlStr, String referer) {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null) conn.setRequestProperty("Referer", referer);
            conn.connect();
            if (conn.getResponseCode() != 200) return null;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_COVER_BYTES) return null;
                out.write(buf, 0, n);
            }
            byte[] raw = out.toByteArray();
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            int sample = 1;
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDim / sample > MAX_COVER_PX * 2) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            return bmp != null ? scaleDown(bmp, MAX_COVER_PX) : null;
        } catch (Exception e) {
            Log.w(TAG, "cover fetch failed: " + e.getMessage());
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static Bitmap firstNonNullBmp(MediaMetadata md) {
        String[] keys = {
                MediaMetadata.METADATA_KEY_ART,
                MediaMetadata.METADATA_KEY_ALBUM_ART,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON
        };
        for (String k : keys) {
            try {
                Bitmap bmp = md.getBitmap(k);
                if (bmp != null && !bmp.isRecycled()) return bmp;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String safeStr(MediaMetadata md, String key) {
        try {
            String s = md.getString(key);
            return s != null ? s.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return "";
    }

    private static Bitmap scaleDown(Bitmap src, int maxPx) {
        int w = src.getWidth();
        int h = src.getHeight();
        int m = Math.max(w, h);
        if (m <= maxPx) {
            return src.copy(Bitmap.Config.ARGB_8888, false);
        }
        float scale = (float) maxPx / m;
        return Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * scale)),
                Math.max(1, Math.round(h * scale)), true);
    }

    private static String extractAccentHex(Bitmap bmp, String fallback) {
        if (bmp == null || bmp.isRecycled()) return fallback;
        try {
            Bitmap tiny = Bitmap.createScaledBitmap(bmp, 8, 8, true);
            long r = 0, g = 0, b = 0;
            int cnt = 0;
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 8; x++) {
                    int c = tiny.getPixel(x, y);
                    r += Color.red(c);
                    g += Color.green(c);
                    b += Color.blue(c);
                    cnt++;
                }
            }
            if (tiny != bmp) tiny.recycle();
            if (cnt == 0) return fallback;
            int ar = (int) (r / cnt * 0.72f);
            int ag = (int) (g / cnt * 0.72f);
            int ab = (int) (b / cnt * 0.72f);
            return String.format("#%02X%02X%02X", ar, ag, ab);
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
