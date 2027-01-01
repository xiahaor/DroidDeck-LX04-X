package com.lx04deck.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {

    private static final String PREF_NAME = "lx04deck_prefs";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_FS_STYLE = "fs_style";
    private static final String KEY_TOKEN = "token";
    private static final String[] FS_STYLE_NAMES = new String[]{"黑胶", "全屏歌词", "海报", "影院视频"};

    /** Per-host token memory: {"host:port": "token", ...} stored in a separate pref file. */
    private static final String TOKEN_PREF_NAME = "lx04deck_tokens";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private SharedPreferences tokenPrefs;

    private LinearLayout rootLayout;
    private LinearLayout topBar;
    private View backPill;
    private View exitPill;
    private TextView statusDot;
    private TextView titleView;
    private TextView feedbackView;
    private FrameLayout gridHost;

    private SimpleWebSocket ws;
    private int wsGen = 0;   // guards callbacks from an older socket
    private static MainActivity activeInstance = null;
    private boolean replacedByNewInstance = false;
    /** Persistent per-device tag so the server deduplicates stale connections across tasks/restarts. */
    private String instanceTag = java.util.UUID.randomUUID().toString().substring(0, 8);
    private String currentHost = "";
    private int currentPort = 18191;
    private String currentToken = "";
    private String serverName = "未连接";
    private boolean connected = false;
    private boolean nightMode = false;
    private boolean fullscreenMediaMode = false;
    private boolean flipClockMode = false;
    private boolean appDrawerMode = false;
    private float appDrawerPivotX = 0.5f;
    private float appDrawerPivotY = 0.5f;
    private boolean kioskMode = true;
    /** True while the user is intentionally leaving via the 退出 button: suppress re-front. */
    private volatile boolean userExit = false;
    private volatile boolean exitHomeLaunched = false;
    private volatile boolean exitFinishing = false;
    private int internalDialogCount = 0;
    private final Runnable exitKillTask = this::finishAndKillAfterExit;
    /** True while an external app (e.g. Mi Home / Settings) was launched from DroidDeck. */
    private volatile boolean launchedExternalApp = false;
    private final Runnable reFrontCheck = this::checkReFront;
    private final List<Integer> folderStack = new ArrayList<>();
    private int fullscreenStyle = 0; // 0=Vinyl, 1=Apple Music 4-Line Lyrics, 2=Poster Quote, 3=Cinema Video
    private int activeFullscreenStyle = 0;
    private boolean fsManualOverride = false;
    private String lastMediaTitleForAuto = "";

    private DeckModels.DeckConfig deckConfig = new DeckModels.DeckConfig();
    private DeckModels.Metrics latestMetrics = new DeckModels.Metrics();
    private int currentPageIndex = 0;

    private float touchStartX = 0f;
    private float touchStartY = 0f;
    private long lastVolumeSendMs = 0L;
    private boolean isDraggingWidget = false;

    // Live view bindings for zero-flicker 1Hz metric updates
    private final List<SparkBinding> sparkBindings = new ArrayList<>();
    private final List<ClockBinding> clockBindings = new ArrayList<>();
    private final List<VolBinding> volBindings = new ArrayList<>();
    private final List<OverviewBinding> overviewBindings = new ArrayList<>();
    private final List<MonitorBinding> monitorBindings = new ArrayList<>();
    private final List<MediaBinding> mediaBindings = new ArrayList<>();
    private final List<TextView> mediaSourcePills = new ArrayList<>();
    private final List<WeatherBinding> weatherBindings = new ArrayList<>();
    private final List<PomoBinding> pomoBindings = new ArrayList<>();
    private final List<RingCardBinding> ringBindings = new ArrayList<>();
    private final List<AgentBinding> agentBindings = new ArrayList<>();
    private final List<PcSwitchBinding> pcSwitchBindings = new ArrayList<>();
    private int pcSwitchGen = 0;
    private boolean pcSwitchProbing = false;
    private final Runnable pcSwitchProbeTask = this::probePcSwitchHosts;
    private int sharedAgentCycleIdx = -1;
    private TextView flipHourView = null;
    private TextView flipMinView = null;
    private TextView flipMetaView = null;

    // Floating Liquid Glass + Morphing Notification Banner overlay
    private FrameLayout notifCard;
    private BentoWidgets.LiquidGlassDrawable notifGlassBg;
    private LinearLayout notifContentCol;
    private TextView notifBadgeView;
    private TextView notifAppView;
    private TextView notifTimeView;
    private TextView notifTitleView;
    private TextView notifBodyView;
    private View notifProgressBar;
    private android.animation.ValueAnimator notifMorphAnim;
    private Runnable notifExpandRunnable;
    private Runnable notifHideRunnable;
    private int notifMaxWidthPx = 0;

    // Floating Dynamic Island Action Capsule (replaces plain topBar feedbackView)
    private LinearLayout islandPill;
    private BentoWidgets.LiquidGlassDrawable islandGlassBg;
    private TextView islandIconView;
    private TextView islandTextView;

    private Bitmap currentCoverBitmap = null;
    private String currentCoverId = "";
    private final Map<String, Bitmap> customIcons = new HashMap<>();

    // Local Android app launcher (PackageManager)
    private static class DeviceApp {
        String pkg = "";
        String activity = "";
        String label = "";
        boolean bundledIcon = false;   // use APK-bundled icon (hidden entries)
    }
    private final List<DeviceApp> localApps = new ArrayList<>();
    private final Map<String, Bitmap> localAppIcons = new HashMap<>();
    private long localAppsTs = 0L;

    private static class MediaBinding {
        LinearLayout card;
        TextView appView;
        TextView sourcePill;
        TextView titleView;
        TextView artistView;
        TextView lyricPrevView;
        TextView lyricView;
        TextView lyricNextView;
        TextView lyricNext2View;
        TextView timeView;
        BentoWidgets.VinylSleeveView coverView;
        BentoWidgets.RoundedThumbView videoThumbView;
        BentoWidgets.PosterBackdropView posterBackdrop;
        BentoWidgets.EqualizerBarsView eqView;
        BentoWidgets.MorphPlayButton playBtn;
        View progFill;
        boolean isFullscreen = false;
        int style = 0;
        int lastTint = 0;
        String lastLyric = "";
        String lastCoverId = "";
        boolean lastPlaying = false;
    }

    private static class SparkBinding {
        TextView valView;
        BentoWidgets.SparklineView sparkView;
        String metric;
    }

    private static class ClockBinding {
        TextView timeView;
        TextView dateView;
    }

    private static class VolBinding {
        BentoWidgets.VerticalSliderView slider;
        TextView numView;
        TextView sourcePill;
    }

    private static class PcSwitchBinding {
        FrameLayout card;
        TextView nameView;
        TextView addrView;
        View statusDot;
        String host = "";
        int port = 18191;
        int baseColor = 0;
        Boolean online = null;
    }

    private static class OverviewBinding {
        TextView bigMemView;
        TextView netSubView;
        BentoWidgets.GradientBarView cpuBar, memBar, diskBar;
        TextView cpuPct, memPct, diskPct;
    }

    private static class MonitorBinding {
        TextView valView;
        String metric;
    }

    private static class WeatherBinding {
        BentoWidgets.WeatherBackdropView backdrop;
        BentoWidgets.PixelTempView pixelTempView;
        BentoWidgets.VectorIconView statusIconView;
        TextView statusView;
        LinearLayout daysContainer;
        boolean showDays;
    }

    private static class PomoBinding {
        TextView timeView;
        TextView statusView;
        BentoWidgets.GradientBarView barView;
    }

    private static class RingCardBinding {
        boolean isBattery;
        DeckModels.ButtonItem button;
        int maxSlots;
        List<BentoWidgets.CircularRingView> rings = new ArrayList<>();
    }

    private static class AgentBinding {
        DeckModels.ButtonItem button;
        String resolvedMode = "full";
        int cycleIdx = -1; // -1 = all, 0..N-1 = specific provider
        TextView titleView;
        TextView todayPill;
        TextView subView;
        BentoWidgets.NumberFlowView balanceView;
        BentoWidgets.TremorAreaChartView chartView;
        BentoWidgets.ActivityHeatmapView heatmapView;
    }

    private final Runnable reconnectTask = new Runnable() {
        @Override
        public void run() {
            if (!connected && currentHost != null && !currentHost.isEmpty()) {
                connectToHost(currentHost, currentPort);
            }
        }
    };

    private final Runnable clearFeedbackTask = () -> hideIslandPill();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (activeInstance != null && activeInstance != this) {
            MainActivity old = activeInstance;
            old.replacedByNewInstance = true;
            old.userExit = true;
            old.wsGen++;
            try { if (old.ws != null) old.ws.close(); } catch (Exception ignored) {}
            try {
                if (android.os.Build.VERSION.SDK_INT >= 21) old.finishAndRemoveTask();
                else old.finish();
            } catch (Exception ignored) {}
        }
        activeInstance = this;
        prefs = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        tokenPrefs = getSharedPreferences(TOKEN_PREF_NAME, MODE_PRIVATE);
        String savedTag = prefs.getString("instance_id", "");
        if (savedTag == null || savedTag.isEmpty()) {
            savedTag = java.util.UUID.randomUUID().toString().substring(0, 8);
            prefs.edit().putString("instance_id", savedTag).apply();
        }
        instanceTag = savedTag;
        currentHost = prefs.getString(KEY_HOST, "");
        currentPort = prefs.getInt(KEY_PORT, 18191);
        currentToken = tokenForHost(currentHost, currentPort);
        fullscreenStyle = prefs.getInt(KEY_FS_STYLE, 0) % FS_STYLE_NAMES.length;
        kioskMode = prefs.getBoolean(KEY_KIOSK_MODE, true);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyImmersiveMode();
        buildRootUi();

        // Restore the last server-pushed dashboard so offline/cold-start shows the real
        // pages instead of a separate offline UI.
        restorePersistedConfig();
        ensureMicoMediaController();
        micoRemoteMedia = new MicoRemoteMediaClient(this, ui, () -> {
            if (!isFinishing() && !isDestroyed() && !replacedByNewInstance) refreshLiveMetrics();
        });
        micoRemoteMedia.start();
        LocalAdbBootstrap.ensureAsync(false);
        registerVolumeReceiver();
        ui.postDelayed(localClockTick, Math.max(1000L, 60000L - (System.currentTimeMillis() % 60000L)));
        ui.postDelayed(localLyricTick, 600L);
        ui.postDelayed(offlineWeatherTask, 3000L);
        ui.postDelayed(offlineAgentsTask, 4500L);

        if (!currentHost.isEmpty()) {
            connectToHost(currentHost, currentPort);
        } else {
            autoDiscoverAndConnect();
        }
    }

    private static final String KEY_DECK_JSON = "deck_json";
    private static final String KEY_SERVER_NAME = "server_name";
    private static final String KEY_KIOSK_MODE = "kiosk_mode";
    private static final String KEY_WEATHER_JSON = "weather_json";
    private static final String KEY_WEATHER_UPDATED_MS = "weather_updated_ms";
    private static final String KEY_WEATHER_LAT = "weather_lat";
    private static final String KEY_WEATHER_LON = "weather_lon";
    private static final String KEY_WEATHER_LAT_CITY = "weather_lat_city";
    private static final String KEY_WEATHER_SYNCED_CITY = "weather_synced_city";
    private static final long OFFLINE_WEATHER_REFRESH_MS = 30L * 60L * 1000L;
    private static final long OFFLINE_WEATHER_RETRY_MS = 90L * 1000L;
    private static final String KEY_AGENTS_JSON = "agents_json";
    private static final String KEY_OFFLINE_AGENTS_CFG = "offline_agents_cfg";
    private static final String KEY_OFFLINE_AGENTS_UPDATED_MS = "offline_agents_updated_ms";
    private static final String KEY_OFFLINE_AGENTS_DAY = "offline_agents_day";
    private static final long OFFLINE_AGENTS_REFRESH_MS = 5L * 60L * 1000L;
    private static final long OFFLINE_AGENTS_RETRY_MS = 90L * 1000L;
    private long lastAgentsUpdatedMs = 0L;
    private long lastOfflineAgentsAttemptMs = 0L;
    private boolean offlineAgentsFetching = false;
    private final Runnable offlineAgentsTask = () -> maybeFetchOfflineAgents(false);
    private static final String KEY_VOLUME = "last_volume";
    private String lastPersistedWeather = "";
    private long lastWeatherUpdatedMs = 0L;
    private long lastOfflineWeatherAttemptMs = 0L;
    private boolean offlineWeatherFetching = false;
    private final Runnable offlineWeatherTask = () -> maybeFetchOfflineWeather(false);
    private String lastPersistedAgents = "";
    private int lastPersistedVolume = -1;

    private static final int LOCAL_POMO_TOTAL_SEC = 25 * 60;
    private int localPomoRemainSec = LOCAL_POMO_TOTAL_SEC;
    private boolean localPomoRunning = false;
    private boolean localPomoDone = false;
    private int localPreMuteVol = -1;
    private boolean localMediaActiveOnce = false;
    private Boolean localOptimisticPlaying = null;
    private boolean lastPcPlayingState = false;
    private boolean lastLocalPlayingState = false;
    /** "auto" | "pc" | "local" — always yields to the latest playback start/stop transition. */
    private String mediaSourceMode = "auto";
    /** "auto" | "pc" | "local" — auto prefers PC when both play, local when only local plays, PC when online idle. */
    private String volumeSourceMode = "auto";
    private boolean lastVolBothPlaying = false;
    private boolean lastVolAnyPlaying = false;
    private android.media.browse.MediaBrowser micoBrowser = null;
    private android.media.session.MediaController micoController = null;
    private boolean micoBrowserConnecting = false;
    private MicoRemoteMediaClient micoRemoteMedia = null;
    private android.content.BroadcastReceiver volumeReceiver = null;

    private void registerVolumeReceiver() {
        if (volumeReceiver != null) return;
        volumeReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context context, Intent intent) {
                if (isFinishing() || isDestroyed() || replacedByNewInstance) return;
                int streamType = intent != null ? intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) : -1;
                if (streamType == -1 || streamType == android.media.AudioManager.STREAM_MUSIC) {
                    ui.post(() -> {
                        if (!isFinishing() && !isDestroyed() && !replacedByNewInstance) {
                            refreshLiveMetrics();
                        }
                    });
                }
            }
        };
        try {
            android.content.IntentFilter filter = new android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION");
            registerReceiver(volumeReceiver, filter);
        } catch (Exception ignored) {
        }
    }

    private final Runnable localLyricTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed() || replacedByNewInstance) return;
            long nextDelay = 450L;
            if (micoRemoteMedia != null) {
                MicoRemoteMediaClient.Snapshot snap = micoRemoteMedia.getLatest();
                if (snap != null && snap.playbackState == 3 && snap.hasLyrics()) {
                    refreshLiveMetrics();
                    long rem = snap.nextLineDelayMs(micoRemoteMedia.getEstimatedPositionMs());
                    if (rem > 0L) {
                        nextDelay = Math.max(40L, Math.min(450L, rem + 15L));
                    }
                }
            }
            ui.postDelayed(this, nextDelay);
        }
    };

    private final Runnable localClockTick = new Runnable() {
        @Override
        public void run() {
            if (!connected) {
                String t = localTimeStr();
                String d = localDateStr();
                for (ClockBinding c : clockBindings) {
                    if (c.timeView != null) c.timeView.setText(t);
                    if (c.dateView != null) c.dateView.setText(d);
                }
                if (flipHourView != null && flipMinView != null) {
                    String[] parts = t.split(":");
                    if (parts.length >= 2) {
                        flipHourView.setText(parts[0]);
                        flipMinView.setText(parts[1]);
                    }
                    if (flipMetaView != null) {
                        DeckModels.WeatherState w = latestMetrics.weather;
                        String wPart = (w != null && w.ok && w.city != null && !w.city.isEmpty())
                                ? ("  ·  " + w.city + " " + w.temp + "° " + w.desc) : "";
                        flipMetaView.setText(d + wPart);
                    }
                }
                refreshOfflineMediaUi(null);
                maybeFetchOfflineWeather(false);
                maybeFetchOfflineAgents(false);
            }
            long nextDelay = connected ? 15000L : Math.max(1000L, 60000L - (System.currentTimeMillis() % 60000L));
            ui.postDelayed(this, nextDelay);
        }
    };

    private final Runnable localPomoTick = new Runnable() {
        @Override
        public void run() {
            if (!localPomoRunning) return;
            if (connected) {
                localPomoRunning = false;
                return;
            }
            if (localPomoRemainSec > 0) {
                localPomoRemainSec--;
                if (localPomoRemainSec == 0) {
                    localPomoRunning = false;
                    localPomoDone = true;
                }
            }
            renderLocalPomodoro();
            if (localPomoRunning) ui.postDelayed(this, 1000);
        }
    };

    private String localTimeStr() {
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date());
    }

    private String localDateStr() {
        return new java.text.SimpleDateFormat("M月d日EEEE", java.util.Locale.SIMPLIFIED_CHINESE)
                .format(new java.util.Date());
    }

    private void renderLocalPomodoro() {
        int m = localPomoRemainSec / 60;
        int s = localPomoRemainSec % 60;
        String text = String.format(java.util.Locale.US, "%02d:%02d", m, s);
        int progress = Math.round(((LOCAL_POMO_TOTAL_SEC - localPomoRemainSec) * 100f) / LOCAL_POMO_TOTAL_SEC);
        for (PomoBinding pb : pomoBindings) {
            pb.timeView.setText(text);
            pb.barView.setPercent(progress);
            if (localPomoDone) pb.statusView.setText("专注完成! 点击再来一轮");
            else if (localPomoRunning) pb.statusView.setText("专注中 · 本地计时");
            else if (localPomoRemainSec < LOCAL_POMO_TOTAL_SEC) pb.statusView.setText("已暂停 · 点击继续");
            else pb.statusView.setText("点击开始 25 分钟");
        }
    }

    private void persistKioskMode(boolean enabled) {
        try {
            prefs.edit().putBoolean(KEY_KIOSK_MODE, enabled).apply();
        } catch (Exception ignored) {
        }
    }

    /** Cache the server's deck config so offline/cold start renders the same pages. */
    private void persistDeckConfig(org.json.JSONObject deck) {
        try {
            prefs.edit()
                    .putString(KEY_DECK_JSON, deck.toString())
                    .putString(KEY_SERVER_NAME, serverName)
                    .putBoolean(KEY_KIOSK_MODE, kioskMode)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private void persistLiveSnapshot(org.json.JSONObject metricsObj) {
        if (metricsObj == null) return;
        try {
            android.content.SharedPreferences.Editor ed = null;
            org.json.JSONObject wObj = metricsObj.optJSONObject("weather");
            if (wObj != null && wObj.optBoolean("ok", false)) {
                long now = System.currentTimeMillis();
                String wStr = wObj.toString();
                String wCity = wObj.optString("city", "").trim();
                boolean hasCoords = wObj.has("lat") && wObj.has("lon");
                double wLat = hasCoords ? wObj.optDouble("lat", Double.NaN) : Double.NaN;
                double wLon = hasCoords ? wObj.optDouble("lon", Double.NaN) : Double.NaN;
                boolean validCoords = hasCoords
                        && !Double.isNaN(wLat) && !Double.isNaN(wLon)
                        && !Double.isInfinite(wLat) && !Double.isInfinite(wLon);
                boolean cityChanged = !wCity.isEmpty() && !wCity.equals(prefs.getString(KEY_WEATHER_SYNCED_CITY, ""));
                boolean coordsMissingOrChanged = validCoords && (
                        !prefs.contains(KEY_WEATHER_LAT)
                        || !wCity.equals(prefs.getString(KEY_WEATHER_LAT_CITY, ""))
                        || Double.compare(wLat, Double.longBitsToDouble(prefs.getLong(KEY_WEATHER_LAT, 0L))) != 0
                        || Double.compare(wLon, Double.longBitsToDouble(prefs.getLong(KEY_WEATHER_LON, 0L))) != 0);
                boolean needSaveWeather = !wStr.equals(lastPersistedWeather);
                boolean needSaveTime = needSaveWeather || lastWeatherUpdatedMs <= 0L
                        || (now - lastWeatherUpdatedMs) > 5L * 60L * 1000L;
                if (needSaveWeather || needSaveTime || cityChanged || coordsMissingOrChanged) {
                    ed = prefs.edit();
                    if (needSaveWeather) {
                        lastPersistedWeather = wStr;
                        ed.putString(KEY_WEATHER_JSON, wStr);
                    }
                    if (needSaveTime) {
                        lastWeatherUpdatedMs = now;
                        ed.putLong(KEY_WEATHER_UPDATED_MS, now);
                    }
                    if (cityChanged) {
                        ed.putString(KEY_WEATHER_SYNCED_CITY, wCity);
                    }
                    if (coordsMissingOrChanged) {
                        ed.putLong(KEY_WEATHER_LAT, Double.doubleToRawLongBits(wLat))
                                .putLong(KEY_WEATHER_LON, Double.doubleToRawLongBits(wLon))
                                .putString(KEY_WEATHER_LAT_CITY, wCity);
                    }
                }
            }
            org.json.JSONObject aObj = metricsObj.optJSONObject("agents");
            if (aObj != null) {
                long now = System.currentTimeMillis();
                String aStr = aObj.toString();
                if (!aStr.equals(lastPersistedAgents)) {
                    lastPersistedAgents = aStr;
                    lastAgentsUpdatedMs = now;
                    if (ed == null) ed = prefs.edit();
                    ed.putString(KEY_AGENTS_JSON, aStr);
                    ed.putLong(KEY_OFFLINE_AGENTS_UPDATED_MS, now);
                } else if (lastAgentsUpdatedMs <= 0L || (now - lastAgentsUpdatedMs) > 60L * 1000L) {
                    lastAgentsUpdatedMs = now;
                    if (ed == null) ed = prefs.edit();
                    ed.putLong(KEY_OFFLINE_AGENTS_UPDATED_MS, now);
                }
            }
            if (latestMetrics != null && latestMetrics.volume != lastPersistedVolume) {
                lastPersistedVolume = latestMetrics.volume;
                if (ed == null) ed = prefs.edit();
                ed.putInt(KEY_VOLUME, latestMetrics.volume);
            }
            if (ed != null) ed.apply();
        } catch (Exception ignored) {
        }
    }

    private void restorePersistedConfig() {
        try {
            kioskMode = prefs.getBoolean(KEY_KIOSK_MODE, kioskMode);
            String wStr = prefs.getString(KEY_WEATHER_JSON, "");
            lastWeatherUpdatedMs = prefs.getLong(KEY_WEATHER_UPDATED_MS, 0L);
            if (!wStr.isEmpty()) {
                lastPersistedWeather = wStr;
                latestMetrics.weather = DeckModels.WeatherState.fromJson(new org.json.JSONObject(wStr));
            }
            String aStr = prefs.getString(KEY_AGENTS_JSON, "");
            lastAgentsUpdatedMs = prefs.getLong(KEY_OFFLINE_AGENTS_UPDATED_MS, 0L);
            if (!aStr.isEmpty()) {
                lastPersistedAgents = aStr;
                latestMetrics.agents = DeckModels.AgentState.fromJson(new org.json.JSONObject(aStr));
            }
            if (prefs.contains(KEY_VOLUME)) {
                latestMetrics.volume = prefs.getInt(KEY_VOLUME, latestMetrics.volume);
                lastPersistedVolume = latestMetrics.volume;
            }
            String json = prefs.getString(KEY_DECK_JSON, "");
            if (json.isEmpty()) return;
            org.json.JSONObject deck = new org.json.JSONObject(json);
            deckConfig = DeckModels.DeckConfig.fromJson(deck);
            serverName = prefs.getString(KEY_SERVER_NAME, serverName);
            applyKeepScreenOn();
            renderCurrentView();   // draw the cached dashboard immediately
            refreshLiveMetrics();
        } catch (Exception e) {
            android.util.Log.i("DroidDeckRestore", "failed: " + e);
        }
    }

    private void maybeFetchOfflineWeather(boolean force) {
        if (connected || offlineWeatherFetching || isFinishing() || isDestroyed() || replacedByNewInstance) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean hasWeather = latestMetrics != null && latestMetrics.weather != null && latestMetrics.weather.ok;
        if (!force) {
            if (hasWeather && lastWeatherUpdatedMs > 0L
                    && now >= lastWeatherUpdatedMs
                    && (now - lastWeatherUpdatedMs) < OFFLINE_WEATHER_REFRESH_MS) {
                return;
            }
            if (lastOfflineWeatherAttemptMs > 0L
                    && now >= lastOfflineWeatherAttemptMs
                    && (now - lastOfflineWeatherAttemptMs) < OFFLINE_WEATHER_RETRY_MS) {
                return;
            }
        }
        String syncedCity = prefs.getString(KEY_WEATHER_SYNCED_CITY, "").trim();
        if (syncedCity.isEmpty() && hasWeather && latestMetrics.weather.city != null) {
            syncedCity = latestMetrics.weather.city.trim();
        }
        final String cachedCity = syncedCity;
        final Double cachedLat = prefs.contains(KEY_WEATHER_LAT)
                ? Double.longBitsToDouble(prefs.getLong(KEY_WEATHER_LAT, 0L)) : null;
        final Double cachedLon = prefs.contains(KEY_WEATHER_LON)
                ? Double.longBitsToDouble(prefs.getLong(KEY_WEATHER_LON, 0L)) : null;
        final String cachedLatCity = prefs.getString(KEY_WEATHER_LAT_CITY, "");

        offlineWeatherFetching = true;
        lastOfflineWeatherAttemptMs = now;
        Thread t = new Thread(() -> {
            final OfflineWeatherFetcher.Result res =
                    OfflineWeatherFetcher.fetch(cachedCity, cachedLat, cachedLon, cachedLatCity);
            ui.post(() -> {
                offlineWeatherFetching = false;
                if (isFinishing() || isDestroyed() || replacedByNewInstance || connected) return;
                if (res == null || res.weatherJson == null || !res.weatherJson.optBoolean("ok", false)) {
                    return;
                }
                long updatedAt = System.currentTimeMillis();
                String wStr = res.weatherJson.toString();
                lastPersistedWeather = wStr;
                lastWeatherUpdatedMs = updatedAt;
                android.content.SharedPreferences.Editor ed = prefs.edit()
                        .putString(KEY_WEATHER_JSON, wStr)
                        .putLong(KEY_WEATHER_UPDATED_MS, updatedAt);
                if (res.location != null) {
                    ed.putLong(KEY_WEATHER_LAT, Double.doubleToRawLongBits(res.location.lat))
                            .putLong(KEY_WEATHER_LON, Double.doubleToRawLongBits(res.location.lon))
                            .putString(KEY_WEATHER_LAT_CITY, res.location.city);
                }
                ed.apply();
                if (latestMetrics != null) {
                    latestMetrics.weather = DeckModels.WeatherState.fromJson(res.weatherJson);
                }
                refreshLiveMetrics();
            });
        }, "offline-weather");
        t.setDaemon(true);
        t.start();
    }

    private void handleOfflineAgentSync(JSONObject syncObj) {
        if (syncObj == null) return;
        try {
            boolean enabled = syncObj.optBoolean("enabled", false);
            if (!enabled) {
                prefs.edit().remove(KEY_OFFLINE_AGENTS_CFG).apply();
                ui.removeCallbacks(offlineAgentsTask);
                android.util.Log.i("DroidDeckAgent", "offline agent key sync disabled; cleared local keys");
                return;
            }
            JSONArray provs = syncObj.optJSONArray("providers");
            if (provs != null && provs.length() > 0) {
                prefs.edit().putString(KEY_OFFLINE_AGENTS_CFG, provs.toString()).apply();
                android.util.Log.i("DroidDeckAgent", "synced offline agent configs count=" + provs.length());
            } else {
                prefs.edit().remove(KEY_OFFLINE_AGENTS_CFG).apply();
            }
        } catch (Exception ignored) {
        }
    }

    private void maybeFetchOfflineAgents(boolean force) {
        if (connected || offlineAgentsFetching || isFinishing() || isDestroyed() || replacedByNewInstance) {
            return;
        }
        String cfgStr = prefs.getString(KEY_OFFLINE_AGENTS_CFG, "");
        if (cfgStr == null || cfgStr.trim().isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        boolean hasAgents = latestMetrics != null && latestMetrics.agents != null
                && latestMetrics.agents.providers != null && !latestMetrics.agents.providers.isEmpty();
        if (!force) {
            if (hasAgents && lastAgentsUpdatedMs > 0L
                    && now >= lastAgentsUpdatedMs
                    && (now - lastAgentsUpdatedMs) < OFFLINE_AGENTS_REFRESH_MS) {
                return;
            }
            if (lastOfflineAgentsAttemptMs > 0L
                    && now >= lastOfflineAgentsAttemptMs
                    && (now - lastOfflineAgentsAttemptMs) < OFFLINE_AGENTS_RETRY_MS) {
                return;
            }
        }
        final JSONArray cfgs;
        try {
            cfgs = new JSONArray(cfgStr);
        } catch (Exception e) {
            return;
        }
        if (cfgs.length() == 0) return;

        JSONObject prevSnap = null;
        String prevJsonStr = prefs.getString(KEY_AGENTS_JSON, "");
        if (!prevJsonStr.isEmpty()) {
            try {
                prevSnap = new JSONObject(prevJsonStr);
            } catch (Exception ignored) {
            }
        }
        final JSONObject fPrevSnap = prevSnap;
        final String prevDay = prefs.getString(KEY_OFFLINE_AGENTS_DAY, "");

        offlineAgentsFetching = true;
        lastOfflineAgentsAttemptMs = now;
        Thread t = new Thread(() -> {
            final OfflineAgentFetcher.FetchResult res = OfflineAgentFetcher.fetch(cfgs, fPrevSnap, prevDay);
            ui.post(() -> {
                offlineAgentsFetching = false;
                if (isFinishing() || isDestroyed() || replacedByNewInstance || connected) return;
                if (res == null || res.agentsJson == null) return;
                long updatedAt = System.currentTimeMillis();
                String aStr = res.agentsJson.toString();
                lastPersistedAgents = aStr;
                lastAgentsUpdatedMs = updatedAt;
                prefs.edit()
                        .putString(KEY_AGENTS_JSON, aStr)
                        .putLong(KEY_OFFLINE_AGENTS_UPDATED_MS, updatedAt)
                        .putString(KEY_OFFLINE_AGENTS_DAY, res.dayKey)
                        .apply();
                if (latestMetrics != null) {
                    latestMetrics.agents = DeckModels.AgentState.fromJson(res.agentsJson);
                }
                refreshLiveMetrics();
            });
        }, "offline-agents");
        t.setDaemon(true);
        t.start();
    }

    private void writeGuardState(String value) {
        java.io.FileOutputStream fos = null;
        try {
            fos = new java.io.FileOutputStream("/data/local/tmp/droiddeck_guard", false);
            fos.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Exception ignored) {
            }
        } catch (Exception ignored) {
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private boolean launchFallbackHome() {
        try {
            Intent mico = new Intent(Intent.ACTION_MAIN);
            mico.addCategory(Intent.CATEGORY_HOME);
            mico.setClassName("com.xiaomi.micolauncher", "com.xiaomi.micolauncher.Launcher");
            mico.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            if (mico.resolveActivity(getPackageManager()) != null) {
                startActivity(mico);
                android.util.Log.i("DroidDeckGuard", "exit launched MicoLauncher");
                return true;
            }
        } catch (Exception e) {
            android.util.Log.w("DroidDeckGuard", "MicoLauncher launch failed: " + e.getMessage());
        }
        try {
            Intent query = new Intent(Intent.ACTION_MAIN);
            query.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> list = getPackageManager().queryIntentActivities(query, 0);
            if (list != null) {
                for (ResolveInfo ri : list) {
                    if (ri == null || ri.activityInfo == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    String cls = ri.activityInfo.name;
                    if (pkg == null || cls == null) continue;
                    if (getPackageName().equals(pkg)
                            || "com.xiaomi.mico.fallbackhome".equals(pkg)
                            || "android".equals(pkg)) {
                        continue;
                    }
                    Intent alt = new Intent(Intent.ACTION_MAIN);
                    alt.addCategory(Intent.CATEGORY_HOME);
                    alt.setClassName(pkg, cls);
                    alt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    startActivity(alt);
                    android.util.Log.i("DroidDeckGuard", "exit launched fallback home: " + pkg + "/" + cls);
                    return true;
                }
            }
        } catch (Exception e) {
            android.util.Log.w("DroidDeckGuard", "fallback home launch failed: " + e.getMessage());
        }
        return false;
    }

    private void finishAndKillAfterExit() {
        if (exitFinishing) return;
        exitFinishing = true;
        ui.removeCallbacks(exitKillTask);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            finishAndRemoveTask();
        } else {
            finishAffinity();
        }
        // Run off the main Handler because onDestroy() calls ui.removeCallbacksAndMessages(null),
        // which would otherwise cancel a posted killProcess callback.
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {
            }
            android.os.Process.killProcess(android.os.Process.myPid());
        }, "DDExitKill");
        killer.setDaemon(true);
        killer.start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (userExit && exitHomeLaunched && !exitFinishing) {
            finishAndKillAfterExit();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            if (userExit || isFinishing() || isDestroyed()) return;
            launchedExternalApp = false;
            writeGuardState("1");
            android.util.Log.i("DroidDeckGuard", "wrote 1 (focus)");
            ui.removeCallbacks(reFrontCheck);
            applyImmersiveMode();
            if (isDefaultHomeApp() && !userExit) {
                try {
                    startService(new Intent(this, HomeGuardService.class));
                } catch (Exception ignored) {
                }
            }
        } else if (isDefaultHomeApp() && !userExit && !launchedExternalApp && internalDialogCount == 0) {
            // Home-gesture/other-launcher took the foreground. As the default Home app,
            // reclaim the screen unless the user deliberately exited or launched a 3rd-party app.
            try {
                startService(new Intent(this, HomeGuardService.class));
            } catch (Exception ignored) {
            }
            ui.removeCallbacks(reFrontCheck);
            ui.postDelayed(reFrontCheck, 700);
        }
    }

    private void stopHomeGuard() {
        try {
            stopService(new Intent(this, HomeGuardService.class));
        } catch (Exception ignored) {
        }
    }

    private boolean isDefaultHomeApp() {
        try {
            android.content.Intent home = new android.content.Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = getPackageManager()
                    .resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && getPackageName().equals(ri.activityInfo != null ? ri.activityInfo.packageName : null);
        } catch (Exception e) {
            return false;
        }
    }

    private void checkReFront() {
        if (userExit || launchedExternalApp || internalDialogCount > 0 || isFinishing() || !kioskDefaultBehaviorEnabled()) return;
        // When droiddeck_helper.sh is running, let it handle Home/LockScreen reclamation using
        // mResumedActivity so we never blindly yank the user out of Mi Home / Settings.
        new Thread(() -> {
            if (LocalAdbBootstrap.isHelperAlive()) return;
            ui.post(() -> {
                if (userExit || launchedExternalApp || internalDialogCount > 0 || isFinishing() || isDestroyed() || !kioskDefaultBehaviorEnabled()) return;
                try {
                    Intent self = new Intent(MainActivity.this, MainActivity.class);
                    self.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    startActivity(self);
                } catch (Exception ignored) {
                }
            });
        }, "DDReFrontCheck").start();
    }

    /** Re-front is active whenever DroidDeck is the chosen Home app (independent of kiosk flag:
     *  losing the screen to MicoLauncher while being the Home app is always a bug). */
    private boolean kioskDefaultBehaviorEnabled() {
        return isDefaultHomeApp();
    }

    private void styleDarkDialog(AlertDialog dialog, View card, int widthDp) {
        internalDialogCount++;
        dialog.setOnDismissListener(d -> {
            if (internalDialogCount > 0) internalDialogCount--;
        });
        dialog.show();
        android.view.Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.dimAmount = 0.72f;
            int maxW = Math.max(dp(280), getResources().getDisplayMetrics().widthPixels - dp(36));
            lp.width = Math.min(dp(widthDp), maxW);
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            win.setAttributes(lp);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        card.setScaleX(0.93f);
        card.setScaleY(0.93f);
        card.setAlpha(0f);
        card.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(190)
                .setInterpolator(new DecelerateInterpolator(2.0f))
                .start();
    }

    private EditText makeDarkInput(String hint, String value, float textSp, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Color.parseColor("#64748B"));
        et.setText(value);
        et.setTextColor(Color.WHITE);
        et.setTextSize(textSp);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setBackground(cardBg(Color.parseColor("#181B24"), 14, true));
        et.setPadding(dp(12), dp(9), dp(12), dp(9));
        return et;
    }

    /** Kiosk exit: confirm, then leave the app (system falls back to the other launcher). */
    private void exitKioskConfirm() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(Color.parseColor("#0D0F14"), 28, true));
        card.setPadding(dp(26), dp(24), dp(26), dp(22));

        TextView title = new TextView(this);
        title.setText("退出 DroidDeck");
        title.setTextColor(Color.WHITE);
        title.setTextSize(19f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(10);
        card.addView(title, tLp);

        TextView msg = new TextView(this);
        msg.setText("退出后将回到系统桌面（MicoLauncher）。\n确认退出？");
        msg.setTextColor(Color.parseColor("#94A3B8"));
        msg.setTextSize(13.5f);
        msg.setGravity(Gravity.CENTER);
        msg.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mLp.bottomMargin = dp(22);
        card.addView(msg, mLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setTextColor(Color.parseColor("#E2E8F0"));
        cancelBtn.setTextSize(14.5f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setBackground(cardBg(Color.parseColor("#1E222E"), 22, true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        cLp.rightMargin = dp(8);
        btnRow.addView(cancelBtn, cLp);

        TextView exitBtn = new TextView(this);
        exitBtn.setText("退出");
        exitBtn.setTextColor(Color.WHITE);
        exitBtn.setTextSize(14.5f);
        exitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        exitBtn.setGravity(Gravity.CENTER);
        exitBtn.setBackground(cardBg(Color.parseColor("#DC2626"), 22, false));
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        eLp.leftMargin = dp(8);
        btnRow.addView(exitBtn, eLp);

        card.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(this).setView(card).create();
        attachSpringTap(cancelBtn, dialog::dismiss);
        attachSpringTap(exitBtn, () -> {
            // Full exit: hand the foreground explicitly to MicoLauncher (or another
            // non-self Home launcher) BEFORE finishing our task, otherwise Android
            // sees an empty Home stack and immediately cold-restarts DroidDeck.
            userExit = true;
            exitHomeLaunched = false;
            exitFinishing = false;
            writeGuardState("0");
            stopHomeGuard();
            ui.removeCallbacks(reFrontCheck);
            ui.removeCallbacks(reconnectTask);
            if (ws != null) {
                wsGen++;
                try { ws.close(); } catch (Exception ignored) {}
                ws = null;
            }
            dialog.dismiss();
            boolean switched = launchFallbackHome();
            exitHomeLaunched = switched;
            if (switched) {
                // onStop() will finish & kill once MicoLauncher takes the screen;
                // keep a safety timeout in case onStop() is delayed.
                ui.postDelayed(exitKillTask, 800);
            } else {
                finishAndKillAfterExit();
            }
        });
        styleDarkDialog(dialog, card, 400);
    }

    @Override
    public void onBackPressed() {
        // Acting as the device Home app: BACK must not finish us.
        if (appDrawerMode || fullscreenMediaMode || flipClockMode || !folderStack.isEmpty()) {
            if (!folderStack.isEmpty()) {
                popFolder();
                return;
            }
            if (appDrawerMode) {
                closeAppDrawer();
                return;
            }
            appDrawerMode = false;
            fullscreenMediaMode = false;
            flipClockMode = false;
            renderCurrentView();
            return;
        }
        if (currentPageIndex != 0) {
            currentPageIndex = 0;
            renderCurrentView();
            return;
        }
        // Already at the main dashboard: swallow BACK (Home app behavior).
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null) setIntent(intent);
        launchedExternalApp = false;
        // Returning to the deck (Home / launcher icon while running): leave the
        // app drawer and fullscreen overlays so the dashboard is visible again.
        if (appDrawerMode || fullscreenMediaMode || flipClockMode) {
            if (appDrawerMode) {
                closeAppDrawer();
                return;
            }
            appDrawerMode = false;
            fullscreenMediaMode = false;
            flipClockMode = false;
            renderCurrentView();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (activeInstance == this) activeInstance = null;
        // If we are the default Home and this wasn't a deliberate exit or replacement, immediately
        // re-launch: MicoLauncher's gesture handler finishes us to steal the screen.
        if (!userExit && !launchedExternalApp && !replacedByNewInstance && isDefaultHomeApp()) {
            try {
                Intent self = new Intent(this, MainActivity.class);
                self.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                startActivity(self);
            } catch (Exception ignored) {
            }
        }
        ui.removeCallbacks(localClockTick);
        ui.removeCallbacks(localLyricTick);
        ui.removeCallbacks(localPomoTick);
        ui.removeCallbacks(offlineWeatherTask);
        ui.removeCallbacks(offlineAgentsTask);
        ui.removeCallbacks(pcSwitchProbeTask);
        ui.removeCallbacks(exitKillTask);
        if (notifMorphAnim != null) {
            notifMorphAnim.cancel();
            notifMorphAnim = null;
        }
        if (notifGlassBg != null) notifGlassBg.cancelSheen();
        if (islandGlassBg != null) islandGlassBg.cancelSheen();
        if (volumeReceiver != null) {
            try {
                unregisterReceiver(volumeReceiver);
            } catch (Exception ignored) {
            }
            volumeReceiver = null;
        }
        if (micoRemoteMedia != null) {
            micoRemoteMedia.stop();
            micoRemoteMedia = null;
        }
        if (micoBrowser != null) {
            try {
                micoBrowser.disconnect();
            } catch (Exception ignored) {
            }
            micoBrowser = null;
            micoController = null;
        }
        wsGen++;                  // silence callbacks from the socket we are closing
        ui.removeCallbacksAndMessages(null);
        if (ws != null) {
            ws.close();
            ws = null;
        }
    }

    private void applyImmersiveMode() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private static void enableMarquee(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        tv.setMarqueeRepeatLimit(-1);
        tv.setHorizontallyScrolling(true);
        tv.setSelected(true);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void buildRootUi() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(Color.parseColor("#09090B"));
        rootLayout.setPadding(dp(8), dp(5), dp(8), dp(7));

        // Ultra-slim floating status bar (24dp) for 533x320dp logical canvas
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24));
        topLp.bottomMargin = dp(5);
        topBar.setLayoutParams(topLp);

        statusDot = new TextView(this);
        statusDot.setText("●");
        statusDot.setTextSize(10);
        statusDot.setTextColor(Color.parseColor("#EF4444"));
        statusDot.setPadding(dp(2), 0, dp(5), 0);
        topBar.addView(statusDot);

        titleView = new TextView(this);
        titleView.setText("DroidDeck · 正在搜索电脑...");
        titleView.setTextColor(Color.parseColor("#A1A1AA"));
        titleView.setTextSize(11);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(titleView);

        feedbackView = new TextView(this);
        feedbackView.setText("");
        feedbackView.setVisibility(View.GONE);
        topBar.addView(feedbackView);

        backPill = makeTopPill("‹ 返回", v -> popFolder());
        backPill.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(24)));
        backPill.setVisibility(View.GONE);
        topBar.addView(backPill);

        topBar.addView(makeTopPill("‹", v -> switchPage(-1)));
        topBar.addView(makeTopPill("›", v -> switchPage(1)));
        exitPill = makeTopPill("退出", v -> exitKioskConfirm());
        exitPill.setVisibility(View.GONE);
        topBar.addView(exitPill);
        topBar.addView(makeTopPill("应用", v -> openAppDrawerFrom(v)));
        topBar.addView(makeTopPill("夜", v -> toggleBrightness()));
        topBar.addView(makeTopPill("连", v -> showConnectDialog()));

        rootLayout.addView(topBar);

        gridHost = new FrameLayout(this);
        gridHost.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        rootLayout.addView(gridHost);

        FrameLayout windowRoot = new FrameLayout(this);
        windowRoot.setBackgroundColor(Color.parseColor("#09090B"));
        windowRoot.addView(rootLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildIslandPill(windowRoot);
        buildNotificationBanner(windowRoot);
        setContentView(windowRoot);
        renderPlaceholder("正在局域网自动搜索电脑...\n点击右上角「连」可手动输入 IP 或 USB 有线直连");
    }

    private void buildNotificationBanner(FrameLayout parent) {
        notifCard = new FrameLayout(this);
        notifCard.setElevation(dp(20));
        notifCard.setVisibility(View.GONE);
        notifCard.setClickable(true);

        // Liquid Glass native Canvas Drawable background (strictly respects WRAP_CONTENT height)
        notifGlassBg = new BentoWidgets.LiquidGlassDrawable(this);
        notifCard.setBackground(notifGlassBg);

        LinearLayout outerCol = new LinearLayout(this);
        outerCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(12));

        notifBadgeView = new TextView(this);
        notifBadgeView.setTextColor(Color.WHITE);
        notifBadgeView.setTextSize(15);
        notifBadgeView.setTypeface(Typeface.DEFAULT_BOLD);
        notifBadgeView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        badgeLp.rightMargin = dp(10);
        notifBadgeView.setLayoutParams(badgeLp);
        row.addView(notifBadgeView);

        notifContentCol = new LinearLayout(this);
        notifContentCol.setOrientation(LinearLayout.VERTICAL);
        notifContentCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);

        notifAppView = new TextView(this);
        notifAppView.setTextSize(10.5f);
        notifAppView.setTypeface(Typeface.DEFAULT_BOLD);
        notifAppView.setSingleLine(true);
        notifAppView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        metaRow.addView(notifAppView);

        notifTimeView = new TextView(this);
        notifTimeView.setTextSize(10f);
        notifTimeView.setTextColor(Color.parseColor("#CBD5E1"));
        notifTimeView.setSingleLine(true);
        metaRow.addView(notifTimeView);
        notifContentCol.addView(metaRow);

        notifTitleView = new TextView(this);
        notifTitleView.setTextSize(13f);
        notifTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        notifTitleView.setTextColor(Color.WHITE);
        notifTitleView.setSingleLine(true);
        notifTitleView.setEllipsize(TextUtils.TruncateAt.END);
        notifContentCol.addView(notifTitleView);

        notifBodyView = new TextView(this);
        notifBodyView.setTextSize(11.5f);
        notifBodyView.setTextColor(Color.parseColor("#E2E8F0"));
        notifBodyView.setMaxLines(2);
        notifBodyView.setEllipsize(TextUtils.TruncateAt.END);
        notifContentCol.addView(notifBodyView);

        row.addView(notifContentCol);

        TextView closeBtn = new TextView(this);
        closeBtn.setText("×");
        closeBtn.setTextSize(16);
        closeBtn.setTextColor(Color.parseColor("#94A3B8"));
        closeBtn.setPadding(dp(8), 0, dp(2), 0);
        row.addView(closeBtn);

        outerCol.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        notifCard.addView(outerCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Subtle glowing hairline countdown bar
        notifProgressBar = new View(this);
        FrameLayout.LayoutParams progLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2), Gravity.BOTTOM);
        progLp.leftMargin = dp(18);
        progLp.rightMargin = dp(18);
        notifCard.addView(notifProgressBar, progLp);

        notifCard.setOnClickListener(v -> hideNotificationBanner());

        notifMaxWidthPx = Math.min(getResources().getDisplayMetrics().widthPixels - dp(24), dp(456));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                notifMaxWidthPx, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        cardLp.topMargin = dp(10);
        parent.addView(notifCard, cardLp);
    }

    private void showNotificationBanner(String app, String badge, String colorHex,
                                        String title, String body, String timeStr, int durationSec) {
        if (notifCard == null) return;
        int accent;
        try {
            accent = Color.parseColor(colorHex != null && !colorHex.isEmpty() ? colorHex : "#38BDF8");
        } catch (Exception e) {
            accent = Color.parseColor("#38BDF8");
        }
        notifGlassBg.setAccentColor(accent);

        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accent);
        badgeBg.setCornerRadius(dp(12));
        badgeBg.setStroke(dp(1), Color.parseColor("#55FFFFFF"));
        notifBadgeView.setBackground(badgeBg);
        notifBadgeView.setText(badge != null && !badge.isEmpty() ? badge : "通");

        notifAppView.setText(app != null && !app.isEmpty() ? app : "系统通知");
        notifAppView.setTextColor(accent);
        notifTimeView.setText(timeStr != null ? timeStr : "");
        notifTitleView.setText(title != null ? title : "");
        if (body != null && !body.trim().isEmpty()) {
            notifBodyView.setText(body);
            notifBodyView.setVisibility(View.VISIBLE);
        } else {
            notifBodyView.setVisibility(View.GONE);
        }
        notifProgressBar.setBackgroundColor(accent);

        if (notifHideRunnable != null) ui.removeCallbacks(notifHideRunnable);
        if (notifExpandRunnable != null) ui.removeCallbacks(notifExpandRunnable);
        if (notifMorphAnim != null) notifMorphAnim.cancel();
        notifCard.animate().cancel();
        notifProgressBar.animate().cancel();

        // Phase 1: Compact glowing pill drops in (Motion-Primitives Morphing Dialog style)
        final int pillW = dp(164);
        final int targetW = notifMaxWidthPx > 0 ? notifMaxWidthPx : dp(420);
        ViewGroup.LayoutParams clp = notifCard.getLayoutParams();
        clp.width = pillW;
        notifCard.setLayoutParams(clp);
        notifGlassBg.setCornerRadiusPx(dp(28));

        notifTitleView.setAlpha(0f);
        notifTitleView.setTranslationY(dp(6));
        notifBodyView.setAlpha(0f);
        notifBodyView.setTranslationY(dp(8));

        notifCard.setVisibility(View.VISIBLE);
        notifCard.setAlpha(0f);
        notifCard.setScaleX(0.86f);
        notifCard.setScaleY(0.86f);
        notifCard.setTranslationY(-dp(76));
        notifCard.animate()
                .translationY(0f)
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(260)
                .setInterpolator(new OvershootInterpolator(1.15f))
                .start();

        int durMs = Math.max(3000, Math.min(15000, durationSec * 1000));

        // Phase 2: Spring Morph expansion pill -> full Liquid Glass card + diagonal sheen
        notifExpandRunnable = () -> {
            if (notifCard.getVisibility() != View.VISIBLE) return;
            notifMorphAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
            notifMorphAnim.setDuration(380);
            notifMorphAnim.setInterpolator(new OvershootInterpolator(0.85f));
            notifMorphAnim.addUpdateListener(a -> {
                float p = (Float) a.getAnimatedValue();
                float clamped = Math.max(0f, Math.min(1.06f, p));
                ViewGroup.LayoutParams lp2 = notifCard.getLayoutParams();
                lp2.width = Math.round(pillW + (targetW - pillW) * Math.min(1f, clamped));
                notifCard.setLayoutParams(lp2);
                notifGlassBg.setCornerRadiusPx(dp(28) - dp(8) * Math.min(1f, Math.max(0f, p)));
            });
            notifMorphAnim.start();

            notifGlassBg.triggerSheen();
            notifTitleView.animate().alpha(1f).translationY(0f).setStartDelay(90).setDuration(240).start();
            notifBodyView.animate().alpha(1f).translationY(0f).setStartDelay(140).setDuration(260).start();

            notifProgressBar.post(() -> {
                notifProgressBar.setPivotX(0f);
                notifProgressBar.setScaleX(1f);
                notifProgressBar.animate()
                        .scaleX(0f)
                        .setDuration(durMs)
                        .setInterpolator(new android.view.animation.LinearInterpolator())
                        .start();
            });
        };
        ui.postDelayed(notifExpandRunnable, 130);

        try {
            notifCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        } catch (Exception ignored) {}

        notifHideRunnable = this::hideNotificationBanner;
        ui.postDelayed(notifHideRunnable, durMs + 160);
    }

    private void hideNotificationBanner() {
        if (notifCard == null || notifCard.getVisibility() != View.VISIBLE) return;
        if (notifHideRunnable != null) ui.removeCallbacks(notifHideRunnable);
        if (notifExpandRunnable != null) ui.removeCallbacks(notifExpandRunnable);
        if (notifMorphAnim != null) notifMorphAnim.cancel();
        notifCard.animate().cancel();
        notifCard.animate()
                .translationY(-dp(86))
                .alpha(0f)
                .scaleX(0.86f)
                .scaleY(0.86f)
                .setDuration(230)
                .setInterpolator(new DecelerateInterpolator(1.8f))
                .withEndAction(() -> notifCard.setVisibility(View.GONE))
                .start();
    }

    private View makeTopPill(String label, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#D4D4D8"));
        tv.setTextSize(12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#18181C"));
        bg.setCornerRadius(dp(8));
        bg.setStroke(1, Color.parseColor("#27272E"));
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(34), dp(24));
        lp.leftMargin = dp(5);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_MUTE) {
            ui.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed() && !replacedByNewInstance) {
                    refreshLiveMetrics();
                }
            }, 80L);
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getAction() == MotionEvent.ACTION_DOWN) {
            touchStartX = ev.getX();
            touchStartY = ev.getY();
        } else if (ev.getAction() == MotionEvent.ACTION_UP) {
            if (!isDraggingWidget && !BentoWidgets.VerticalSliderView.isAnyDragging()) {
                float dx = ev.getX() - touchStartX;
                float dy = ev.getY() - touchStartY;
                if (Math.abs(dx) > dp(75) && Math.abs(dx) > Math.abs(dy) * 1.4f) {
                    switchPage(dx < 0 ? 1 : -1);
                    return true;
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private boolean isCurrentPageLyrics() {
        return fullscreenMediaMode;
    }

    private void switchPage(int delta) {
        if (appDrawerMode) {
            appDrawerMode = false;
            renderCurrentView();
            return;
        }
        if (flipClockMode) {
            flipClockMode = false;
            renderCurrentView();
            return;
        }
        if (fullscreenMediaMode) {
            fullscreenMediaMode = false;
            renderCurrentView();
            return;
        }
        if (deckConfig.pages.size() <= 1) return;
        folderStack.clear();
        currentPageIndex = (currentPageIndex + delta + deckConfig.pages.size()) % deckConfig.pages.size();
        renderCurrentView();
    }

    private void toggleFlipClock() {
        flipClockMode = !flipClockMode;
        if (flipClockMode) fullscreenMediaMode = false;
        renderCurrentView();
    }

    private void popFolder() {
        if (!folderStack.isEmpty()) {
            int prev = folderStack.remove(folderStack.size() - 1);
            if (prev >= 0 && prev < deckConfig.pages.size()) {
                currentPageIndex = prev;
            }
            renderCurrentView();
        }
    }

    private void toggleFullscreenMedia() {
        if (fullscreenMediaMode) {
            foldFullscreenBack();
        } else {
            fullscreenMediaMode = true;
            renderCurrentView();
        }
    }

    private void foldFullscreenBack() {
        Runnable goBack = () -> {
            fullscreenMediaMode = false;
            renderCurrentView();
        };
        if (gridHost.getChildCount() > 0) {
            View cur = gridHost.getChildAt(0);
            cur.setPivotX(cur.getWidth() * 0.16f);
            cur.setPivotY(cur.getHeight() * 0.25f);
            cur.animate()
                    .scaleX(0.52f)
                    .scaleY(0.52f)
                    .alpha(0f)
                    .setInterpolator(new DecelerateInterpolator(1.8f))
                    .setDuration(220)
                    .withEndAction(goBack)
                    .start();
        } else {
            goBack.run();
        }
    }

    private void renderCurrentView() {
        if (deckConfig.pages != null && !deckConfig.pages.isEmpty() && currentPageIndex >= deckConfig.pages.size()) {
            currentPageIndex = 0;
        }
        if (flipClockMode) {
            if (topBar != null) topBar.setVisibility(View.GONE);
            if (rootLayout != null) rootLayout.setPadding(0, 0, 0, 0);
            renderFlipClockPage();
        } else if (appDrawerMode) {
            if (topBar != null) topBar.setVisibility(View.GONE);
            if (rootLayout != null) rootLayout.setPadding(0, 0, 0, 0);
            renderAppDrawer();
        } else if (fullscreenMediaMode) {
            if (topBar != null) topBar.setVisibility(View.GONE);
            if (rootLayout != null) rootLayout.setPadding(0, 0, 0, 0);
            renderFullscreenMediaPage();
        } else {
            if (topBar != null) topBar.setVisibility(View.VISIBLE);
            if (backPill != null) backPill.setVisibility(folderStack.isEmpty() ? View.GONE : View.VISIBLE);
            if (exitPill != null) exitPill.setVisibility(kioskMode ? View.VISIBLE : View.GONE);
            if (rootLayout != null) rootLayout.setPadding(dp(8), dp(5), dp(8), dp(7));
            renderBentoPage();
        }
    }

    private void toggleBrightness() {
        nightMode = !nightMode;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = nightMode ? 0.10f : 0.85f;
        getWindow().setAttributes(lp);
        showFeedback(nightMode ? "夜间低亮" : "正常亮度");
    }

    private void buildIslandPill(FrameLayout parent) {
        islandPill = new LinearLayout(this);
        islandPill.setOrientation(LinearLayout.HORIZONTAL);
        islandPill.setGravity(Gravity.CENTER_VERTICAL);
        islandPill.setPadding(dp(11), dp(6), dp(14), dp(6));
        islandPill.setElevation(dp(16));
        islandPill.setVisibility(View.GONE);

        islandGlassBg = new BentoWidgets.LiquidGlassDrawable(this);
        islandGlassBg.setCornerRadiusPx(dp(24));
        islandPill.setBackground(islandGlassBg);

        islandIconView = new TextView(this);
        islandIconView.setTextColor(Color.WHITE);
        islandIconView.setTextSize(11f);
        islandIconView.setTypeface(Typeface.DEFAULT_BOLD);
        islandIconView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        icLp.rightMargin = dp(7);
        islandIconView.setLayoutParams(icLp);
        islandPill.addView(islandIconView);

        islandTextView = new TextView(this);
        islandTextView.setTextColor(Color.parseColor("#F8FAFC"));
        islandTextView.setTextSize(11.5f);
        islandTextView.setTypeface(Typeface.DEFAULT_BOLD);
        islandTextView.setSingleLine(true);
        islandTextView.setEllipsize(TextUtils.TruncateAt.END);
        islandTextView.setMaxWidth(dp(340));
        islandPill.addView(islandTextView);

        islandPill.setOnClickListener(v -> hideIslandPill());

        FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        pillLp.topMargin = dp(6);
        parent.addView(islandPill, pillLp);
    }

    private void hideIslandPill() {
        if (islandPill == null || islandPill.getVisibility() != View.VISIBLE) return;
        ui.removeCallbacks(clearFeedbackTask);
        islandPill.animate().cancel();
        islandPill.animate()
                .translationY(-dp(24))
                .scaleX(0.55f)
                .scaleY(0.72f)
                .alpha(0f)
                .setDuration(210)
                .setInterpolator(new DecelerateInterpolator(1.8f))
                .withEndAction(() -> islandPill.setVisibility(View.GONE))
                .start();
    }

    private void showFeedback(String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (islandPill == null) {
            feedbackView.setText(text);
            return;
        }
        String low = text.toLowerCase();
        int accent = Color.parseColor("#38BDF8");
        String glyph = "✦";
        if (low.contains("失败") || low.contains("断开") || low.contains("错误")) {
            accent = Color.parseColor("#F87171");
            glyph = "!";
        } else if (low.contains("同步") || low.contains("已连接") || low.contains("成功") || low.contains("完成")) {
            accent = Color.parseColor("#34D399");
            glyph = "✓";
        } else if (low.contains("媒体") || low.contains("播放") || low.contains("暂停") || low.contains("next")
                || low.contains("prev") || low.contains("静音") || low.contains("音量") || low.contains("曲")) {
            accent = Color.parseColor("#A78BFA");
            glyph = "♪";
        } else if (low.contains("夜间") || low.contains("亮度") || low.contains("锁屏")) {
            accent = Color.parseColor("#FBBF24");
            glyph = "☾";
        }

        islandGlassBg.setAccentColor(accent);
        GradientDrawable icBg = new GradientDrawable();
        icBg.setColor(accent);
        icBg.setCornerRadius(dp(9));
        islandIconView.setBackground(icBg);
        islandIconView.setText(glyph);
        islandTextView.setText(text);

        ui.removeCallbacks(clearFeedbackTask);
        islandPill.animate().cancel();

        boolean alreadyVisible = islandPill.getVisibility() == View.VISIBLE && islandPill.getAlpha() > 0.5f;
        if (alreadyVisible) {
            // Dynamic Island live morph pulse when updating text in-place
            islandPill.setScaleX(0.92f);
            islandPill.setScaleY(0.94f);
            islandPill.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(240)
                    .setInterpolator(new OvershootInterpolator(1.5f))
                    .start();
        } else {
            islandPill.setVisibility(View.VISIBLE);
            islandPill.setAlpha(0f);
            islandPill.setScaleX(0.45f);
            islandPill.setScaleY(0.68f);
            islandPill.setTranslationY(-dp(28));
            islandPill.animate()
                    .translationY(0f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(300)
                    .setInterpolator(new OvershootInterpolator(1.25f))
                    .start();
        }
        islandGlassBg.triggerSheen();
        ui.postDelayed(clearFeedbackTask, 2100);
    }

    private void autoDiscoverAndConnect() {
        titleView.setText("正在局域网自动搜索电脑...");
        DiscoveryClient.discoverAsync(getApplicationContext(), 18192, currentHost, true, hosts -> ui.post(() -> {
            if (isFinishing() || isDestroyed() || replacedByNewInstance) return;
            if (!hosts.isEmpty()) {
                DiscoveryClient.HostOffer first = hosts.get(0);
                saveAndConnect(first.host, first.port);
            } else {
                titleView.setText("未自动发现电脑 · 点右上角「连」");
                renderPlaceholder("未在局域网搜到电脑\n1. 请确认电脑已运行 DroidDeck.exe\n2. 点击右上角「连」输入 IP 或 USB 有线直连");
            }
        }));
    }

    private void saveAndConnect(String host, int port) {
        saveAndConnect(host, port, currentToken);
    }

    private void saveAndConnect(String host, int port, String token) {
        currentHost = host.trim();
        currentPort = port;
        currentToken = token != null ? token.trim() : "";
        // Per-host token bookkeeping: remember which token worked for which server,
        // keyed by "host:port". The global KEY_TOKEN stays as the fallback/default.
        String key = currentHost + ":" + currentPort;
        if (!currentToken.isEmpty()) {
            tokenPrefs.edit().putString(key, currentToken).apply();
        } else {
            String remembered = tokenPrefs.getString(key, "");
            if (!remembered.isEmpty()) currentToken = remembered;
        }
        prefs.edit()
                .putString(KEY_HOST, currentHost)
                .putInt(KEY_PORT, currentPort)
                .putString(KEY_TOKEN, currentToken)
                .apply();
        connectToHost(currentHost, currentPort);
    }

    /** Token for a host we are about to connect to: exact per-host entry first,
     *  then the global default, then empty (server may not require one). */
    private String tokenForHost(String host, int port) {
        String key = host.trim() + ":" + port;
        String perHost = tokenPrefs.getString(key, "");
        if (!perHost.isEmpty()) return perHost;
        return prefs.getString(KEY_TOKEN, "");
    }

    private String getInstanceTag() {
        return instanceTag;
    }

    private String getDeviceDisplayName() {
        String model = Build.MODEL != null ? Build.MODEL.trim() : "";
        String device = Build.DEVICE != null ? Build.DEVICE.trim() : "";
        String lowerModel = model.toLowerCase();
        String lowerDevice = device.toLowerCase();
        if (lowerModel.contains("lx04") || lowerDevice.contains("lx04")) {
            return "小爱触屏音箱 LX04";
        }
        try {
            String custom = Settings.Global.getString(getContentResolver(), Settings.Global.DEVICE_NAME);
            if (custom != null && !custom.trim().isEmpty()) {
                return custom.trim();
            }
        } catch (Exception ignored) {
        }
        String brand = Build.BRAND != null ? Build.BRAND.trim() : "";
        if (!brand.isEmpty() && !model.isEmpty()) {
            if (model.toLowerCase().startsWith(brand.toLowerCase())) {
                return model;
            }
            String capBrand = brand.substring(0, 1).toUpperCase() + brand.substring(1);
            return capBrand + " " + model;
        }
        return !model.isEmpty() ? model : "安卓设备";
    }

    private void connectToHost(String host, int port) {
        ui.removeCallbacks(reconnectTask);
        final int gen = ++wsGen;
        if (ws != null) {
            ws.close();
            ws = null;
        }
        connected = false;
        statusDot.setTextColor(Color.parseColor("#F59E0B"));
        titleView.setText("正在连接 " + host + ":" + port + " ...");

        SimpleWebSocket.Listener wsListener = new SimpleWebSocket.Listener() {
            @Override
            public void onOpen() {
                ui.post(() -> {
                    if (gen != wsGen) return;
                    connected = true;
                    ui.removeCallbacks(offlineWeatherTask);
                    ui.removeCallbacks(offlineAgentsTask);
                    statusDot.setTextColor(Color.parseColor("#22C55E"));
                    try {
                        JSONObject hello = new JSONObject();
                        hello.put("type", "hello");
                        hello.put("device", getDeviceDisplayName());
                        hello.put("model", Build.MODEL != null ? Build.MODEL : "");
                        hello.put("android", "Android " + (Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : ""));
                        DisplayMetrics dm = getResources().getDisplayMetrics();
                        hello.put("screen", dm.widthPixels + "×" + dm.heightPixels);
                        hello.put("instance", getInstanceTag());
                        hello.put("apps", buildDeviceAppsJson());
                        ws.sendText(hello.toString());
                    } catch (Exception ignored) {
                    }
                });
            }

            @Override
            public void onMessage(String text) {
                ui.post(() -> {
                    if (gen != wsGen) return;
                    handleServerMessage(text);
                });
            }

            @Override
            public void onClose(String reason) {
                ui.post(() -> {
                    if (gen != wsGen) return;   // a newer connection owns the UI now
                    connected = false;
                    statusDot.setTextColor(Color.parseColor("#EF4444"));
                    boolean authFailed = reason != null && reason.contains("令牌") || reason != null && reason.contains("401");
                    titleView.setText(authFailed
                            ? "需要配对令牌 · 点右上角「连」重新连接"
                            : "已断开 (" + host + ") · 3秒后重连");
                    ui.removeCallbacks(reconnectTask);
                    if (!authFailed) ui.postDelayed(reconnectTask, 3000);
                    ui.removeCallbacks(offlineWeatherTask);
                    ui.postDelayed(offlineWeatherTask, 5000L);
                    ui.removeCallbacks(offlineAgentsTask);
                    ui.postDelayed(offlineAgentsTask, 6000L);
                });
            }
        };
        ws = new SimpleWebSocket(host, port, "/ws", currentToken, wsListener);
        ws.connect();
    }

    private void handleServerMessage(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            String type = obj.optString("type");
            if ("init".equals(type)) {
                serverName = obj.optString("serverName", "电脑");
                kioskMode = obj.optBoolean("kiosk", kioskMode);
                persistKioskMode(kioskMode);
                handleOfflineAgentSync(obj.optJSONObject("offlineAgentSync"));
                loadIconsFromJson(obj.optJSONObject("icons"));
                deckConfig = DeckModels.DeckConfig.fromJson(obj.optJSONObject("deck"));
                persistDeckConfig(obj.optJSONObject("deck"));
                latestMetrics = DeckModels.Metrics.fromJson(obj.optJSONObject("metrics"));
                persistLiveSnapshot(obj.optJSONObject("metrics"));
                applyKeepScreenOn();
                renderCurrentView();
            } else if ("config".equals(type)) {
                kioskMode = obj.optBoolean("kiosk", kioskMode);
                persistKioskMode(kioskMode);
                handleOfflineAgentSync(obj.optJSONObject("offlineAgentSync"));
                loadIconsFromJson(obj.optJSONObject("icons"));
                deckConfig = DeckModels.DeckConfig.fromJson(obj.optJSONObject("deck"));
                persistDeckConfig(obj.optJSONObject("deck"));
                applyKeepScreenOn();
                renderCurrentView();
                showFeedback("仪表盘已同步");
            } else if ("switch_page".equals(type)) {
                String targetId = obj.optString("pageId", "");
                String appName = obj.optString("app", "");
                if (!fullscreenMediaMode && !targetId.isEmpty() && deckConfig.pages != null) {
                    for (int i = 0; i < deckConfig.pages.size(); i++) {
                        if (targetId.equals(deckConfig.pages.get(i).id)) {
                            if (i != currentPageIndex) {
                                currentPageIndex = i;
                                renderCurrentView();
                                if (!appName.isEmpty()) {
                                    showFeedback("自动切页 · " + appName);
                                }
                            }
                            break;
                        }
                    }
                }
            } else if ("open_folder".equals(type)) {
                String targetId = obj.optString("pageId", "");
                if (!targetId.isEmpty() && deckConfig.pages != null) {
                    for (int i = 0; i < deckConfig.pages.size(); i++) {
                        if (targetId.equals(deckConfig.pages.get(i).id)) {
                            folderStack.add(currentPageIndex);
                            currentPageIndex = i;
                            fullscreenMediaMode = false;
                            flipClockMode = false;
                            renderCurrentView();
                            break;
                        }
                    }
                }
            } else if ("client_action".equals(type)) {
                String val = obj.optString("value", "");
                if ("fullscreen_media".equals(val)) {
                    flipClockMode = false;
                    if (!fullscreenMediaMode) {
                        fullscreenMediaMode = true;
                        renderCurrentView();
                    }
                } else if ("exit_fullscreen".equals(val)) {
                    if (fullscreenMediaMode) {
                        fullscreenMediaMode = false;
                        renderCurrentView();
                    }
                } else if ("flip_clock".equals(val)) {
                    fullscreenMediaMode = false;
                    flipClockMode = true;
                    renderCurrentView();
                }
            } else if ("notification".equals(type)) {
                showNotificationBanner(
                        obj.optString("app", "系统通知"),
                        obj.optString("badge", "通"),
                        obj.optString("color", "#38BDF8"),
                        obj.optString("title", ""),
                        obj.optString("body", ""),
                        obj.optString("time", ""),
                        obj.optInt("duration", 6)
                );
            } else if ("metrics".equals(type)) {
                latestMetrics = DeckModels.Metrics.fromJson(obj.optJSONObject("metrics"));
                persistLiveSnapshot(obj.optJSONObject("metrics"));
                refreshLiveMetrics();
            } else if ("lyric_tick".equals(type)) {
                if (latestMetrics.media != null) {
                    latestMetrics.media.hasLyrics = obj.optBoolean("has_lyrics", latestMetrics.media.hasLyrics);
                    latestMetrics.media.lyricPrev = obj.optString("lyric_prev", "");
                    latestMetrics.media.lyric = obj.optString("lyric", latestMetrics.media.lyric);
                    latestMetrics.media.lyricNext = obj.optString("lyric_next", "");
                    latestMetrics.media.lyricNext2 = obj.optString("lyric_next2", "");
                    latestMetrics.media.progress = obj.optInt("progress", latestMetrics.media.progress);
                    latestMetrics.media.posText = obj.optString("pos_text", latestMetrics.media.posText);
                    latestMetrics.media.durText = obj.optString("dur_text", latestMetrics.media.durText);
                    latestMetrics.media.isPlaying = obj.optBoolean("is_playing", latestMetrics.media.isPlaying);
                    refreshLiveMetrics();
                }
            } else if ("media_cover".equals(type)) {
                String cid = obj.optString("cover_id", "");
                String b64 = obj.optString("cover_b64", "");
                if (!cid.isEmpty() && !cid.equals(currentCoverId) && !b64.isEmpty()) {
                    try {
                        byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inPreferredConfig = Bitmap.Config.RGB_565;
                        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                        if (bmp != null) {
                            Bitmap old = currentCoverBitmap;
                            currentCoverBitmap = bmp;
                            currentCoverId = cid;
                            refreshLiveMetrics();
                            if (old != null && old != bmp && !old.isRecycled()) {
                                for (MediaBinding mb : mediaBindings) {
                                    if (mb.coverView != null) mb.coverView.setBitmap(bmp);
                                    if (mb.videoThumbView != null) mb.videoThumbView.setBitmap(bmp);
                                }
                                old.recycle();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            } else if ("ack".equals(type)) {
                showFeedback(obj.optString("message", "已执行"));
            }
        } catch (Exception ignored) {
        }
    }

    private void loadIconsFromJson(JSONObject iconsObj) {
        if (iconsObj == null) return;
        Set<String> activeKeys = new HashSet<>();
        Iterator<String> it = iconsObj.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key == null || key.isEmpty()) continue;
            activeKeys.add(key);
            if (customIcons.containsKey(key)) continue;
            String b64 = iconsObj.optString(key, "");
            if (b64.isEmpty()) continue;
            try {
                byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp != null) {
                    customIcons.put(key, bmp);
                }
            } catch (Exception ignored) {
            }
        }
        customIcons.keySet().retainAll(activeKeys);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE) {
            for (MediaBinding mb : mediaBindings) {
                if (mb.coverView != null) mb.coverView.setBitmap(null);
                if (mb.videoThumbView != null) mb.videoThumbView.setBitmap(null);
            }
            if (currentCoverBitmap != null && !currentCoverBitmap.isRecycled()) {
                currentCoverBitmap.recycle();
            }
            currentCoverBitmap = null;
            currentCoverId = "";
            if (!appDrawerMode) {
                localAppIcons.clear();
            }
        }
    }

    private void applyKeepScreenOn() {
        if (deckConfig.keepScreenOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void clearBindings() {
        sparkBindings.clear();
        clockBindings.clear();
        volBindings.clear();
        overviewBindings.clear();
        monitorBindings.clear();
        mediaBindings.clear();
        mediaSourcePills.clear();
        weatherBindings.clear();
        pomoBindings.clear();
        ringBindings.clear();
        agentBindings.clear();
        pcSwitchBindings.clear();
        pcSwitchGen++;
        ui.removeCallbacks(pcSwitchProbeTask);
        flipHourView = null;
        flipMinView = null;
        flipMetaView = null;
    }

    private void renderPlaceholder(String text) {
        gridHost.removeAllViews();
        clearBindings();
        // Cold start / no server yet: still render the dashboard shell so the app looks
        // like the real UI (bento grid + widgets from the cached/empty config) instead of
        // a bare "connect me" screen. A subtle hint row is layered on top.
        renderBentoPage();
        TextView hint = new TextView(this);
        hint.setText(text);
        hint.setTextColor(Color.parseColor("#88A1A1AA"));
        hint.setTextSize(10.5f);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(8), dp(4), dp(8), dp(4));
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hlp.bottomMargin = dp(10);
        gridHost.addView(hint, hlp);
    }

    private GradientDrawable cardBg(int color, int radiusDp, boolean withBorder) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        if (withBorder) {
            gd.setStroke(1, Color.parseColor("#1AFFFFFF"));
        }
        return gd;
    }

    private void attachKickTap(BentoWidgets.TactileMediaButton v, float kickDpX, Runnable onTap) {
        v.setOnClickListener(view -> {
            v.triggerRipple();
            view.animate().cancel();
            view.animate()
                    .translationX(dp(Math.round(kickDpX)))
                    .scaleX(0.88f)
                    .scaleY(0.88f)
                    .setDuration(75)
                    .withEndAction(() ->
                            view.animate()
                                    .translationX(0f)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setInterpolator(new OvershootInterpolator(2.4f))
                                    .setDuration(210)
                                    .start()
                    ).start();
            onTap.run();
        });
    }

    private void attachSpringTap(View v, Runnable onTap) {
        v.setOnClickListener(view -> {
            view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(75).withEndAction(() ->
                    view.animate().scaleX(1f).scaleY(1f)
                            .setInterpolator(new OvershootInterpolator(2.2f))
                            .setDuration(180).start()
            ).start();
            onTap.run();
        });
    }

    private int pageCols(DeckModels.PageItem p) {
        return (p != null && p.cols > 0) ? p.cols : Math.max(1, deckConfig.cols);
    }

    private int pageRows(DeckModels.PageItem p) {
        return (p != null && p.rows > 0) ? p.rows : Math.max(1, deckConfig.rows);
    }

    /** Local skeleton page used before any server config arrives. */
    private void seedDefaultPage() {
        // Never connected to any PC (no cached dashboard): minimal single page so the
        // app is still usable — media card + clock + apps + connect tile.
        DeckModels.PageItem page = new DeckModels.PageItem();
        page.id = "local_home";
        page.name = "主页";
        page.cols = 4;
        page.rows = 2;

        DeckModels.ButtonItem media = new DeckModels.ButtonItem();
        media.id = "local_media";
        media.row = 0; media.col = 0; media.rowSpan = 2; media.colSpan = 2;
        media.type = "media_card"; media.label = "媒体控制";
        media.icon = "play"; media.color = "#16161A";
        page.buttons.add(media);

        DeckModels.ButtonItem clock = new DeckModels.ButtonItem();
        clock.id = "local_clock";
        clock.row = 0; clock.col = 2; clock.rowSpan = 1; clock.colSpan = 2;
        clock.type = "clock_card"; clock.label = "时钟";
        clock.icon = "clock"; clock.color = "#16161A";
        page.buttons.add(clock);

        DeckModels.ButtonItem connect = new DeckModels.ButtonItem();
        connect.id = "local_connect";
        connect.row = 1; connect.col = 2; connect.rowSpan = 1; connect.colSpan = 1;
        connect.type = "app_launcher"; connect.label = "连接电脑";
        connect.icon = "globe"; connect.color = "#2563EB";
        connect.appPackage = "local:connect";
        page.buttons.add(connect);

        DeckModels.ButtonItem appsEntry = new DeckModels.ButtonItem();
        appsEntry.id = "local_apps";
        appsEntry.row = 1; appsEntry.col = 3; appsEntry.rowSpan = 1; appsEntry.colSpan = 1;
        appsEntry.type = "app_launcher"; appsEntry.label = "应用";
        appsEntry.icon = "apps"; appsEntry.color = "#18181C";
        page.buttons.add(appsEntry);

        deckConfig.pages.add(page);
        currentPageIndex = 0;
    }

    private void renderBentoPage() {
        gridHost.removeAllViews();
        clearBindings();
        if (deckConfig.pages.isEmpty()) {
            seedDefaultPage();
        }
        if (currentPageIndex >= deckConfig.pages.size()) {
            currentPageIndex = 0;
        }
        DeckModels.PageItem page = deckConfig.pages.get(currentPageIndex);
        int pCols = pageCols(page);
        int pRows = pageRows(page);
        boolean bigTile = pCols <= 4 && pRows <= 2;
        int gapPx = dp(bigTile ? 10 : 7);
        titleView.setText(serverName + " · " + page.name + " (" + (currentPageIndex + 1) + "/" + deckConfig.pages.size() + ")");

        BentoWidgets.BentoLayout bento = new BentoWidgets.BentoLayout(this, pCols, pRows, gapPx);
        bento.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bento.setAlpha(0f);
        bento.animate().alpha(1f).setDuration(200).start();

        FrameLayout dragOverlay = new FrameLayout(this);
        dragOverlay.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        for (DeckModels.ButtonItem b : page.buttons) {
            View card = buildWidgetCard(b, bigTile);
            BentoWidgets.BentoLayout.LayoutParams lp = new BentoWidgets.BentoLayout.LayoutParams(
                    b.row, b.col, b.rowSpan, b.colSpan);
            bento.addView(card, lp);
            if (!"volume_slider".equals(b.type)) {
                attachTouchLongPressDrag(card, b, page, bento, dragOverlay, pCols, pRows, gapPx);
            }
        }

        gridHost.addView(bento);
        gridHost.addView(dragOverlay);
        refreshLiveMetrics();
    }

    private static class DropEval {
        String mode = "same"; // same | move | swap | invalid
        DeckModels.ButtonItem swapTarget = null;
        int otherNewRow = 0;
        int otherNewCol = 0;
    }

    private boolean rectsOverlap(int r1, int c1, int rs1, int cs1, int r2, int c2, int rs2, int cs2) {
        return !(r1 + rs1 <= r2 || r2 + rs2 <= r1 || c1 + cs1 <= c2 || c2 + cs2 <= c1);
    }

    private DropEval evaluateDrop(DeckModels.PageItem page, DeckModels.ButtonItem dragItem, int targetRow, int targetCol) {
        DropEval res = new DropEval();
        int pCols = pageCols(page);
        int pRows = pageRows(page);
        int rs = Math.max(1, dragItem.rowSpan);
        int cs = Math.max(1, dragItem.colSpan);
        if (targetRow == dragItem.row && targetCol == dragItem.col) {
            res.mode = "same";
            return res;
        }
        List<DeckModels.ButtonItem> hits = new ArrayList<>();
        for (DeckModels.ButtonItem o : page.buttons) {
            if (o == dragItem || (o.id != null && o.id.equals(dragItem.id))) continue;
            if (rectsOverlap(targetRow, targetCol, rs, cs, o.row, o.col, Math.max(1, o.rowSpan), Math.max(1, o.colSpan))) {
                hits.add(o);
            }
        }
        if (hits.isEmpty()) {
            res.mode = "move";
            return res;
        }
        if (hits.size() == 1) {
            DeckModels.ButtonItem other = hits.get(0);
            int ors = Math.max(1, other.rowSpan);
            int ocs = Math.max(1, other.colSpan);
            if (ors == rs && ocs == cs) {
                res.mode = "swap";
                res.swapTarget = other;
                res.otherNewRow = dragItem.row;
                res.otherNewCol = dragItem.col;
                return res;
            }
            if (dragItem.row + ors <= pRows && dragItem.col + ocs <= pCols) {
                boolean collides = rectsOverlap(dragItem.row, dragItem.col, ors, ocs, targetRow, targetCol, rs, cs);
                if (!collides) {
                    for (DeckModels.ButtonItem o : page.buttons) {
                        if (o == dragItem || o == other) continue;
                        if (rectsOverlap(dragItem.row, dragItem.col, ors, ocs, o.row, o.col, Math.max(1, o.rowSpan), Math.max(1, o.colSpan))) {
                            collides = true;
                            break;
                        }
                    }
                }
                if (!collides) {
                    res.mode = "swap";
                    res.swapTarget = other;
                    res.otherNewRow = dragItem.row;
                    res.otherNewCol = dragItem.col;
                    return res;
                }
            }
        }
        res.mode = "invalid";
        return res;
    }

    private void attachTouchLongPressDrag(
            View card,
            DeckModels.ButtonItem item,
            DeckModels.PageItem page,
            BentoWidgets.BentoLayout bento,
            FrameLayout dragOverlay,
            int pCols,
            int pRows,
            int gap) {
        final int slop = dp(12);
        card.setClickable(true);
        final boolean[] active = new boolean[]{false};
        final float[] downRaw = new float[2];
        final float[] downLocal = new float[2];
        final int[] targetPos = new int[]{item.row, item.col};
        final DropEval[] lastEval = new DropEval[]{new DropEval()};
        final View[] dropBoxRef = new View[1];
        final TextView[] ghostRef = new TextView[1];
        final TextView[] trashZoneRef = new TextView[1];
        final boolean[] overTrash = new boolean[]{false};
        final int[] bentoLoc = new int[2];

        final Runnable startDragTask = () -> {
            active[0] = true;
            isDraggingWidget = true;
            overTrash[0] = false;
            card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            card.setAlpha(0.32f);
            card.setScaleX(0.94f);
            card.setScaleY(0.94f);
            bento.getLocationOnScreen(bentoLoc);

            View dropBox = new View(MainActivity.this);
            GradientDrawable dbg = new GradientDrawable();
            dbg.setColor(Color.parseColor("#2A38BDF8"));
            dbg.setCornerRadius(dp(16));
            dbg.setStroke(dp(2), Color.parseColor("#38BDF8"));
            dropBox.setBackground(dbg);
            dragOverlay.addView(dropBox);
            dropBoxRef[0] = dropBox;

            TextView trashZone = new TextView(MainActivity.this);
            trashZone.setText("🗑 拖到此处删除组件");
            trashZone.setTextColor(Color.WHITE);
            trashZone.setTextSize(11.5f);
            trashZone.setTypeface(Typeface.DEFAULT_BOLD);
            trashZone.setGravity(Gravity.CENTER);
            GradientDrawable tbg = new GradientDrawable();
            tbg.setColor(Color.parseColor("#CCDC2626"));
            tbg.setCornerRadius(dp(14));
            tbg.setStroke(dp(1), Color.parseColor("#88FFFFFF"));
            trashZone.setBackground(tbg);
            trashZone.setElevation(dp(10));
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(dp(180), dp(34));
            tlp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            tlp.topMargin = dp(4);
            dragOverlay.addView(trashZone, tlp);
            trashZoneRef[0] = trashZone;

            TextView ghost = new TextView(MainActivity.this);
            ghost.setText(item.label != null && !item.label.isEmpty() ? item.label : "移动中");
            ghost.setTextColor(Color.WHITE);
            ghost.setTextSize(12);
            ghost.setTypeface(Typeface.DEFAULT_BOLD);
            ghost.setGravity(Gravity.CENTER);
            GradientDrawable gbg = new GradientDrawable();
            gbg.setColor(safeColor(item.color, "#27272A"));
            gbg.setCornerRadius(dp(16));
            gbg.setStroke(dp(2), Color.parseColor("#38BDF8"));
            ghost.setBackground(gbg);
            ghost.setAlpha(0.92f);
            ghost.setElevation(dp(8));
            FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(card.getWidth(), card.getHeight());
            glp.leftMargin = card.getLeft();
            glp.topMargin = card.getTop();
            dragOverlay.addView(ghost, glp);
            ghostRef[0] = ghost;

            int rs = Math.max(1, item.rowSpan);
            int cs = Math.max(1, item.colSpan);
            float cellW = (bento.getWidth() - gap * (pCols - 1)) / (float) pCols;
            float cellH = (bento.getHeight() - gap * (pRows - 1)) / (float) pRows;
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                    Math.round(cellW * cs + gap * (cs - 1)),
                    Math.round(cellH * rs + gap * (rs - 1)));
            dlp.leftMargin = Math.round(item.col * (cellW + gap));
            dlp.topMargin = Math.round(item.row * (cellH + gap));
            dropBox.setLayoutParams(dlp);
        };

        card.setOnTouchListener((v, ev) -> {
            int act = ev.getActionMasked();
            if (act == MotionEvent.ACTION_DOWN) {
                active[0] = false;
                downRaw[0] = ev.getRawX();
                downRaw[1] = ev.getRawY();
                downLocal[0] = ev.getX();
                downLocal[1] = ev.getY();
                targetPos[0] = item.row;
                targetPos[1] = item.col;
                lastEval[0] = new DropEval();
                ui.postDelayed(startDragTask, 300);
                return false;
            } else if (act == MotionEvent.ACTION_MOVE) {
                if (!active[0]) {
                    if (Math.hypot(ev.getRawX() - downRaw[0], ev.getRawY() - downRaw[1]) > slop) {
                        ui.removeCallbacks(startDragTask);
                    }
                    return false;
                }
                int rs = Math.max(1, item.rowSpan);
                int cs = Math.max(1, item.colSpan);
                float relX = ev.getRawX() - bentoLoc[0];
                float relY = ev.getRawY() - bentoLoc[1];
                if (ghostRef[0] != null) {
                    FrameLayout.LayoutParams glp = (FrameLayout.LayoutParams) ghostRef[0].getLayoutParams();
                    glp.leftMargin = Math.round(relX - downLocal[0]);
                    glp.topMargin = Math.round(relY - downLocal[1]);
                    ghostRef[0].setLayoutParams(glp);
                }
                // Check if finger is over the top trash zone
                boolean inTrash = relY <= dp(44) && Math.abs(relX - bento.getWidth() * 0.5f) <= dp(105);
                overTrash[0] = inTrash;
                if (trashZoneRef[0] != null) {
                    trashZoneRef[0].setScaleX(inTrash ? 1.08f : 1f);
                    trashZoneRef[0].setScaleY(inTrash ? 1.08f : 1f);
                    trashZoneRef[0].setText(inTrash ? "🗑 松手删除该组件" : "🗑 拖到此处删除组件");
                }
                if (dropBoxRef[0] != null) {
                    dropBoxRef[0].setVisibility(inTrash ? View.INVISIBLE : View.VISIBLE);
                }
                if (inTrash) {
                    return true;
                }
                float cellW = (bento.getWidth() - gap * (pCols - 1)) / (float) pCols;
                float cellH = (bento.getHeight() - gap * (pRows - 1)) / (float) pRows;
                float centerX = (relX - downLocal[0]) + card.getWidth() * 0.5f;
                float centerY = (relY - downLocal[1]) + card.getHeight() * 0.5f;
                int col = Math.round(centerX / (cellW + gap) - cs * 0.5f);
                int row = Math.round(centerY / (cellH + gap) - rs * 0.5f);
                col = Math.max(0, Math.min(pCols - cs, col));
                row = Math.max(0, Math.min(pRows - rs, row));
                targetPos[0] = row;
                targetPos[1] = col;
                DropEval eval = evaluateDrop(page, item, row, col);
                lastEval[0] = eval;
                if (dropBoxRef[0] != null) {
                    FrameLayout.LayoutParams dlp = (FrameLayout.LayoutParams) dropBoxRef[0].getLayoutParams();
                    dlp.leftMargin = Math.round(col * (cellW + gap));
                    dlp.topMargin = Math.round(row * (cellH + gap));
                    dropBoxRef[0].setLayoutParams(dlp);
                    GradientDrawable dbg = (GradientDrawable) dropBoxRef[0].getBackground();
                    if ("swap".equals(eval.mode)) {
                        dbg.setColor(Color.parseColor("#33A855F7"));
                        dbg.setStroke(dp(2), Color.parseColor("#C084FC"));
                    } else if ("invalid".equals(eval.mode)) {
                        dbg.setColor(Color.parseColor("#33EF4444"));
                        dbg.setStroke(dp(2), Color.parseColor("#F87171"));
                    } else {
                        dbg.setColor(Color.parseColor("#2A38BDF8"));
                        dbg.setStroke(dp(2), Color.parseColor("#38BDF8"));
                    }
                }
                return true;
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                ui.removeCallbacks(startDragTask);
                if (!active[0]) {
                    return false;
                }
                active[0] = false;
                isDraggingWidget = false;
                card.setAlpha(1f);
                card.setScaleX(1f);
                card.setScaleY(1f);
                dragOverlay.removeAllViews();
                dropBoxRef[0] = null;
                ghostRef[0] = null;
                trashZoneRef[0] = null;

                if (act == MotionEvent.ACTION_UP) {
                    if (overTrash[0]) {
                        overTrash[0] = false;
                        page.buttons.remove(item);
                        renderBentoPage();
                        showFeedback("已删除 · " + (item.label != null ? item.label : "组件"));
                        sendDeleteWidget(page.id, item.id);
                        return true;
                    }
                    DropEval res = lastEval[0];
                    if ("move".equals(res.mode)) {
                        item.row = targetPos[0];
                        item.col = targetPos[1];
                        renderBentoPage();
                        showFeedback("已移动位置");
                        sendMoveWidget(page.id, item.id, item.row, item.col, "", 0, 0);
                    } else if ("swap".equals(res.mode) && res.swapTarget != null) {
                        res.swapTarget.row = res.otherNewRow;
                        res.swapTarget.col = res.otherNewCol;
                        item.row = targetPos[0];
                        item.col = targetPos[1];
                        renderBentoPage();
                        showFeedback("已交换位置");
                        sendMoveWidget(page.id, item.id, item.row, item.col,
                                res.swapTarget.id, res.otherNewRow, res.otherNewCol);
                    } else if ("invalid".equals(res.mode)) {
                        showFeedback("空间不足无法放置");
                    }
                }
                return true;
            }
            return false;
        });
    }

    private void sendDeleteWidget(String pageId, String buttonId) {
        if (!connected || ws == null) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "delete_widget");
            msg.put("pageId", pageId);
            msg.put("buttonId", buttonId);
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private void sendMoveWidget(String pageId, String buttonId, int targetRow, int targetCol,
                                String swapButtonId, int swapRow, int swapCol) {
        if (!connected || ws == null) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "move_widget");
            msg.put("pageId", pageId);
            msg.put("buttonId", buttonId);
            msg.put("targetRow", targetRow);
            msg.put("targetCol", targetCol);
            if (swapButtonId != null && !swapButtonId.isEmpty()) {
                msg.put("swapButtonId", swapButtonId);
                msg.put("swapRow", swapRow);
                msg.put("swapCol", swapCol);
            }
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private int resolveFullscreenStyle() {
        DeckModels.MediaState ms = latestMetrics != null ? latestMetrics.media : null;
        boolean isVideo = ms != null && "video".equals(ms.mediaType);
        if (fsManualOverride) return fullscreenStyle;
        if (isVideo) return 3;
        return fullscreenStyle == 3 ? 0 : fullscreenStyle;
    }

    private void cycleFullscreenStyle() {
        int cur = resolveFullscreenStyle();
        fsManualOverride = true;
        fullscreenStyle = (cur + 1) % FS_STYLE_NAMES.length;
        if (fullscreenStyle != 3) {
            prefs.edit().putInt(KEY_FS_STYLE, fullscreenStyle).apply();
            DeckModels.MediaState ms = latestMetrics != null ? latestMetrics.media : null;
            if (ms != null && "video".equals(ms.mediaType)) {
                sendMediaCmd("force_lyrics");
            }
        }
        renderFullscreenMediaPage();
    }

    private TextView makeMediaSourcePill(boolean large) {
        TextView pill = new TextView(this);
        pill.setText("电脑");
        pill.setTextColor(Color.WHITE);
        pill.setTextSize(large ? 11.5f : 10.5f);
        pill.setTypeface(Typeface.DEFAULT_BOLD);
        pill.setGravity(Gravity.CENTER);
        pill.setMinimumHeight(dp(large ? 32 : 28));
        pill.setMinimumWidth(dp(large ? 56 : 48));
        pill.setPadding(dp(large ? 12 : 10), dp(large ? 5 : 4), dp(large ? 12 : 10), dp(large ? 5 : 4));
        pill.setBackground(cardBg(Color.parseColor("#2AFFFFFF"), large ? 14 : 12, true));
        attachSpringTap(pill, () -> {
            if (!connected) {
                showFeedback("当前离线 · 仅本机音频可用");
                return;
            }
            if (shouldUseLocalMedia()) {
                mediaSourceMode = "pc";
                localOptimisticPlaying = null;
                showFeedback("已切换为电脑媒体");
            } else {
                mediaSourceMode = "local";
                showFeedback("已切换为本机音频");
            }
            refreshLiveMetrics();
        });
        mediaSourcePills.add(pill);
        return pill;
    }

    private LinearLayout buildFullscreenRightActions() {
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        TextView srcPill = makeMediaSourcePill(true);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(8);
        actions.addView(srcPill, slp);

        TextView styleBtn = new TextView(this);
        styleBtn.setText("❖ " + FS_STYLE_NAMES[activeFullscreenStyle % FS_STYLE_NAMES.length]);
        styleBtn.setTextColor(Color.parseColor("#F4F4F5"));
        styleBtn.setTextSize(10.5f);
        styleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        styleBtn.setGravity(Gravity.CENTER);
        styleBtn.setBackground(cardBg(Color.parseColor("#24FFFFFF"), 12, true));
        styleBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        attachSpringTap(styleBtn, this::cycleFullscreenStyle);
        actions.addView(styleBtn);

        BentoWidgets.VectorIconView foldBtn = new BentoWidgets.VectorIconView(this, "fold", Color.WHITE);
        foldBtn.setBackground(cardBg(Color.parseColor("#24FFFFFF"), 10, true));
        foldBtn.setPadding(dp(7), dp(7), dp(7), dp(7));
        attachSpringTap(foldBtn, this::foldFullscreenBack);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(dp(30), dp(30));
        flp.leftMargin = dp(8);
        actions.addView(foldBtn, flp);
        return actions;
    }

    private LinearLayout buildGlassControlDock(boolean compact, BentoWidgets.MorphPlayButton[] outPlayBtn) {
        LinearLayout glassDock = new LinearLayout(this);
        glassDock.setOrientation(LinearLayout.HORIZONTAL);
        glassDock.setGravity(Gravity.CENTER);
        glassDock.setBackground(cardBg(Color.parseColor("#1AFFFFFF"), compact ? 22 : 26, true));
        glassDock.setPadding(dp(compact ? 8 : 10), dp(compact ? 3 : 4), dp(compact ? 8 : 10), dp(compact ? 3 : 4));

        int sideSize = dp(compact ? 34 : 40);
        int playSize = dp(compact ? 42 : 50);

        BentoWidgets.TactileMediaButton prevBtn = new BentoWidgets.TactileMediaButton(this, "prev", Color.WHITE);
        attachKickTap(prevBtn, -5f, () -> sendMediaCmd("prev"));
        glassDock.addView(prevBtn, new LinearLayout.LayoutParams(sideSize, sideSize));

        BentoWidgets.MorphPlayButton playBtn = new BentoWidgets.MorphPlayButton(this);
        attachSpringTap(playBtn, () -> sendMediaCmd("play_pause"));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(playSize, playSize);
        playLp.leftMargin = dp(compact ? 8 : 10);
        playLp.rightMargin = dp(compact ? 8 : 10);
        glassDock.addView(playBtn, playLp);
        outPlayBtn[0] = playBtn;

        BentoWidgets.TactileMediaButton nextBtn = new BentoWidgets.TactileMediaButton(this, "next", Color.WHITE);
        attachKickTap(nextBtn, 5f, () -> sendMediaCmd("next"));
        glassDock.addView(nextBtn, new LinearLayout.LayoutParams(sideSize, sideSize));
        return glassDock;
    }

    private void renderFullscreenMediaPage() {
        gridHost.removeAllViews();
        clearBindings();
        activeFullscreenStyle = resolveFullscreenStyle();

        if (activeFullscreenStyle == 3) {
            renderFullscreenVideoMode();
        } else if (activeFullscreenStyle == 1) {
            renderFullscreenAppleLyrics();
        } else if (activeFullscreenStyle == 2) {
            renderFullscreenPosterMode();
        } else {
            renderFullscreenVinylMode();
        }
    }

    /** Style 3: Cinema Video Remote Mode (16:9 widescreen preview + seek/fullscreen controls) */
    private void renderFullscreenVideoMode() {
        FrameLayout wrapper = new FrameLayout(this);
        wrapper.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wrapper.setAlpha(0f);
        wrapper.animate().alpha(1f).setDuration(220).start();

        BentoWidgets.PosterBackdropView posterBackdrop = new BentoWidgets.PosterBackdropView(this);
        wrapper.addView(posterBackdrop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(14), dp(20), dp(14));
        card.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top row: Video source badge + style/fold actions
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout badge = new LinearLayout(this);
        badge.setOrientation(LinearLayout.HORIZONTAL);
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setBackground(cardBg(Color.parseColor("#24FFFFFF"), 14, true));
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));

        BentoWidgets.EqualizerBarsView eqView = new BentoWidgets.EqualizerBarsView(this, Color.parseColor("#38BDF8"));
        badge.addView(eqView, new LinearLayout.LayoutParams(dp(14), dp(11)));

        TextView appTv = new TextView(this);
        appTv.setText("🎬 视频播放");
        appTv.setTextColor(Color.WHITE);
        appTv.setTextSize(11);
        appTv.setTypeface(Typeface.DEFAULT_BOLD);
        appTv.setPadding(dp(6), 0, 0, 0);
        badge.addView(appTv);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topRow.addView(badge, blp);

        View topSpacer = new View(this);
        topRow.addView(topSpacer, new LinearLayout.LayoutParams(0, 1, 1f));
        topRow.addView(buildFullscreenRightActions());
        card.addView(topRow);

        // Middle row: 16:9 widescreen preview frame + 2-line video title + timecode
        LinearLayout midRow = new LinearLayout(this);
        midRow.setOrientation(LinearLayout.HORIZONTAL);
        midRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        midLp.topMargin = dp(8);
        midLp.bottomMargin = dp(8);
        card.addView(midRow, midLp);

        BentoWidgets.RoundedThumbView thumbView = new BentoWidgets.RoundedThumbView(this, dp(12));
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(dp(208), dp(117));
        thumbLp.rightMargin = dp(16);
        midRow.addView(thumbView, thumbLp);

        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        infoCol.setGravity(Gravity.CENTER_VERTICAL);
        infoCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleTv = new TextView(this);
        titleTv.setText("未播放视频");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(17);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleTv.setShadowLayer(8f, 0f, 2f, Color.parseColor("#88000000"));
        infoCol.addView(titleTv);

        TextView artistTv = new TextView(this);
        artistTv.setText("");
        artistTv.setTextColor(Color.parseColor("#CBD5E1"));
        artistTv.setTextSize(11.5f);
        artistTv.setSingleLine(true);
        artistTv.setEllipsize(TextUtils.TruncateAt.END);
        artistTv.setPadding(0, dp(5), 0, 0);
        infoCol.addView(artistTv);

        TextView timeTv = new TextView(this);
        timeTv.setText("00:00");
        timeTv.setTextColor(Color.parseColor("#7DD3FC"));
        timeTv.setTextSize(12);
        timeTv.setTypeface(Typeface.DEFAULT_BOLD);
        timeTv.setPadding(0, dp(6), 0, 0);
        infoCol.addView(timeTv);

        midRow.addView(infoCol);

        // Progress bar
        FrameLayout progWrap = new FrameLayout(this);
        progWrap.setBackground(cardBg(Color.parseColor("#2EFFFFFF"), 3, false));
        View progFill = new View(this);
        progFill.setBackground(cardBg(Color.WHITE, 3, false));
        progWrap.addView(progFill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        pLp.bottomMargin = dp(10);
        card.addView(progWrap, pLp);

        // Cinema Remote Control Dock: Seek Back / Play-Pause / Seek Fwd + Mute + Fullscreen
        LinearLayout botRow = new LinearLayout(this);
        botRow.setOrientation(LinearLayout.HORIZONTAL);
        botRow.setGravity(Gravity.CENTER);

        LinearLayout glassDock = new LinearLayout(this);
        glassDock.setOrientation(LinearLayout.HORIZONTAL);
        glassDock.setGravity(Gravity.CENTER);
        glassDock.setBackground(cardBg(Color.parseColor("#1EFFFFFF"), 24, true));
        glassDock.setPadding(dp(10), dp(4), dp(10), dp(4));

        BentoWidgets.TactileMediaButton backBtn = new BentoWidgets.TactileMediaButton(this, "seek_back", Color.WHITE);
        attachKickTap(backBtn, -5f, () -> sendMediaCmd("seek_back"));
        glassDock.addView(backBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));

        BentoWidgets.MorphPlayButton playBtn = new BentoWidgets.MorphPlayButton(this);
        attachSpringTap(playBtn, () -> sendMediaCmd("play_pause"));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(dp(46), dp(46));
        playLp.leftMargin = dp(10);
        playLp.rightMargin = dp(10);
        glassDock.addView(playBtn, playLp);

        BentoWidgets.TactileMediaButton fwdBtn = new BentoWidgets.TactileMediaButton(this, "seek_fwd", Color.WHITE);
        attachKickTap(fwdBtn, 5f, () -> sendMediaCmd("seek_fwd"));
        glassDock.addView(fwdBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));
        botRow.addView(glassDock);

        BentoWidgets.TactileMediaButton muteBtn = new BentoWidgets.TactileMediaButton(this, "mute", Color.WHITE);
        muteBtn.setBackground(cardBg(Color.parseColor("#20FFFFFF"), 22, true));
        attachKickTap(muteBtn, -3f, () -> sendMediaCmd("mute"));
        LinearLayout.LayoutParams muteLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        muteLp.leftMargin = dp(12);
        botRow.addView(muteBtn, muteLp);

        BentoWidgets.TactileMediaButton fsBtn = new BentoWidgets.TactileMediaButton(this, "fullscreen", Color.WHITE);
        fsBtn.setBackground(cardBg(Color.parseColor("#20FFFFFF"), 22, true));
        attachSpringTap(fsBtn, () -> sendMediaCmd("toggle_fullscreen"));
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        fsLp.leftMargin = dp(10);
        botRow.addView(fsBtn, fsLp);

        card.addView(botRow);
        wrapper.addView(card);

        MediaBinding bind = new MediaBinding();
        bind.card = card;
        bind.appView = appTv;
        bind.titleView = titleTv;
        bind.artistView = artistTv;
        bind.timeView = timeTv;
        bind.videoThumbView = thumbView;
        bind.posterBackdrop = posterBackdrop;
        bind.eqView = eqView;
        bind.playBtn = playBtn;
        bind.progFill = progFill;
        bind.isFullscreen = true;
        bind.style = 3;
        mediaBindings.add(bind);

        gridHost.addView(wrapper);
        refreshLiveMetrics();
    }

    /** Style 0: Classic Bencho Vinyl Sleeve + 3-line lyrics + glass dock */
    private void renderFullscreenVinylMode() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(fullscreenGradientBg(Color.parseColor("#3B3044")));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        card.setScaleX(0.58f);
        card.setScaleY(0.58f);
        card.setAlpha(0.2f);
        card.post(() -> {
            card.setPivotX(card.getWidth() * 0.16f);
            card.setPivotY(card.getHeight() * 0.25f);
            card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setInterpolator(new OvershootInterpolator(0.85f))
                    .setDuration(300).start();
        });

        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(dp(196), ViewGroup.LayoutParams.WRAP_CONTENT);
        leftLp.rightMargin = dp(16);
        leftCol.setLayoutParams(leftLp);

        BentoWidgets.VinylSleeveView coverView = new BentoWidgets.VinylSleeveView(this, dp(18));
        leftCol.addView(coverView, new LinearLayout.LayoutParams(dp(192), dp(156)));

        LinearLayout appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER);
        appRow.setBackground(cardBg(Color.parseColor("#24FFFFFF"), 12, true));
        appRow.setPadding(dp(8), dp(3), dp(10), dp(3));
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        appLp.topMargin = dp(10);
        appRow.setLayoutParams(appLp);

        BentoWidgets.EqualizerBarsView eqView = new BentoWidgets.EqualizerBarsView(this, Color.parseColor("#FB7185"));
        appRow.addView(eqView, new LinearLayout.LayoutParams(dp(14), dp(12)));

        TextView appTv = new TextView(this);
        appTv.setText("媒体播放");
        appTv.setTextColor(Color.parseColor("#F4F4F5"));
        appTv.setTextSize(10.5f);
        appTv.setTypeface(Typeface.DEFAULT_BOLD);
        appTv.setPadding(dp(6), 0, 0, 0);
        appRow.addView(appTv);
        leftCol.addView(appRow);
        card.addView(leftCol);

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.TOP);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titleCol.setPadding(0, 0, dp(8), 0);

        TextView titleTv = new TextView(this);
        titleTv.setText("未播放媒体");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(17);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        enableMarquee(titleTv);
        titleCol.addView(titleTv);

        TextView artistTv = new TextView(this);
        artistTv.setText("打开音乐或视频即可同步显示");
        artistTv.setTextColor(Color.parseColor("#B8B8C2"));
        artistTv.setTextSize(11);
        artistTv.setSingleLine(true);
        artistTv.setEllipsize(TextUtils.TruncateAt.END);
        artistTv.setPadding(0, dp(2), 0, 0);
        titleCol.addView(artistTv);
        headRow.addView(titleCol);
        headRow.addView(buildFullscreenRightActions());
        rightCol.addView(headRow);

        LinearLayout lyricBox = new LinearLayout(this);
        lyricBox.setOrientation(LinearLayout.VERTICAL);
        lyricBox.setGravity(Gravity.CENTER_VERTICAL);
        lyricBox.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView lyricPrev = new TextView(this);
        lyricPrev.setText("");
        lyricPrev.setTextColor(Color.parseColor("#55E4E4E7"));
        lyricPrev.setTextSize(11.5f);
        lyricPrev.setSingleLine(true);
        lyricPrev.setEllipsize(TextUtils.TruncateAt.END);
        lyricPrev.setPadding(0, 0, 0, dp(4));
        lyricBox.addView(lyricPrev);

        TextView lyricCur = new TextView(this);
        lyricCur.setText("暂无同步歌词");
        lyricCur.setTextColor(Color.WHITE);
        lyricCur.setTextSize(20);
        lyricCur.setTypeface(Typeface.DEFAULT_BOLD);
        lyricCur.setShadowLayer(8f, 0f, 2f, Color.parseColor("#55000000"));
        lyricCur.setMaxLines(2);
        lyricCur.setEllipsize(TextUtils.TruncateAt.END);
        lyricBox.addView(lyricCur);

        TextView lyricNext = new TextView(this);
        lyricNext.setText("");
        lyricNext.setTextColor(Color.parseColor("#99E4E4E7"));
        lyricNext.setTextSize(12.5f);
        lyricNext.setMaxLines(2);
        lyricNext.setEllipsize(TextUtils.TruncateAt.END);
        lyricNext.setPadding(0, dp(5), 0, 0);
        lyricBox.addView(lyricNext);
        rightCol.addView(lyricBox);

        FrameLayout progWrap = new FrameLayout(this);
        progWrap.setBackground(cardBg(Color.parseColor("#2AFFFFFF"), 4, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        pLp.bottomMargin = dp(10);
        View progFill = new View(this);
        progFill.setBackground(cardBg(Color.WHITE, 4, false));
        progWrap.addView(progFill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        rightCol.addView(progWrap, pLp);

        LinearLayout dockWrap = new LinearLayout(this);
        dockWrap.setOrientation(LinearLayout.HORIZONTAL);
        dockWrap.setGravity(Gravity.CENTER_VERTICAL);
        BentoWidgets.MorphPlayButton[] playHolder = new BentoWidgets.MorphPlayButton[1];
        dockWrap.addView(buildGlassControlDock(false, playHolder));
        dockWrap.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        BentoWidgets.TactileMediaButton muteBtn = new BentoWidgets.TactileMediaButton(this, "mute", Color.parseColor("#E4E4E7"));
        muteBtn.setBackground(cardBg(Color.parseColor("#18FFFFFF"), 20, true));
        attachKickTap(muteBtn, -3f, () -> sendMediaCmd("mute"));
        dockWrap.addView(muteBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        rightCol.addView(dockWrap);
        card.addView(rightCol);

        MediaBinding bind = new MediaBinding();
        bind.card = card;
        bind.appView = appTv;
        bind.titleView = titleTv;
        bind.artistView = artistTv;
        bind.lyricPrevView = lyricPrev;
        bind.lyricView = lyricCur;
        bind.lyricNextView = lyricNext;
        bind.coverView = coverView;
        bind.eqView = eqView;
        bind.playBtn = playHolder[0];
        bind.progFill = progFill;
        bind.isFullscreen = true;
        bind.style = 0;
        mediaBindings.add(bind);
        gridHost.addView(card);
        refreshLiveMetrics();
    }

    /** Style 1: Apple Music inspired immersive 4-line full-width scrolling lyrics */
    private void renderFullscreenAppleLyrics() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(fullscreenGradientBg(Color.parseColor("#3B3044")));
        card.setPadding(dp(22), dp(14), dp(22), dp(14));
        card.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setAlpha(0f);
        card.animate().alpha(1f).setDuration(240).start();

        // Compact top track header
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        BentoWidgets.VinylSleeveView miniCover = new BentoWidgets.VinylSleeveView(this, dp(8));
        topRow.addView(miniCover, new LinearLayout.LayoutParams(dp(44), dp(36)));

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        metaCol.setPadding(dp(8), 0, dp(8), 0);
        metaCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView titleTv = new TextView(this);
        titleTv.setText("未播放媒体");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(14);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        enableMarquee(titleTv);
        metaCol.addView(titleTv);

        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        BentoWidgets.EqualizerBarsView eqView = new BentoWidgets.EqualizerBarsView(this, Color.parseColor("#FB7185"));
        subRow.addView(eqView, new LinearLayout.LayoutParams(dp(12), dp(10)));
        TextView artistTv = new TextView(this);
        artistTv.setText("打开音乐即可同步");
        artistTv.setTextColor(Color.parseColor("#B8B8C2"));
        artistTv.setTextSize(10.5f);
        artistTv.setSingleLine(true);
        artistTv.setEllipsize(TextUtils.TruncateAt.END);
        artistTv.setPadding(dp(6), 0, 0, 0);
        subRow.addView(artistTv);
        metaCol.addView(subRow);
        topRow.addView(metaCol);
        topRow.addView(buildFullscreenRightActions());
        card.addView(topRow);

        // Dominant centered 4-line scrolling lyrics stage (larger typography)
        LinearLayout stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        stage.setGravity(Gravity.CENTER);
        stage.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView lPrev = new TextView(this);
        lPrev.setText("");
        lPrev.setTextColor(Color.parseColor("#55E4E4E7"));
        lPrev.setTextSize(15);
        lPrev.setTypeface(Typeface.DEFAULT_BOLD);
        lPrev.setGravity(Gravity.CENTER);
        lPrev.setSingleLine(true);
        lPrev.setEllipsize(TextUtils.TruncateAt.END);
        lPrev.setPadding(0, 0, 0, dp(6));
        stage.addView(lPrev);

        TextView lCur = new TextView(this);
        lCur.setText("暂无同步歌词");
        lCur.setTextColor(Color.WHITE);
        lCur.setTextSize(29);
        lCur.setTypeface(Typeface.DEFAULT_BOLD);
        lCur.setGravity(Gravity.CENTER);
        lCur.setShadowLayer(14f, 0f, 3f, Color.parseColor("#77000000"));
        lCur.setMaxLines(2);
        lCur.setLineSpacing(dp(2), 1.0f);
        lCur.setEllipsize(TextUtils.TruncateAt.END);
        stage.addView(lCur);

        TextView lNext = new TextView(this);
        lNext.setText("");
        lNext.setTextColor(Color.parseColor("#99E4E4E7"));
        lNext.setTextSize(17);
        lNext.setTypeface(Typeface.DEFAULT_BOLD);
        lNext.setGravity(Gravity.CENTER);
        lNext.setSingleLine(true);
        lNext.setEllipsize(TextUtils.TruncateAt.END);
        lNext.setPadding(0, dp(7), 0, 0);
        stage.addView(lNext);

        TextView lNext2 = new TextView(this);
        lNext2.setText("");
        lNext2.setTextColor(Color.parseColor("#44E4E4E7"));
        lNext2.setTextSize(14);
        lNext2.setGravity(Gravity.CENTER);
        lNext2.setSingleLine(true);
        lNext2.setEllipsize(TextUtils.TruncateAt.END);
        lNext2.setPadding(0, dp(5), 0, 0);
        stage.addView(lNext2);
        card.addView(stage);

        // Bottom sleek progress + centered compact dock
        FrameLayout progWrap = new FrameLayout(this);
        progWrap.setBackground(cardBg(Color.parseColor("#26FFFFFF"), 4, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        pLp.bottomMargin = dp(8);
        View progFill = new View(this);
        progFill.setBackground(cardBg(Color.WHITE, 4, false));
        progWrap.addView(progFill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(progWrap, pLp);

        LinearLayout botRow = new LinearLayout(this);
        botRow.setOrientation(LinearLayout.HORIZONTAL);
        botRow.setGravity(Gravity.CENTER);
        BentoWidgets.MorphPlayButton[] playHolder = new BentoWidgets.MorphPlayButton[1];
        botRow.addView(buildGlassControlDock(true, playHolder));
        card.addView(botRow);

        MediaBinding bind = new MediaBinding();
        bind.card = card;
        bind.titleView = titleTv;
        bind.artistView = artistTv;
        bind.lyricPrevView = lPrev;
        bind.lyricView = lCur;
        bind.lyricNextView = lNext;
        bind.lyricNext2View = lNext2;
        bind.coverView = miniCover;
        bind.eqView = eqView;
        bind.playBtn = playHolder[0];
        bind.progFill = progFill;
        bind.isFullscreen = true;
        bind.style = 1;
        mediaBindings.add(bind);
        gridHost.addView(card);
        refreshLiveMetrics();
    }

    /** Style 2: Full-bleed Album Poster backdrop + centered giant quote lyrics */
    private void renderFullscreenPosterMode() {
        FrameLayout wrapper = new FrameLayout(this);
        wrapper.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wrapper.setAlpha(0f);
        wrapper.animate().alpha(1f).setDuration(240).start();

        BentoWidgets.PosterBackdropView posterBackdrop = new BentoWidgets.PosterBackdropView(this);
        wrapper.addView(posterBackdrop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(14), dp(24), dp(14));
        card.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        BentoWidgets.EqualizerBarsView eqView = new BentoWidgets.EqualizerBarsView(this, Color.parseColor("#FB7185"));
        topRow.addView(eqView, new LinearLayout.LayoutParams(dp(14), dp(12)));

        TextView titleTv = new TextView(this);
        titleTv.setText("未播放媒体");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(13);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setShadowLayer(6f, 0f, 1f, Color.parseColor("#88000000"));
        enableMarquee(titleTv);
        titleTv.setPadding(dp(8), 0, dp(8), 0);
        titleTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(titleTv);

        topRow.addView(buildFullscreenRightActions());
        card.addView(topRow);

        // Centered giant quote lyric over album art poster
        LinearLayout centerStage = new LinearLayout(this);
        centerStage.setOrientation(LinearLayout.VERTICAL);
        centerStage.setGravity(Gravity.CENTER);
        centerStage.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView lCur = new TextView(this);
        lCur.setText("暂无同步歌词");
        lCur.setTextColor(Color.WHITE);
        lCur.setTextSize(29);
        lCur.setTypeface(Typeface.DEFAULT_BOLD);
        lCur.setGravity(Gravity.CENTER);
        lCur.setShadowLayer(16f, 0f, 4f, Color.parseColor("#AA000000"));
        lCur.setMaxLines(2);
        lCur.setLineSpacing(dp(3), 1.0f);
        lCur.setEllipsize(TextUtils.TruncateAt.END);
        centerStage.addView(lCur);

        TextView lNext = new TextView(this);
        lNext.setText("");
        lNext.setTextColor(Color.parseColor("#B8F4F4F5"));
        lNext.setTextSize(15);
        lNext.setGravity(Gravity.CENTER);
        lNext.setShadowLayer(8f, 0f, 2f, Color.parseColor("#88000000"));
        lNext.setSingleLine(true);
        lNext.setEllipsize(TextUtils.TruncateAt.END);
        lNext.setPadding(0, dp(10), 0, 0);
        centerStage.addView(lNext);

        TextView artistTv = new TextView(this);
        artistTv.setText("");
        artistTv.setTextColor(Color.parseColor("#99E4E4E7"));
        artistTv.setTextSize(11.5f);
        artistTv.setGravity(Gravity.CENTER);
        artistTv.setPadding(0, dp(8), 0, 0);
        centerStage.addView(artistTv);
        card.addView(centerStage);

        FrameLayout progWrap = new FrameLayout(this);
        progWrap.setBackground(cardBg(Color.parseColor("#38FFFFFF"), 4, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        pLp.bottomMargin = dp(8);
        View progFill = new View(this);
        progFill.setBackground(cardBg(Color.WHITE, 4, false));
        progWrap.addView(progFill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(progWrap, pLp);

        LinearLayout botRow = new LinearLayout(this);
        botRow.setOrientation(LinearLayout.HORIZONTAL);
        botRow.setGravity(Gravity.CENTER);
        BentoWidgets.MorphPlayButton[] playHolder = new BentoWidgets.MorphPlayButton[1];
        botRow.addView(buildGlassControlDock(true, playHolder));
        card.addView(botRow);

        wrapper.addView(card);

        MediaBinding bind = new MediaBinding();
        bind.card = card;
        bind.posterBackdrop = posterBackdrop;
        bind.titleView = titleTv;
        bind.artistView = artistTv;
        bind.lyricView = lCur;
        bind.lyricNextView = lNext;
        bind.eqView = eqView;
        bind.playBtn = playHolder[0];
        bind.progFill = progFill;
        bind.isFullscreen = true;
        bind.style = 2;
        mediaBindings.add(bind);
        gridHost.addView(wrapper);
        refreshLiveMetrics();
    }

    private View buildWidgetCard(DeckModels.ButtonItem b, boolean bigTile) {
        String type = b.type != null ? b.type : "action";
        if ("media_card".equals(type)) return buildMediaCard(b);
        if ("sparkline".equals(type)) return buildSparklineCard(b);
        if ("clock_card".equals(type)) return buildClockCard(b);
        if ("volume_slider".equals(type)) return buildVolumeCard(b);
        if ("system_overview".equals(type)) return buildOverviewCard(b);
        if ("weather_card".equals(type)) return buildWeatherCard(b);
        if ("pomodoro_card".equals(type)) return buildPomodoroCard(b);
        if ("system_rings".equals(type)) return buildRingGridCard(b, false);
        if ("agent_balance".equals(type)) return buildAgentBalanceCard(b);
        if ("monitor".equals(type)) return buildSimpleMonitorCard(b);
        if ("app_launcher".equals(type)) return buildAppLauncherCard(b);
        if ("pc_switch".equals(type)) return buildPcSwitchCard(b);
        return buildActionTile(b, bigTile);
    }

    private FrameLayout buildFlipDigitCard(TextView[] outTv) {
        FrameLayout box = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#202028"), Color.parseColor("#16161C"), Color.parseColor("#1A1A22")});
        bg.setCornerRadius(dp(18));
        bg.setStroke(1, Color.parseColor("#1FFFFFFF"));
        box.setBackground(bg);

        TextView tv = new TextView(this);
        tv.setText("00");
        tv.setTextColor(Color.parseColor("#F4F4F5"));
        tv.setTextSize(78);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        box.addView(tv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        outTv[0] = tv;

        // Mechanical split-flap hinge line
        View hinge = new View(this);
        hinge.setBackgroundColor(Color.parseColor("#B8000000"));
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2));
        hlp.gravity = Gravity.CENTER_VERTICAL;
        box.addView(hinge, hlp);
        return box;
    }

    private void renderFlipClockPage() {
        gridHost.removeAllViews();
        clearBindings();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#09090B"));
        root.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout pair = new LinearLayout(this);
        pair.setOrientation(LinearLayout.HORIZONTAL);
        pair.setGravity(Gravity.CENTER);

        TextView[] hhHolder = new TextView[1];
        FrameLayout hhCard = buildFlipDigitCard(hhHolder);
        pair.addView(hhCard, new LinearLayout.LayoutParams(dp(168), dp(164)));

        TextView colon = new TextView(this);
        colon.setText(":");
        colon.setTextColor(Color.parseColor("#66FFFFFF"));
        colon.setTextSize(54);
        colon.setTypeface(Typeface.DEFAULT_BOLD);
        colon.setPadding(dp(12), 0, dp(12), dp(8));
        pair.addView(colon);

        TextView[] mmHolder = new TextView[1];
        FrameLayout mmCard = buildFlipDigitCard(mmHolder);
        pair.addView(mmCard, new LinearLayout.LayoutParams(dp(168), dp(164)));
        root.addView(pair);

        TextView meta = new TextView(this);
        meta.setTextColor(Color.parseColor("#A1A1AA"));
        meta.setTextSize(13);
        meta.setTypeface(Typeface.DEFAULT_BOLD);
        meta.setGravity(Gravity.CENTER);
        meta.setBackground(cardBg(Color.parseColor("#14FFFFFF"), 18, true));
        meta.setPadding(dp(16), dp(6), dp(16), dp(6));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(18);
        root.addView(meta, mlp);

        TextView hint = new TextView(this);
        hint.setText("轻触屏幕任意处返回仪表盘");
        hint.setTextColor(Color.parseColor("#44FFFFFF"));
        hint.setTextSize(10);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(10);
        root.addView(hint, hlp);

        root.setOnClickListener(v -> {
            flipClockMode = false;
            renderCurrentView();
        });

        flipHourView = hhHolder[0];
        flipMinView = mmHolder[0];
        flipMetaView = meta;
        gridHost.addView(root);
        refreshLiveMetrics();
    }

    /**
     * From Uiverse.io by Vosoone - https://uiverse.io/Vosoone/afraid-fish-87
     * MIT License, Copyright (c) Vosoone (Vosoone)
     */
    private View buildWeatherCard(DeckModels.ButtonItem b) {
        FrameLayout wrapper = new FrameLayout(this);

        BentoWidgets.WeatherBackdropView backdrop = new BentoWidgets.WeatherBackdropView(this, dp(16));
        wrapper.addView(backdrop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Pixel temperature top-left
        BentoWidgets.PixelTempView pixelTemp = new BentoWidgets.PixelTempView(this);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(140), dp(46));
        tlp.leftMargin = dp(12);
        tlp.topMargin = dp(10);
        card.addView(pixelTemp, tlp);

        // Status row: pixel sun icon + city & condition
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(12);
        slp.rightMargin = dp(12);
        slp.topMargin = dp(5);
        BentoWidgets.VectorIconView sunIco = new BentoWidgets.VectorIconView(this, "sun", Color.WHITE);
        statusRow.addView(sunIco, new LinearLayout.LayoutParams(dp(19), dp(19)));

        TextView statusTv = new TextView(this);
        statusTv.setText("离线 · 暂无天气");
        statusTv.setTextColor(Color.WHITE);
        statusTv.setTextSize(12.5f);
        statusTv.setTypeface(Typeface.DEFAULT_BOLD);
        statusTv.setMaxLines(2);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        statusTv.setShadowLayer(3f, 2f, 2f, Color.parseColor("#44000000"));
        statusTv.setPadding(dp(5), 0, 0, 0);
        statusRow.addView(statusTv);
        card.addView(statusRow, slp);

        View spacer = new View(this);
        card.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        // Bottom frosted-glass 3-day forecast strip
        LinearLayout daysRow = new LinearLayout(this);
        daysRow.setOrientation(LinearLayout.HORIZONTAL);
        daysRow.setGravity(Gravity.CENTER);
        if (b.rowSpan >= 2) {
            GradientDrawable fbg = new GradientDrawable();
            fbg.setColor(Color.parseColor("#2AFFFFFF"));
            fbg.setCornerRadii(new float[]{0, 0, 0, 0, dp(16), dp(16), dp(16), dp(16)});
            fbg.setStroke(1, Color.parseColor("#44FFFFFF"));
            daysRow.setBackground(fbg);
            daysRow.setPadding(dp(10), dp(7), dp(10), dp(7));
        } else {
            daysRow.setVisibility(View.GONE);
        }
        card.addView(daysRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        wrapper.addView(card);

        WeatherBinding bind = new WeatherBinding();
        bind.backdrop = backdrop;
        bind.pixelTempView = pixelTemp;
        bind.statusIconView = sunIco;
        bind.statusView = statusTv;
        bind.daysContainer = daysRow;
        bind.showDays = b.rowSpan >= 2;
        weatherBindings.add(bind);
        return wrapper;
    }

    private View buildPomodoroCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.parseColor("#2B1822"), Color.parseColor("#18161D")});
        bg.setCornerRadius(dp(16));
        bg.setStroke(1, Color.parseColor("#26FB7185"));
        card.setBackground(bg);
        card.setPadding(dp(10), dp(7), dp(10), dp(7));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("🍅 " + (b.label.isEmpty() ? "番茄专注" : b.label));
        title.setTextColor(Color.parseColor("#FDA4AF"));
        title.setTextSize(10.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(title);

        TextView resetBtn = new TextView(this);
        resetBtn.setText("重置");
        resetBtn.setTextColor(Color.WHITE);
        resetBtn.setTextSize(9.5f);
        resetBtn.setBackground(cardBg(Color.parseColor("#24FFFFFF"), 7, true));
        resetBtn.setPadding(dp(7), dp(2), dp(7), dp(2));
        attachSpringTap(resetBtn, () -> sendPomodoroCmd("reset"));
        top.addView(resetBtn);
        card.addView(top);

        TextView timeTv = new TextView(this);
        timeTv.setText("25:00");
        timeTv.setTextColor(Color.WHITE);
        timeTv.setTextSize(25);
        timeTv.setTypeface(Typeface.DEFAULT_BOLD);
        timeTv.setGravity(Gravity.CENTER);
        card.addView(timeTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView stTv = new TextView(this);
        stTv.setText("点击开始专注");
        stTv.setTextColor(Color.parseColor("#FDA4AF"));
        stTv.setTextSize(9.5f);
        stTv.setGravity(Gravity.CENTER);
        card.addView(stTv);

        BentoWidgets.GradientBarView bar = new BentoWidgets.GradientBarView(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
        blp.topMargin = dp(4);
        card.addView(bar, blp);

        timeTv.setSingleLine(true);
        timeTv.setIncludeFontPadding(false);
        stTv.setSingleLine(true);
        stTv.setEllipsize(TextUtils.TruncateAt.END);
        card.addOnLayoutChangeListener((v, l, topY, r, bot, ol, ot, or2, ob) -> {
            int cw = r - l, ch = bot - topY;
            if (cw <= 0 || ch <= 0 || (cw == (or2 - ol) && ch == (ob - ot))) return;
            float availW = Math.max(dp(24), cw - dp(20));
            float availH = Math.max(dp(24), ch - dp(16));
            float tPx = Math.max(dp(16), Math.min(availH * 0.42f, availW / 3.1f));
            timeTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, tPx);
            float mw = timeTv.getPaint().measureText("25:00");
            if (mw > availW * 0.92f && mw > 0f) {
                tPx = Math.max(dp(14), tPx * (availW * 0.92f / mw));
                timeTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, tPx);
            }
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(10), Math.min(dp(18), availH * 0.13f)));
            stTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(9), Math.min(dp(15), availH * 0.11f)));
        });

        attachSpringTap(card, () -> sendPomodoroCmd("toggle"));

        PomoBinding bind = new PomoBinding();
        bind.timeView = timeTv;
        bind.statusView = stTv;
        bind.barView = bar;
        pomoBindings.add(bind);
        if (!connected) renderLocalPomodoro();
        return card;
    }

    private View buildRingGridCard(DeckModels.ButtonItem b, boolean isBattery) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(cardBg(Color.parseColor("#141417"), 16, true));
        card.setPadding(dp(6), dp(5), dp(6), dp(5));

        int cSpan = Math.max(1, b.colSpan);
        int rSpan = Math.max(1, b.rowSpan);
        int maxSlots = Math.min(6, cSpan * rSpan);

        RingCardBinding bind = new RingCardBinding();
        bind.isBattery = isBattery;
        bind.button = b;
        bind.maxSlots = maxSlots;

        int idx = 0;
        for (int r = 0; r < rSpan; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            for (int c = 0; c < cSpan && idx < maxSlots; c++, idx++) {
                BentoWidgets.CircularRingView rv = new BentoWidgets.CircularRingView(this);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                row.addView(rv, clp);
                bind.rings.add(rv);
            }
            card.addView(row, rlp);
        }

        ringBindings.add(bind);
        return card;
    }

    private View buildAgentBalanceCard(DeckModels.ButtonItem b) {
        int cSpan = Math.max(1, b.colSpan);
        int rSpan = Math.max(1, b.rowSpan);
        String mode = b.agentView != null ? b.agentView : "auto";
        if ("auto".equals(mode)) {
            if (cSpan >= 3 && rSpan >= 2) mode = "full";
            else if (cSpan >= 2 && rSpan >= 2) mode = "chart";
            else if (cSpan >= 3 && rSpan == 1) mode = "chart";
            else mode = "compact";
        }

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int[] gradColors = "chart_only".equals(mode)
                ? new int[]{Color.parseColor("#141C2B"), Color.parseColor("#0C0F17")}
                : ("heatmap_only".equals(mode)
                ? new int[]{Color.parseColor("#131D1A"), Color.parseColor("#0C1012")}
                : new int[]{Color.parseColor("#161922"), Color.parseColor("#0D0F15")});
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, gradColors);
        bg.setCornerRadius(dp(16));
        bg.setStroke(1, Color.parseColor("#24FFFFFF"));
        card.setBackground(bg);
        boolean isShortChart = "chart_only".equals(mode) && rSpan == 1;
        card.setPadding(dp(isShortChart ? 7 : 9), dp(isShortChart ? 5 : 7), dp(isShortChart ? 7 : 9), dp(isShortChart ? 5 : 7));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(this);
        titleTv.setText(b.label.isEmpty() ? ("chart_only".equals(mode) ? "AI 用量曲线" : ("heatmap_only".equals(mode) ? "AI 活跃热力图" : "AI 余额")) : b.label);
        titleTv.setTextColor(Color.parseColor("#CBD5E1"));
        titleTv.setTextSize(isShortChart ? 9.5f : 10.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        top.addView(titleTv);

        TextView todayPill = new TextView(this);
        todayPill.setText("今日 ¥0.00");
        todayPill.setTextColor(Color.parseColor("heatmap_only".equals(mode) ? "#86EFAC" : "#BAE6FD"));
        todayPill.setTextSize(isShortChart ? 8.5f : 9.5f);
        todayPill.setTypeface(Typeface.DEFAULT_BOLD);
        todayPill.setBackground(cardBg(Color.parseColor("heatmap_only".equals(mode) ? "#2622C55E" : "#2638BDF8"), 99, true));
        todayPill.setPadding(dp(6), dp(1), dp(6), dp(1));

        BentoWidgets.NumberFlowView nfView = null;
        TextView subView = null;
        if (isShortChart) {
            float numPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, cSpan == 1 ? 12f : 13.5f, getResources().getDisplayMetrics());
            nfView = new BentoWidgets.NumberFlowView(this, numPx);
            LinearLayout.LayoutParams nflp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nflp.rightMargin = cSpan >= 2 ? dp(4) : 0;
            top.addView(nfView, nflp);
            if (cSpan >= 2) top.addView(todayPill);
            card.addView(top);
        } else {
            if (cSpan >= 2 || !"compact".equals(mode)) {
                top.addView(todayPill);
            }
            card.addView(top);
        }

        if ("balance_only".equals(mode)) {
            float bigSp = (cSpan >= 2 && rSpan >= 2) ? 44f : (cSpan >= 2 ? 32f : 26f);
            float numPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, bigSp, getResources().getDisplayMetrics());
            nfView = new BentoWidgets.NumberFlowView(this, numPx, true);
            card.addView(nfView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            subView = new TextView(this);
            subView.setText("今日消耗 -¥0.00");
            subView.setTextColor(Color.parseColor("#94A3B8"));
            subView.setTextSize(10f);
            subView.setSingleLine(true);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            subView.setGravity(Gravity.CENTER_HORIZONTAL);
            card.addView(subView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else if (!"heatmap_only".equals(mode) && !isShortChart) {
            LinearLayout heroRow = new LinearLayout(this);
            heroRow.setOrientation(LinearLayout.HORIZONTAL);
            heroRow.setGravity(Gravity.BOTTOM);
            float numPx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    (cSpan == 1 && rSpan == 1) ? 16f : 21f,
                    getResources().getDisplayMetrics());
            nfView = new BentoWidgets.NumberFlowView(this, numPx);
            heroRow.addView(nfView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            subView = new TextView(this);
            subView.setText("");
            subView.setTextColor(Color.parseColor("#94A3B8"));
            subView.setTextSize(9.5f);
            subView.setGravity(Gravity.END);
            subView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            heroRow.addView(subView);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = dp(2);
            card.addView(heroRow, hlp);
        }

        BentoWidgets.TremorAreaChartView chartView = null;
        BentoWidgets.ActivityHeatmapView heatmapView = null;

        if (!"compact".equals(mode) && !"balance_only".equals(mode)) {
            LinearLayout vizRow = new LinearLayout(this);
            vizRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            vlp.topMargin = dp(4);
            if ("chart".equals(mode) || "chart_only".equals(mode) || "full".equals(mode)) {
                chartView = new BentoWidgets.TremorAreaChartView(this, Color.parseColor("#38BDF8"));
                chartView.setBackground(cardBg(Color.parseColor("#180F172A"), 10, true));
                chartView.setPadding(dp(4), dp(4), dp(4), dp(4));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if ("full".equals(mode)) clp.rightMargin = dp(6);
                vizRow.addView(chartView, clp);
            }
            if ("heatmap".equals(mode) || "heatmap_only".equals(mode) || "full".equals(mode)) {
                heatmapView = new BentoWidgets.ActivityHeatmapView(this);
                heatmapView.setBackground(cardBg(Color.parseColor("#180F172A"), 10, true));
                heatmapView.setPadding(dp(5), dp(5), dp(5), dp(5));
                vizRow.addView(heatmapView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            }
            card.addView(vizRow, vlp);
        }

        if ("heatmap_only".equals(mode)) {
            subView = new TextView(this);
            subView.setText("近 70 天活跃 0 天");
            subView.setTextColor(Color.parseColor("#94A3B8"));
            subView.setTextSize(9.5f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(3);
            card.addView(subView, slp);
        }

        AgentBinding bind = new AgentBinding();
        bind.button = b;
        bind.resolvedMode = mode;
        bind.cycleIdx = b.agentLink ? sharedAgentCycleIdx : -1;
        bind.titleView = titleTv;
        bind.todayPill = todayPill;
        bind.subView = subView;
        bind.balanceView = nfView;
        bind.chartView = chartView;
        bind.heatmapView = heatmapView;
        // Tap card to cycle through connected AI platforms (linked group or solo depending on agentLink)
        attachSpringTap(card, () -> {
            if (latestMetrics == null || latestMetrics.agents == null) return;
            List<DeckModels.AgentProviderState> provs = latestMetrics.agents.providers;
            if (provs == null || provs.size() <= 1) return;
            String tgt = bind.button.agentTarget != null ? bind.button.agentTarget : "all";
            if (!"all".equals(tgt)) return;
            if (bind.button.agentLink) {
                sharedAgentCycleIdx = (sharedAgentCycleIdx + 1 >= provs.size()) ? -1 : (sharedAgentCycleIdx + 1);
                for (AgentBinding other : agentBindings) {
                    if (other.button.agentLink && "all".equals(other.button.agentTarget != null ? other.button.agentTarget : "all")) {
                        other.cycleIdx = sharedAgentCycleIdx;
                    }
                }
            } else {
                bind.cycleIdx = (bind.cycleIdx + 1 >= provs.size()) ? -1 : (bind.cycleIdx + 1);
            }
            refreshLiveMetrics();
        });
        agentBindings.add(bind);
        return card;
    }

    private int batteryRingColor(int pct, boolean charging) {
        if (charging) return Color.parseColor("#38BDF8");
        if (pct >= 60) return Color.parseColor("#38BDF8");
        if (pct >= 35) return Color.parseColor("#FACC15");
        if (pct >= 20) return Color.parseColor("#FB923C");
        return Color.parseColor("#EF4444");
    }

    private int systemRingColor(String key, int pct) {
        if ("battery".equals(key)) {
            if (pct >= 50) return Color.parseColor("#22C55E");
            if (pct >= 25) return Color.parseColor("#FACC15");
            return Color.parseColor("#EF4444");
        }
        if (pct >= 90) return Color.parseColor("#EF4444");
        if (pct >= 75) return Color.parseColor("#F59E0B");
        return Color.parseColor("#38BDF8");
    }

    private GradientDrawable mediaGradientBg(int tintColor) {
        GradientDrawable gd = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{tintColor, Color.parseColor("#23232C"), Color.parseColor("#16161C")});
        gd.setCornerRadius(dp(16));
        gd.setStroke(1, Color.parseColor("#22FFFFFF"));
        return gd;
    }

    private GradientDrawable fullscreenGradientBg(int tintColor) {
        return new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{tintColor, Color.parseColor("#1D1D24"), Color.parseColor("#0B0B0F")});
    }

    private View buildMediaCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(mediaGradientBg(Color.parseColor("#3B3044")));
        card.setPadding(dp(10), dp(8), dp(10), dp(7));

        // Top row: Live equalizer bars + source app name
        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        BentoWidgets.EqualizerBarsView eqView = new BentoWidgets.EqualizerBarsView(this, Color.parseColor("#FB7185"));
        topRow.addView(eqView, new LinearLayout.LayoutParams(dp(13), dp(11)));

        TextView appTv = new TextView(this);
        appTv.setText(b.label.isEmpty() ? "媒体控制" : b.label);
        appTv.setTextColor(Color.parseColor("#E4E4E7"));
        appTv.setTextSize(10.5f);
        appTv.setTypeface(Typeface.DEFAULT_BOLD);
        appTv.setPadding(dp(5), 0, 0, 0);
        appTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topRow.addView(appTv);

        TextView srcPill = makeMediaSourcePill(false);
        topRow.addView(srcPill);
        card.addView(topRow);

        // Middle row: Left (Title + Artist + Lyric) | Right (Bencho VinylSleeveView)
        LinearLayout midRow = new LinearLayout(this);
        midRow.setOrientation(LinearLayout.HORIZONTAL);
        midRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        midLp.topMargin = dp(3);
        card.addView(midRow, midLp);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        metaCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        metaCol.setPadding(0, 0, dp(6), 0);

        TextView titleTv = new TextView(this);
        titleTv.setText("未播放媒体");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(12.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        enableMarquee(titleTv);
        metaCol.addView(titleTv);

        TextView artistTv = new TextView(this);
        artistTv.setText("打开音乐即可同步");
        artistTv.setTextColor(Color.parseColor("#D4D4D8"));
        artistTv.setTextSize(9.5f);
        artistTv.setSingleLine(true);
        artistTv.setEllipsize(TextUtils.TruncateAt.END);
        artistTv.setPadding(0, dp(1), 0, 0);
        metaCol.addView(artistTv);

        TextView lyricTv = new TextView(this);
        lyricTv.setText("暂无同步歌词");
        lyricTv.setTextColor(Color.parseColor("#7DD3FC"));
        lyricTv.setTextSize(9.5f);
        lyricTv.setSingleLine(true);
        lyricTv.setEllipsize(TextUtils.TruncateAt.END);
        lyricTv.setPadding(0, dp(3), 0, 0);
        metaCol.addView(lyricTv);

        // Tap metadata or vinyl sleeve to jump smoothly to the fullscreen lyrics page
        attachSpringTap(metaCol, () -> {
            if (!isCurrentPageLyrics()) toggleFullscreenMedia();
        });
        midRow.addView(metaCol);

        BentoWidgets.VinylSleeveView coverView = new BentoWidgets.VinylSleeveView(this, dp(8));
        attachSpringTap(coverView, () -> {
            if (!isCurrentPageLyrics()) toggleFullscreenMedia();
        });
        midRow.addView(coverView, new LinearLayout.LayoutParams(dp(56), dp(46)));

        // Bottom Bencho mini frosted glass dock with morphing Play/Pause & directional kick
        LinearLayout ctrlDock = new LinearLayout(this);
        ctrlDock.setOrientation(LinearLayout.HORIZONTAL);
        ctrlDock.setGravity(Gravity.CENTER);
        ctrlDock.setBackground(cardBg(Color.parseColor("#1AFFFFFF"), 18, true));
        ctrlDock.setPadding(dp(6), dp(2), dp(6), dp(2));
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        ctrlLp.gravity = Gravity.CENTER_HORIZONTAL;
        ctrlLp.topMargin = dp(2);
        card.addView(ctrlDock, ctrlLp);

        BentoWidgets.TactileMediaButton prevBtn = new BentoWidgets.TactileMediaButton(this, "prev", Color.WHITE);
        attachKickTap(prevBtn, -3f, () -> sendMediaCmd("prev"));
        ctrlDock.addView(prevBtn, new LinearLayout.LayoutParams(dp(28), dp(28)));

        BentoWidgets.MorphPlayButton playBtn = new BentoWidgets.MorphPlayButton(this);
        attachSpringTap(playBtn, () -> sendMediaCmd("play_pause"));
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        playLp.leftMargin = dp(6);
        playLp.rightMargin = dp(6);
        ctrlDock.addView(playBtn, playLp);

        BentoWidgets.TactileMediaButton nextBtn = new BentoWidgets.TactileMediaButton(this, "next", Color.WHITE);
        attachKickTap(nextBtn, 3f, () -> sendMediaCmd("next"));
        ctrlDock.addView(nextBtn, new LinearLayout.LayoutParams(dp(28), dp(28)));

        // Thin progress bar
        FrameLayout progWrap = new FrameLayout(this);
        progWrap.setBackground(cardBg(Color.parseColor("#2AFFFFFF"), 3, false));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3));
        pLp.topMargin = dp(4);
        View progFill = new View(this);
        progFill.setBackground(cardBg(Color.WHITE, 3, false));
        progWrap.addView(progFill, new FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        card.addView(progWrap, pLp);

        MediaBinding bind = new MediaBinding();
        bind.card = card;
        bind.appView = appTv;
        bind.sourcePill = srcPill;
        bind.titleView = titleTv;
        bind.artistView = artistTv;
        bind.lyricView = lyricTv;
        bind.coverView = coverView;
        bind.eqView = eqView;
        bind.playBtn = playBtn;
        bind.progFill = progFill;
        mediaBindings.add(bind);
        return card;
    }

    private View buildSparklineCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(safeColor(b.color, "#16161A"), 16, true));
        card.setPadding(dp(10), dp(8), dp(10), dp(4));
        card.setClipToOutline(true);

        TextView label = new TextView(this);
        label.setText(b.label.isEmpty() ? "CPU" : b.label);
        label.setTextColor(Color.parseColor("#A1A1AA"));
        label.setTextSize(11);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(label);

        TextView val = new TextView(this);
        val.setText("--");
        val.setTextColor(Color.WHITE);
        val.setTextSize(20);
        val.setTypeface(Typeface.DEFAULT_BOLD);
        val.setGravity(Gravity.CENTER);
        card.addView(val);

        int accent = safeColor(b.accent, "memory".equals(b.metric) ? "#38BDF8" : "#22C55E");
        BentoWidgets.SparklineView spark = new BentoWidgets.SparklineView(this, accent);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        card.addView(spark, slp);

        val.setSingleLine(true);
        val.setIncludeFontPadding(false);
        card.addOnLayoutChangeListener((v, l, topY, r, bot, ol, ot, or2, ob) -> {
            int cw = r - l, ch = bot - topY;
            if (cw <= 0 || ch <= 0 || (cw == (or2 - ol) && ch == (ob - ot))) return;
            float availW = Math.max(dp(24), cw - dp(20));
            float availH = Math.max(dp(24), ch - dp(12));
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(10), Math.min(dp(18), availH * 0.14f)));
            val.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(16), Math.min(availH * 0.34f, availW / 2.8f)));
        });

        SparkBinding bind = new SparkBinding();
        bind.valView = val;
        bind.sparkView = spark;
        bind.metric = b.metric;
        sparkBindings.add(bind);
        return card;
    }

    private View buildClockCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(8), dp(6), dp(8), dp(6));
        card.setBackground(cardBg(safeColor(b.color, "#16161A"), 16, true));

        TextView t = new TextView(this);
        t.setText(localTimeStr());
        t.setTextColor(Color.WHITE);
        t.setTextSize(23);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.CENTER);
        card.addView(t);

        TextView d = new TextView(this);
        d.setText(localDateStr());
        d.setTextColor(Color.parseColor("#A1A1AA"));
        d.setTextSize(10);
        d.setSingleLine(true);
        d.setEllipsize(TextUtils.TruncateAt.END);
        d.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = dp(4);
        d.setLayoutParams(dLp);
        card.addView(d);

        card.addOnLayoutChangeListener((v, l, top, r, bot, ol, ot, or2, ob) -> {
            int cw = r - l;
            int ch = bot - top;
            if (cw <= 0 || ch <= 0) return;
            if (cw == (or2 - ol) && ch == (ob - ot)) return;
            float availW = Math.max(dp(24), cw - dp(16));
            float availH = Math.max(dp(24), ch - dp(12));

            // Dynamic time font size proportional to actual card box
            float timePx = Math.min(availH * 0.56f, availW / 3.05f);
            timePx = Math.max(dp(16), timePx);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, timePx);
            float measured = t.getPaint().measureText("88:88");
            if (measured > availW * 0.94f && measured > 0f) {
                timePx = timePx * (availW * 0.94f / measured);
                t.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(14), timePx));
            }

            // Dynamic date font size proportional to card box & time size
            float datePx = Math.min(timePx * 0.34f, Math.min(availH * 0.21f, availW / 8.8f));
            datePx = Math.max(dp(9), datePx);
            d.setTextSize(TypedValue.COMPLEX_UNIT_PX, datePx);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) d.getLayoutParams();
            int gap = Math.max(dp(2), Math.min(dp(12), Math.round(availH * 0.055f)));
            if (lp.topMargin != gap) {
                lp.topMargin = gap;
                d.setLayoutParams(lp);
            }
        });

        attachSpringTap(card, () -> toggleFlipClock());

        ClockBinding bind = new ClockBinding();
        bind.timeView = t;
        bind.dateView = d;
        clockBindings.add(bind);
        return card;
    }

    private View buildVolumeCard(DeckModels.ButtonItem b) {
        boolean isHoriz = Math.max(1, b.colSpan) > Math.max(1, b.rowSpan);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(cardBg(Color.parseColor("#141418"), 16, true));
        card.setPadding(dp(isHoriz ? 10 : 7), dp(8), dp(isHoriz ? 10 : 7), dp(8));

        TextView head = new TextView(this);
        head.setText(b.label.isEmpty() ? "音量" : b.label);
        head.setTextColor(Color.parseColor("#A1A1AA"));
        head.setTextSize(11);
        head.setTypeface(Typeface.DEFAULT_BOLD);

        int initialVol = shouldUseLocalVolume()
                ? readLocalMusicVolumePercent()
                : (latestMetrics != null ? (latestMetrics.muted ? 0 : latestMetrics.volume) : 50);
        final TextView num = new TextView(this);
        num.setText(initialVol + "%");
        num.setTextColor(Color.WHITE);
        num.setTextSize(12);
        num.setTypeface(Typeface.DEFAULT_BOLD);
        num.setGravity(Gravity.CENTER);
        num.setBackground(cardBg(Color.parseColor("#14FFFFFF"), 99, true));
        num.setPadding(dp(8), dp(2), dp(8), dp(2));

        final TextView sourcePill = new TextView(this);
        sourcePill.setText("电脑");
        sourcePill.setTextColor(Color.WHITE);
        sourcePill.setTextSize(9.5f);
        sourcePill.setTypeface(Typeface.DEFAULT_BOLD);
        sourcePill.setGravity(Gravity.CENTER);
        sourcePill.setSingleLine(true);
        sourcePill.setBackground(cardBg(Color.parseColor("#2AFFFFFF"), 99, true));
        sourcePill.setPadding(dp(7), dp(2), dp(7), dp(2));
        attachSpringTap(sourcePill, () -> {
            if (!connected || ws == null) {
                showFeedback("离线模式 · 仅调节本机音量");
                return;
            }
            if (shouldUseLocalVolume()) {
                volumeSourceMode = "pc";
                showFeedback("音量已切换为电脑");
            } else {
                volumeSourceMode = "local";
                showFeedback("音量已切换为本机");
            }
            refreshLiveMetrics();
        });

        int accent = safeColor(b.accent, "#38BDF8");
        BentoWidgets.VerticalSliderView slider = new BentoWidgets.VerticalSliderView(
                this, accent, isHoriz, new BentoWidgets.VerticalSliderView.OnVolumeChange() {
            @Override
            public void onChanging(int value) {
                num.setText(value + "%");
                long now = System.currentTimeMillis();
                if (now - lastVolumeSendMs > 80) {
                    lastVolumeSendMs = now;
                    sendVolume(value);
                }
            }

            @Override
            public void onCommit(int value) {
                num.setText(value + "%");
                sendVolume(value);
            }
        });
        slider.setValueFromServer(initialVol);

        if (isHoriz) {
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            head.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            topRow.addView(head);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.rightMargin = dp(6);
            topRow.addView(sourcePill, plp);
            topRow.addView(num);
            card.addView(topRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            slp.topMargin = dp(4);
            card.addView(slider, slp);
        } else {
            card.addView(head);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.topMargin = dp(3);
            card.addView(sourcePill, plp);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            slp.topMargin = dp(4);
            slp.bottomMargin = dp(4);
            card.addView(slider, slp);
            card.addView(num);
        }

        VolBinding bind = new VolBinding();
        bind.slider = slider;
        bind.numView = num;
        bind.sourcePill = sourcePill;
        volBindings.add(bind);
        return card;
    }

    private View buildOverviewCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(safeColor(b.color, "#16161A"), 16, true));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = new TextView(this);
        title.setText(b.label.isEmpty() ? "系统状态" : b.label);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        left.addView(title);

        TextView netSub = new TextView(this);
        netSub.setText("下载 0 B/s");
        netSub.setTextColor(Color.parseColor("#A1A1AA"));
        netSub.setTextSize(10);
        left.addView(netSub);
        top.addView(left);

        TextView bigMem = new TextView(this);
        bigMem.setText("--%");
        bigMem.setTextColor(Color.WHITE);
        bigMem.setTextSize(26);
        bigMem.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(bigMem);
        card.addView(top);

        View spacer = new View(this);
        card.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));

        OverviewBinding bind = new OverviewBinding();
        bind.bigMemView = bigMem;
        bind.netSubView = netSub;

        bind.cpuBar = new BentoWidgets.GradientBarView(this);
        bind.cpuPct = makePctText();
        card.addView(makeOverviewRow("CPU", bind.cpuBar, bind.cpuPct));

        bind.memBar = new BentoWidgets.GradientBarView(this);
        bind.memPct = makePctText();
        card.addView(makeOverviewRow("内存", bind.memBar, bind.memPct));

        bind.diskBar = new BentoWidgets.GradientBarView(this);
        bind.diskPct = makePctText();
        card.addView(makeOverviewRow("磁盘", bind.diskBar, bind.diskPct));

        overviewBindings.add(bind);
        return card;
    }

    private TextView makePctText() {
        TextView tv = new TextView(this);
        tv.setText("0%");
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(10);
        tv.setGravity(Gravity.END);
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(30), ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private View makeOverviewRow(String name, BentoWidgets.GradientBarView bar, TextView pctTv) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(6);
        row.setLayoutParams(rlp);

        TextView n = new TextView(this);
        n.setText(name);
        n.setTextColor(Color.parseColor("#A1A1AA"));
        n.setTextSize(10);
        n.setLayoutParams(new LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(n);

        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, dp(6), 1f);
        blp.leftMargin = dp(4);
        blp.rightMargin = dp(4);
        row.addView(bar, blp);
        row.addView(pctTv);
        return row;
    }

    private View buildSimpleMonitorCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(cardBg(safeColor(b.color, "#16161A"), 16, true));
        card.setPadding(dp(8), dp(6), dp(8), dp(6));

        TextView lbl = new TextView(this);
        lbl.setText(b.label);
        lbl.setTextColor(Color.parseColor("#A1A1AA"));
        lbl.setTextSize(11);
        card.addView(lbl);

        TextView val = new TextView(this);
        val.setText("--");
        val.setTextColor(Color.WHITE);
        val.setTextSize(20);
        val.setSingleLine(true);
        val.setIncludeFontPadding(false);
        val.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(val);

        card.addOnLayoutChangeListener((v, l, topY, r, bot, ol, ot, or2, ob) -> {
            int cw = r - l, ch = bot - topY;
            if (cw <= 0 || ch <= 0 || (cw == (or2 - ol) && ch == (ob - ot))) return;
            float availW = Math.max(dp(24), cw - dp(16));
            float availH = Math.max(dp(24), ch - dp(12));
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(10), Math.min(dp(20), availH * 0.18f)));
            val.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(dp(16), Math.min(availH * 0.46f, availW / 3.0f)));
        });

        MonitorBinding bind = new MonitorBinding();
        bind.valView = val;
        bind.metric = b.metric;
        monitorBindings.add(bind);
        return card;
    }

    private View buildActionTile(DeckModels.ButtonItem b, boolean bigTile) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(cardBg(safeColor(b.color, "#3B82F6"), bigTile ? 20 : 16, true));
        card.setPadding(dp(bigTile ? 10 : 6), dp(bigTile ? 12 : 8), dp(bigTile ? 10 : 6), dp(bigTile ? 12 : 8));

        final View iconView;
        final boolean isCustomImg = b.iconImage != null && !b.iconImage.isEmpty() && customIcons.containsKey(b.iconImage);
        if (isCustomImg) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(customIcons.get(b.iconImage));
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int sz = dp(bigTile ? 48 : 28);
            card.addView(iv, new LinearLayout.LayoutParams(sz, sz));
            iconView = iv;
        } else {
            BentoWidgets.VectorIconView icon = new BentoWidgets.VectorIconView(this, b.icon, Color.WHITE);
            int sz = dp(bigTile ? 36 : 23);
            card.addView(icon, new LinearLayout.LayoutParams(sz, sz));
            iconView = icon;
        }

        TextView label = new TextView(this);
        label.setText(b.label);
        label.setTextColor(Color.WHITE);
        label.setTextSize(bigTile ? 13f : 10.5f);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.CENTER);
        label.setPadding(0, dp(bigTile ? 7 : 3), 0, 0);
        card.addView(label);

        card.addOnLayoutChangeListener((v, l, topY, r, bot, ol, ot, or2, ob) -> {
            int cw = r - l, ch = bot - topY;
            if (cw <= 0 || ch <= 0 || (cw == (or2 - ol) && ch == (ob - ot))) return;
            float minSide = Math.min(cw, ch);
            int iconSz = Math.round(Math.max(dp(20), Math.min(dp(86), minSide * (isCustomImg ? 0.46f : 0.36f))));
            ViewGroup.LayoutParams ilp = iconView.getLayoutParams();
            if (ilp != null && (ilp.width != iconSz || ilp.height != iconSz)) {
                ilp.width = iconSz;
                ilp.height = iconSz;
                iconView.setLayoutParams(ilp);
            }
            float lblPx = Math.max(dp(10), Math.min(dp(24), Math.min(ch * 0.16f, cw * 0.16f)));
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, lblPx);
            label.setPadding(0, Math.max(dp(3), Math.round(ch * 0.05f)), 0, 0);
        });

        attachSpringTap(card, () -> triggerButton(b.id));
        return card;
    }

    private void refreshLiveMetrics() {
        for (SparkBinding s : sparkBindings) {
            boolean isMem = "memory".equals(s.metric);
            long v = Math.round(isMem ? latestMetrics.memPercent : latestMetrics.cpuPercent);
            s.valView.setText(String.valueOf(v));
            s.sparkView.setValues(isMem ? latestMetrics.memHistory : latestMetrics.cpuHistory);
        }
        String shownTime = latestMetrics.timeStr;
        String shownDate = latestMetrics.dateStr;
        if (!connected || shownTime == null || shownTime.isEmpty() || "--:--".equals(shownTime)) {
            shownTime = localTimeStr();
            shownDate = localDateStr();
        }
        for (ClockBinding c : clockBindings) {
            c.timeView.setText(shownTime);
            c.dateView.setText(shownDate);
        }
        for (OverviewBinding o : overviewBindings) {
            long cpu = Math.round(latestMetrics.cpuPercent);
            long mem = Math.round(latestMetrics.memPercent);
            long disk = Math.round(latestMetrics.diskPercent);
            o.bigMemView.setText(mem + "%");
            o.netSubView.setText("下载 " + latestMetrics.netDownText);
            o.cpuBar.setPercent(cpu);
            o.memBar.setPercent(mem);
            o.diskBar.setPercent(disk);
            o.cpuPct.setText(cpu + "%");
            o.memPct.setText(mem + "%");
            o.diskPct.setText(disk + "%");
        }
        for (MonitorBinding m : monitorBindings) {
            if ("network".equals(m.metric)) m.valView.setText(latestMetrics.netDownText);
            else if ("memory".equals(m.metric)) m.valView.setText(Math.round(latestMetrics.memPercent) + "%");
            else if ("disk".equals(m.metric)) m.valView.setText(Math.round(latestMetrics.diskPercent) + "%");
            else m.valView.setText(Math.round(latestMetrics.cpuPercent) + "%");
        }
        if (flipHourView != null && flipMinView != null) {
            String t = (shownTime != null && !shownTime.isEmpty()) ? shownTime : localTimeStr();
            String[] parts = t.split(":");
            if (parts.length >= 2) {
                flipHourView.setText(parts[0]);
                flipMinView.setText(parts[1]);
            }
            if (flipMetaView != null) {
                DeckModels.WeatherState w = latestMetrics.weather;
                String wPart = (w != null && w.ok && w.city != null && !w.city.isEmpty())
                        ? ("  ·  " + w.city + " " + w.temp + "° " + w.desc) : "";
                flipMetaView.setText((shownDate != null ? shownDate : "") + wPart);
            }
        }
        DeckModels.WeatherState wsState = latestMetrics.weather;
        if (!weatherBindings.isEmpty()) {
            for (WeatherBinding wb : weatherBindings) {
                if (wsState == null || !wsState.ok) {
                    if (wb.pixelTempView != null) wb.pixelTempView.setText("--°");
                    if (wb.statusView != null) wb.statusView.setText("离线 · 暂无天气");
                    if (wb.daysContainer != null) wb.daysContainer.removeAllViews();
                    continue;
                }
                if (wb.backdrop != null) wb.backdrop.setWeatherIcon(wsState.icon);
                if (wb.statusIconView != null) wb.statusIconView.setIconName(wsState.icon);
                if (wb.pixelTempView != null) wb.pixelTempView.setText(wsState.temp + "°");
                if (wb.statusView != null) wb.statusView.setText(wsState.city + " · " + wsState.desc);
                if (wb.showDays && wb.daysContainer != null) {
                    wb.daysContainer.removeAllViews();
                    int limit = Math.min(3, wsState.days.size());
                    for (int i = 0; i < limit; i++) {
                        DeckModels.WeatherDay d = wsState.days.get(i);
                        LinearLayout col = new LinearLayout(this);
                        col.setOrientation(LinearLayout.VERTICAL);
                        col.setGravity(Gravity.CENTER);
                        col.setAlpha(i == 0 ? 1.0f : 0.78f);
                        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        TextView lbl = new TextView(this);
                        lbl.setText(d.label);
                        lbl.setTextColor(Color.WHITE);
                        lbl.setTextSize(11.5f);
                        lbl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        lbl.setGravity(Gravity.CENTER);
                        col.addView(lbl);

                        TextView val = new TextView(this);
                        val.setText(d.max + "°");
                        val.setTextColor(Color.WHITE);
                        val.setTextSize(16f);
                        val.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                        val.setGravity(Gravity.CENTER);
                        if (i == 0) val.setShadowLayer(8f, 0f, 0f, Color.parseColor("#88FFFFFF"));
                        col.addView(val);

                        wb.daysContainer.addView(col);
                    }
                }
            }
        }
        DeckModels.PomodoroState ps = latestMetrics.pomodoro;
        if (!pomoBindings.isEmpty()) {
            if (!connected) {
                renderLocalPomodoro();
            } else if (ps != null) {
                localPomoRunning = false;
                ui.removeCallbacks(localPomoTick);
                for (PomoBinding pb : pomoBindings) {
                    pb.timeView.setText(ps.text);
                    pb.barView.setPercent(ps.progress);
                    if (ps.done) pb.statusView.setText("专注完成! 点击再来一轮");
                    else if (ps.running) pb.statusView.setText("专注中 · 点击暂停");
                    else if ("paused".equals(ps.state)) pb.statusView.setText("已暂停 · 点击继续");
                    else pb.statusView.setText("点击开始 25 分钟");
                }
            }
        }
        if (!ringBindings.isEmpty()) {
            for (RingCardBinding rb : ringBindings) {
                List<String> keys = new ArrayList<>();
                if (rb.button.metrics != null && !rb.button.metrics.isEmpty()) {
                    keys.addAll(rb.button.metrics);
                } else {
                    keys.add("cpu");
                    keys.add("memory");
                    keys.add("gpu");
                    keys.add("battery");
                }
                for (int i = 0; i < rb.rings.size(); i++) {
                    BentoWidgets.CircularRingView rv = rb.rings.get(i);
                    if (i < keys.size()) {
                        String k = keys.get(i);
                        int pct = 0;
                        boolean chg = false;
                        String lbl = "CPU";
                        String ico = "cpu";
                        if ("cpu".equals(k)) {
                            pct = (int) Math.round(latestMetrics.cpuPercent);
                            lbl = "CPU";
                            ico = "cpu";
                        } else if ("memory".equals(k)) {
                            pct = (int) Math.round(latestMetrics.memPercent);
                            lbl = "内存";
                            ico = "memory";
                        } else if ("gpu".equals(k)) {
                            pct = (int) Math.round(latestMetrics.gpuPercent);
                            lbl = "GPU";
                            ico = "gpu";
                        } else if ("disk".equals(k)) {
                            pct = (int) Math.round(latestMetrics.diskPercent);
                            lbl = "磁盘";
                            ico = "disk";
                        } else if ("battery".equals(k)) {
                            lbl = "电池";
                            ico = "battery";
                            if (latestMetrics.batteryPercent < 0) {
                                pct = 100;
                                chg = true;
                            } else {
                                pct = latestMetrics.batteryPercent;
                                chg = latestMetrics.batteryCharging;
                            }
                        }
                        rv.setVisibility(View.VISIBLE);
                        rv.setData(pct, systemRingColor(k, pct), ico, lbl, chg, false);
                    } else {
                        rv.setVisibility(View.GONE);
                    }
                }
            }
        }
        if (latestMetrics.agents != null && !agentBindings.isEmpty()) {
            DeckModels.AgentState ag = latestMetrics.agents;
            for (AgentBinding ab : agentBindings) {
                String target = ab.button.agentTarget != null ? ab.button.agentTarget : "all";
                DeckModels.AgentProviderState picked = null;
                if (!"all".equals(target) && ag.providers != null) {
                    for (DeckModels.AgentProviderState psItem : ag.providers) {
                        if (target.equals(psItem.id)) {
                            picked = psItem;
                            break;
                        }
                    }
                } else if ("all".equals(target) && ag.providers != null
                        && ab.cycleIdx >= 0 && ab.cycleIdx < ag.providers.size()) {
                    picked = ag.providers.get(ab.cycleIdx);
                }
                int provCount = ag.providers != null ? ag.providers.size() : 0;
                String linkMark = ("all".equals(target) && ab.button.agentLink && provCount > 1) ? "🔗 " : "";
                String platBadge = linkMark + (picked != null
                        ? picked.name
                        : (provCount > 1 ? ("全部 · " + provCount + "平台")
                        : (provCount == 1 ? ag.providers.get(0).name : "未接入")));
                String sym = picked != null ? picked.symbol : ag.symbol;
                double bal = picked != null ? picked.balance : ag.totalBalance;
                double today = picked != null ? picked.usedToday : ag.usedToday;
                String unit = ab.button.agentUnit != null ? ab.button.agentUnit : "auto";
                double rate = ab.button.agentRate > 0 ? ab.button.agentRate : 1.0;
                boolean isPts = "PTS".equalsIgnoreCase(unit) || ("auto".equalsIgnoreCase(unit) && "pts".equalsIgnoreCase(sym));
                String uSym = "CNY".equalsIgnoreCase(unit) ? "¥" : ("USD".equalsIgnoreCase(unit) ? "$" : sym);
                double used14Val = picked != null ? picked.used14d : ag.used14d;
                double deltaPctVal = picked != null ? picked.deltaPct : ag.deltaPct;
                int activeDaysVal = picked != null ? picked.activeDays : ag.activeDays;
                int streakVal = picked != null ? picked.streak : ag.streak;
                float[] trendArr = (picked != null && picked.trend != null && picked.trend.length >= 2) ? picked.trend : ag.trend;
                int[] hmArr = (picked != null && picked.heatmapLevels != null && picked.heatmapLevels.length > 0) ? picked.heatmapLevels : ag.heatmapLevels;

                String balText = isPts
                        ? String.format(java.util.Locale.US, "%,d pts", Math.round(bal * rate))
                        : String.format(java.util.Locale.US, "%s%.2f", uSym, bal * rate);
                String todayText = isPts
                        ? String.format(java.util.Locale.US, "%,d pts", Math.round(today * rate))
                        : String.format(java.util.Locale.US, "%s%.2f", uSym, today * rate);
                String used14Text = isPts
                        ? String.format(java.util.Locale.US, "%,d pts", Math.round(used14Val * rate))
                        : String.format(java.util.Locale.US, "%s%.1f", uSym, used14Val * rate);

                String demoTag = ag.demo ? " · 演示" : "";
                if ("balance_only".equals(ab.resolvedMode)) {
                    ab.titleView.setText(platBadge + demoTag);
                    if (ab.balanceView != null) ab.balanceView.setValueText(balText);
                    ab.todayPill.setText(ag.configured ? (isPts ? "积分模式" : "实时余额") : "未配置 Key");
                    if (ab.subView != null) ab.subView.setText("今日消耗 -" + todayText);
                } else if ("chart_only".equals(ab.resolvedMode)) {
                    ab.titleView.setText(platBadge + " · 用量" + demoTag);
                    if (ab.balanceView != null) ab.balanceView.setValueText(todayText);
                    String sign = deltaPctVal >= 0 ? "+" : "";
                    ab.todayPill.setText(String.format(java.util.Locale.US, "%s%.1f%%", sign, deltaPctVal));
                    if (ab.subView != null) ab.subView.setText("14日累计 " + used14Text);
                } else if ("heatmap_only".equals(ab.resolvedMode)) {
                    ab.titleView.setText(platBadge + " · 活跃" + demoTag);
                    ab.todayPill.setText("🔥 连续 " + streakVal + " 天");
                    if (ab.subView != null) {
                        ab.subView.setText(String.format(java.util.Locale.US, "累计活跃 %d 天 · 今日 %s", activeDaysVal, todayText));
                    }
                } else {
                    ab.titleView.setText(platBadge + demoTag);
                    if (ab.balanceView != null) ab.balanceView.setValueText(balText);
                    ab.todayPill.setText(ag.configured ? ("今日 " + todayText) : "请先在PC配置Key");
                }
                if (ab.chartView != null && trendArr != null && trendArr.length >= 2) {
                    ab.chartView.setValues(trendArr);
                }
                if (ab.heatmapView != null && hmArr != null && hmArr.length > 0) {
                    ab.heatmapView.setLevels(hmArr);
                }
            }
        }
        DeckModels.MediaState ms = latestMetrics.media;
        android.media.AudioManager mediaAm = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        boolean pcPlayingNow = latestMetrics.media != null && latestMetrics.media.isPlaying;
        boolean localActiveNow = mediaAm != null && mediaAm.isMusicActive();
        if (localActiveNow) localMediaActiveOnce = true;
        if (localActiveNow != lastLocalPlayingState) {
            localOptimisticPlaying = null;
        }
        // Edge-triggered auto-switching: whichever device starts playing wins,
        // and stopping one falls back to the other if it is still playing.
        if (connected && ws != null) {
            boolean pcStarted = pcPlayingNow && !lastPcPlayingState;
            boolean localStarted = localActiveNow && !lastLocalPlayingState;
            boolean pcStopped = !pcPlayingNow && lastPcPlayingState;
            boolean localStopped = !localActiveNow && lastLocalPlayingState;
            if (pcStarted) {
                mediaSourceMode = "pc";
            } else if (localStarted && !pcPlayingNow) {
                mediaSourceMode = "local";
            } else if (pcStopped && localActiveNow) {
                mediaSourceMode = "local";
            } else if (localStopped && pcPlayingNow) {
                mediaSourceMode = "pc";
            }
        }
        lastPcPlayingState = pcPlayingNow;
        lastLocalPlayingState = localActiveNow;
        if (connected && ws != null) {
            boolean anyPlayingNow = pcPlayingNow || localActiveNow;
            boolean bothPlayingNow = pcPlayingNow && localActiveNow;
            // Edge-triggered resets only: never clobber a manual override while state is steady.
            if ((bothPlayingNow && !lastVolBothPlaying)
                    || (!anyPlayingNow && lastVolAnyPlaying)
                    || ((pcPlayingNow != localActiveNow) && lastVolBothPlaying)) {
                volumeSourceMode = "auto";
            }
            lastVolBothPlaying = bothPlayingNow;
            lastVolAnyPlaying = anyPlayingNow;
        } else {
            lastVolBothPlaying = false;
            lastVolAnyPlaying = false;
        }
        boolean useLocalVol = shouldUseLocalVolume(pcPlayingNow, localActiveNow);
        int shownVolume = useLocalVol
                ? readLocalMusicVolumePercent()
                : (latestMetrics.muted ? 0 : latestMetrics.volume);
        String volPillText;
        int volPillColor;
        if (!connected || ws == null) {
            volPillText = "本机";
            volPillColor = Color.parseColor("#663B82F6");
        } else if (useLocalVol && pcPlayingNow) {
            volPillText = "本机 ⇄";
            volPillColor = Color.parseColor("#883B82F6");
        } else if (useLocalVol) {
            volPillText = "本机";
            volPillColor = Color.parseColor("#993B82F6");
        } else if (localActiveNow) {
            volPillText = "电脑 ⇄";
            volPillColor = Color.parseColor("#5510B981");
        } else {
            volPillText = "电脑";
            volPillColor = Color.parseColor("#2AFFFFFF");
        }
        String volPillTag = volPillText + "|" + volPillColor;
        boolean sliderDragging = BentoWidgets.VerticalSliderView.isAnyDragging();
        for (VolBinding v : volBindings) {
            if (!sliderDragging) {
                v.slider.setValueFromServer(shownVolume);
                v.numView.setText(shownVolume + "%");
            }
            if (v.sourcePill != null && !volPillTag.equals(v.sourcePill.getTag())) {
                v.sourcePill.setTag(volPillTag);
                v.sourcePill.setText(volPillText);
                v.sourcePill.setBackground(cardBg(volPillColor, 99, true));
            }
        }
        if (!pcSwitchBindings.isEmpty()) {
            updatePcSwitchVisuals();
        }
        boolean useLocal = shouldUseLocalMedia(localActiveNow);
        Bitmap localCoverBmp = null;
        if (useLocal) {
            boolean shownPlaying = localOptimisticPlaying != null ? localOptimisticPlaying : localActiveNow;
            MicoRemoteMediaClient.Snapshot snap = micoRemoteMedia != null ? micoRemoteMedia.getLatest() : null;
            DeckModels.MediaState lms = new DeckModels.MediaState();
            lms.active = shownPlaying;
            boolean hasMeta = snap != null && snap.title != null && !snap.title.isEmpty();
            lms.app = hasMeta ? "小爱音乐" : "本机音频";
            if (hasMeta) {
                lms.title = snap.title;
                if (snap.artist != null && !snap.artist.isEmpty()) {
                    lms.artist = snap.artist;
                } else if (snap.album != null && !snap.album.isEmpty()) {
                    lms.artist = snap.album;
                } else {
                    lms.artist = shownPlaying ? "小爱音乐" : "已暂停";
                }
                if (snap.durationMs > 0) {
                    long totalSec = snap.durationMs / 1000L;
                    lms.durText = String.format(java.util.Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L);
                    long posMs = micoRemoteMedia.getEstimatedPositionMs();
                    long posSec = Math.min(totalSec, posMs / 1000L);
                    lms.posText = String.format(java.util.Locale.US, "%02d:%02d", posSec / 60L, posSec % 60L);
                    lms.progress = (int) Math.min(100L, Math.max(0L, (posMs * 100L) / snap.durationMs));
                } else {
                    lms.durText = "";
                    lms.posText = "";
                    lms.progress = 0;
                }
                if (snap.hasLyrics()) {
                    long posMs = micoRemoteMedia.getEstimatedPositionMs();
                    MicoRemoteMediaClient.LyricSlice sl = snap.sliceAt(posMs);
                    lms.hasLyrics = true;
                    lms.lyricPrev = sl.prev;
                    lms.lyric = sl.cur;
                    lms.lyricNext = sl.next;
                    lms.lyricNext2 = sl.next2;
                }
                if (snap.coverBitmap != null && !snap.coverBitmap.isRecycled()) {
                    localCoverBmp = snap.coverBitmap;
                    lms.coverId = snap.coverId;
                    lms.coverColor = snap.coverColor;
                } else {
                    lms.coverColor = shownPlaying ? "#1D4ED8" : "#3B3044";
                }
            } else {
                lms.title = shownPlaying ? "本机播放中" : (localMediaActiveOnce ? "已暂停" : "本机音频");
                lms.artist = "小爱 / 本机控制";
                lms.durText = "";
                lms.posText = "";
                lms.coverColor = shownPlaying ? "#1D4ED8" : "#3B3044";
            }
            lms.isPlaying = shownPlaying;
            ms = lms;
        }
        if (!mediaSourcePills.isEmpty()) {
            String pillText;
            int pillColor;
            if (!connected) {
                pillText = "本机";
                pillColor = Color.parseColor("#663B82F6");
            } else if (useLocal && pcPlayingNow) {
                pillText = "本机 · 电脑♪";
                pillColor = Color.parseColor("#883B82F6");
            } else if (useLocal) {
                pillText = "本机";
                pillColor = Color.parseColor("#993B82F6");
            } else if (localActiveNow) {
                pillText = "电脑 · 本机♪";
                pillColor = Color.parseColor("#5510B981");
            } else {
                pillText = "电脑";
                pillColor = Color.parseColor("#2AFFFFFF");
            }
            String pillTag = pillText + "|" + pillColor;
            for (TextView p : mediaSourcePills) {
                if (!pillTag.equals(p.getTag())) {
                    p.setTag(pillTag);
                    p.setText(pillText);
                    p.setBackground(cardBg(pillColor, 13, true));
                }
            }
        }
        if (ms != null) {
            String curTitle = ms.title != null ? ms.title : "";
            if (!curTitle.equals(lastMediaTitleForAuto)) {
                lastMediaTitleForAuto = curTitle;
                fsManualOverride = false;
            }
            if (isCurrentPageLyrics() && resolveFullscreenStyle() != activeFullscreenStyle) {
                renderFullscreenMediaPage();
                return;
            }

            boolean isVideo = "video".equals(ms.mediaType);
            String timeText = (ms.durText != null && !ms.durText.isEmpty())
                    ? ((ms.posText != null && !ms.posText.isEmpty())
                            ? (ms.posText + " / " + ms.durText)
                            : ms.durText)
                    : (ms.posText != null ? ms.posText : "");

            for (MediaBinding mb : mediaBindings) {
                if (mb.appView != null) {
                    String appTxt = (isVideo ? "🎬 " : "") + ms.app;
                    if (!appTxt.contentEquals(mb.appView.getText())) mb.appView.setText(appTxt);
                }
                if (mb.titleView != null) {
                    String titleTxt = ms.title != null ? ms.title : "";
                    if (!titleTxt.contentEquals(mb.titleView.getText())) {
                        mb.titleView.setText(titleTxt);
                    }
                    if (!mb.titleView.isSelected()) mb.titleView.setSelected(true);
                }
                if (mb.artistView != null) {
                    if (mb.style == 3) {
                        mb.artistView.setText((ms.artist != null && !ms.artist.equals(ms.app))
                                ? ms.artist : (ms.isPlaying ? "正在播放视频" : "已暂停"));
                    } else if (mb.style == 2) {
                        mb.artistView.setText(ms.artist + " · " + ms.app);
                    } else {
                        mb.artistView.setText(ms.artist);
                    }
                }
                if (mb.timeView != null) {
                    mb.timeView.setText(timeText);
                }

                boolean hasLyric = ms.hasLyrics && ms.lyric != null && !ms.lyric.isEmpty() && !"暂无同步歌词".equals(ms.lyric);
                if (mb.lyricView != null) {
                    String displayLyric;
                    if (hasLyric) {
                        displayLyric = ms.lyric;
                    } else if (mb.isFullscreen && (mb.style == 1 || mb.style == 2)) {
                        displayLyric = ms.title != null ? ms.title : "未播放媒体";
                    } else if (mb.isFullscreen && mb.style == 0) {
                        displayLyric = !timeText.isEmpty() ? timeText : (ms.isPlaying ? "沉浸聆听中" : "已暂停");
                    } else {
                        displayLyric = !timeText.isEmpty() ? timeText : (isVideo ? "视频播放中" : "");
                    }
                    boolean lyricChanged = !displayLyric.equals(mb.lastLyric);
                    mb.lastLyric = displayLyric;

                    if (mb.lyricPrevView != null) {
                        mb.lyricPrevView.setText(hasLyric && ms.lyricPrev != null ? ms.lyricPrev : "");
                    }
                    mb.lyricView.setText(displayLyric);
                    String prevNextShown = (mb.lyricNextView != null && mb.lyricNextView.getText() != null)
                            ? mb.lyricNextView.getText().toString() : "";
                    String newNextShown = "";
                    if (mb.lyricNextView != null) {
                        if (hasLyric) {
                            newNextShown = ms.lyricNext != null ? ms.lyricNext : "";
                        } else if (mb.isFullscreen && (mb.style == 1 || mb.style == 2)) {
                            newNextShown = ms.artist != null ? ms.artist : "";
                        } else if (mb.isFullscreen && mb.style == 0) {
                            newNextShown = !timeText.isEmpty()
                                    ? (ms.isPlaying ? "沉浸聆听中" : "已暂停播放")
                                    : "";
                        }
                        mb.lyricNextView.setText(newNextShown);
                    }
                    boolean nextChanged = !newNextShown.equals(prevNextShown);
                    if (mb.lyricNext2View != null) {
                        if (hasLyric) {
                            mb.lyricNext2View.setText(ms.lyricNext2 != null ? ms.lyricNext2 : "");
                        } else if (mb.isFullscreen && mb.style == 1) {
                            mb.lyricNext2View.setText(timeText);
                        } else {
                            mb.lyricNext2View.setText("");
                        }
                    }

                    if (mb.isFullscreen) {
                        mb.lyricView.setTextColor(hasLyric || mb.style == 1 || mb.style == 2
                                ? Color.WHITE : Color.parseColor("#7DD3FC"));
                        if (lyricChanged && hasLyric) {
                            mb.lyricView.animate().cancel();
                            mb.lyricView.setTranslationY(mb.style == 2 ? dp(8) : dp(12));
                            mb.lyricView.setAlpha(0.35f);
                            mb.lyricView.setScaleX(0.96f);
                            mb.lyricView.setScaleY(0.96f);
                            mb.lyricView.animate()
                                    .translationY(0f)
                                    .alpha(1f)
                                    .scaleX(1f)
                                    .scaleY(1f)
                                    .setInterpolator(new DecelerateInterpolator(2.0f))
                                    .setDuration(200)
                                    .start();
                            if (mb.lyricPrevView != null) {
                                mb.lyricPrevView.animate().cancel();
                                mb.lyricPrevView.setTranslationY(dp(7));
                                mb.lyricPrevView.setAlpha(0.85f);
                                mb.lyricPrevView.animate()
                                        .translationY(0f)
                                        .alpha(0.45f)
                                        .setInterpolator(new DecelerateInterpolator(1.8f))
                                        .setDuration(190)
                                        .start();
                            }
                            if (mb.lyricNextView != null && nextChanged) {
                                mb.lyricNextView.animate().cancel();
                                mb.lyricNextView.setTranslationY(dp(7));
                                mb.lyricNextView.setAlpha(0.35f);
                                mb.lyricNextView.animate()
                                        .translationY(0f)
                                        .alpha(1f)
                                        .setInterpolator(new DecelerateInterpolator(1.8f))
                                        .setDuration(190)
                                        .start();
                            }
                        }
                    } else {
                        mb.lyricView.setTextColor(Color.parseColor("#7DD3FC"));
                    }
                }
                mb.playBtn.setPlaying(ms.isPlaying);
                if (mb.coverView != null) mb.coverView.setPlaying(ms.isPlaying);
                if (mb.eqView != null) mb.eqView.setPlaying(ms.isPlaying);
                if (ms.isPlaying != mb.lastPlaying) {
                    mb.lastPlaying = ms.isPlaying;
                    mb.playBtn.animate().scaleX(0.88f).scaleY(0.88f).setDuration(75).withEndAction(() ->
                            mb.playBtn.animate().scaleX(1f).scaleY(1f)
                                    .setInterpolator(new OvershootInterpolator(2.2f))
                                    .setDuration(200).start()
                    ).start();
                }
                int tint = safeColor(ms.coverColor, "#3B3044");
                Bitmap activeBmp = useLocal
                        ? localCoverBmp
                        : ((ms.coverId != null && !ms.coverId.isEmpty() && ms.coverId.equals(currentCoverId))
                                ? currentCoverBitmap : null);
                if (mb.posterBackdrop != null) {
                    mb.posterBackdrop.setPoster(activeBmp, tint);
                } else if (tint != mb.lastTint) {
                    mb.lastTint = tint;
                    mb.card.setBackground(mb.isFullscreen ? fullscreenGradientBg(tint) : mediaGradientBg(tint));
                }
                if (mb.videoThumbView != null) {
                    mb.videoThumbView.setBitmap(activeBmp);
                }
                if (mb.coverView != null) {
                    if (activeBmp != null) {
                        mb.coverView.setBitmap(activeBmp);
                        if (!ms.coverId.equals(mb.lastCoverId)) {
                            mb.lastCoverId = ms.coverId;
                            mb.coverView.setAlpha(0.35f);
                            mb.coverView.setScaleX(0.92f);
                            mb.coverView.setScaleY(0.92f);
                            mb.coverView.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start();
                        }
                    } else {
                        mb.lastCoverId = "";
                        mb.coverView.setBitmap(null);
                    }
                }
                View parent = (View) mb.progFill.getParent();
                int pw = parent != null ? parent.getWidth() : 0;
                if (pw > 0) {
                    ViewGroup.LayoutParams lp = mb.progFill.getLayoutParams();
                    lp.width = (int) (pw * Math.max(0, Math.min(100, ms.progress)) / 100.0);
                    mb.progFill.setLayoutParams(lp);
                }
            }
        }
    }

    private void sendPomodoroCmd(String cmd) {
        if (!connected || ws == null) {
            if ("reset".equals(cmd)) {
                localPomoRunning = false;
                localPomoDone = false;
                localPomoRemainSec = LOCAL_POMO_TOTAL_SEC;
                ui.removeCallbacks(localPomoTick);
                renderLocalPomodoro();
                showFeedback("番茄专注已重置（本地）");
            } else {
                if (localPomoDone || localPomoRemainSec <= 0) {
                    localPomoDone = false;
                    localPomoRemainSec = LOCAL_POMO_TOTAL_SEC;
                }
                localPomoRunning = !localPomoRunning;
                ui.removeCallbacks(localPomoTick);
                if (localPomoRunning) {
                    ui.postDelayed(localPomoTick, 1000);
                    showFeedback("专注已开始（本地）");
                } else {
                    showFeedback("已暂停（本地）");
                }
                renderLocalPomodoro();
            }
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "pomodoro_cmd");
            msg.put("cmd", cmd);
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private boolean shouldUseLocalMedia() {
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        boolean localActive = am != null && am.isMusicActive();
        return shouldUseLocalMedia(localActive);
    }

    private boolean shouldUseLocalMedia(boolean localActiveNow) {
        if (!connected || ws == null) {
            return localOptimisticPlaying != null || localActiveNow || localMediaActiveOnce;
        }
        if ("local".equals(mediaSourceMode)) return true;
        if ("pc".equals(mediaSourceMode)) return false;
        // auto: prefer PC when PC is actively playing; otherwise show Android if playing
        DeckModels.MediaState pcMs = latestMetrics != null ? latestMetrics.media : null;
        boolean pcPlaying = pcMs != null && pcMs.isPlaying;
        if (pcPlaying) return false;
        return localActiveNow || (localOptimisticPlaying != null && localOptimisticPlaying);
    }

    private void sendMediaCmd(String cmd) {
        if (!connected || ws == null || shouldUseLocalMedia()) {
            dispatchLocalMediaCmd(cmd);
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "media_cmd");
            msg.put("cmd", cmd);
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    /** Offline fallback: control Android's local media playback / volume via AudioManager.
     *  Never called while connected to the PC server. */
    private void dispatchLocalMediaCmd(String cmd) {
        if (cmd == null) return;
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (am == null) {
            showFeedback("本机音频服务不可用");
            return;
        }
        int keyCode = -1;
        String label = "";
        switch (cmd) {
            case "play_pause":
                keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                label = "本机 · 播放/暂停";
                break;
            case "next":
                keyCode = android.view.KeyEvent.KEYCODE_MEDIA_NEXT;
                label = "本机 · 下一曲";
                break;
            case "prev":
                keyCode = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS;
                label = "本机 · 上一曲";
                break;
            case "seek_fwd":
                keyCode = android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD;
                label = "本机 · 快进";
                break;
            case "seek_back":
                keyCode = android.view.KeyEvent.KEYCODE_MEDIA_REWIND;
                label = "本机 · 快退";
                break;
            case "mute":
                try {
                    boolean wasMuted = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
                    am.adjustStreamVolume(
                            android.media.AudioManager.STREAM_MUSIC,
                            android.media.AudioManager.ADJUST_TOGGLE_MUTE, 0);
                    boolean muted = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
                    if (muted != wasMuted) {
                        localPreMuteVol = -1;
                        showFeedback(muted ? "本机已静音" : "本机已取消静音");
                        refreshLiveMetrics();
                        return;
                    }
                    // LX04 firmware clamps STREAM_MUSIC to [1..20] and ignores mute toggles:
                    // fall back to dropping to 1 and restoring the saved volume on next tap.
                    int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                    if (localPreMuteVol > 1) {
                        int restore = localPreMuteVol;
                        localPreMuteVol = -1;
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, restore, 0);
                        showFeedback("本机已恢复音量");
                    } else if (cur > 1) {
                        localPreMuteVol = cur;
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 1, 0);
                        showFeedback("本机音量已调至最低");
                    } else {
                        showFeedback("本机已取消静音");
                    }
                    refreshLiveMetrics();
                } catch (Exception ignored) {
                    showFeedback("本机静音切换失败");
                }
                return;
            default:
                showFeedback("连接电脑后可用");
                return;
        }
        ensureMicoMediaController();
        // 1) Try direct MediaController attached to MICO.player.music (bypasses dead MICO.player.video session).
        if (micoController != null) {
            try {
                android.media.session.MediaController.TransportControls tc = micoController.getTransportControls();
                android.media.session.PlaybackState ps = micoController.getPlaybackState();
                boolean playing = (ps != null && ps.getState() == android.media.session.PlaybackState.STATE_PLAYING)
                        || am.isMusicActive();
                android.util.Log.i("DroidDeckMedia", "micoController cmd=" + cmd + " playing=" + playing
                        + " state=" + (ps != null ? ps.getState() : -1));
                switch (cmd) {
                    case "play_pause":
                        if (playing) tc.pause(); else tc.play();
                        localMediaActiveOnce = true;
                        refreshLocalMediaUi(!playing);
                        ui.postDelayed(() -> refreshLocalMediaUi(null), 500);
                        if (micoRemoteMedia != null) micoRemoteMedia.nudgePollSoon();
                        showFeedback(label);
                        return;
                    case "next":
                        tc.skipToNext();
                        if (micoRemoteMedia != null) micoRemoteMedia.nudgePollSoon();
                        showFeedback(label);
                        return;
                    case "prev":
                        tc.skipToPrevious();
                        if (micoRemoteMedia != null) micoRemoteMedia.nudgePollSoon();
                        showFeedback(label);
                        return;
                    case "seek_fwd":
                        if (ps != null) tc.seekTo(ps.getPosition() + 10000);
                        showFeedback(label);
                        return;
                    case "seek_back":
                        if (ps != null) tc.seekTo(Math.max(0, ps.getPosition() - 10000));
                        showFeedback(label);
                        return;
                }
            } catch (Exception e) {
                android.util.Log.w("DroidDeckMedia", "micoController failed: " + e);
            }
        }
        // 2) Fallback: send ACTION_MEDIA_BUTTON directly to AudioPlayerService (same intent as its PendingIntent)
        try {
            long now = android.os.SystemClock.uptimeMillis();
            android.content.ComponentName micoSvc = new android.content.ComponentName(
                    "com.xiaomi.micolauncher",
                    "com.xiaomi.micolauncher.skills.music.service.AudioPlayerService");
            Intent down = new Intent(Intent.ACTION_MEDIA_BUTTON);
            down.setComponent(micoSvc);
            down.putExtra(Intent.EXTRA_KEY_EVENT,
                    new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
            startService(down);
            Intent up = new Intent(Intent.ACTION_MEDIA_BUTTON);
            up.setComponent(micoSvc);
            up.putExtra(Intent.EXTRA_KEY_EVENT,
                    new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0));
            startService(up);
            android.util.Log.i("DroidDeckMedia", "sent ACTION_MEDIA_BUTTON to AudioPlayerService cmd=" + cmd);
            if (micoRemoteMedia != null) micoRemoteMedia.nudgePollSoon();
            showFeedback(label);
        } catch (Exception e) {
            android.util.Log.w("DroidDeckMedia", "AudioPlayerService fallback failed: " + e);
        }
        // 3) Also dispatch standard media key event for 3rd-party / Bluetooth players
        try {
            long now = android.os.SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0));
            showFeedback(label);
        } catch (Exception ignored) {
            showFeedback("本机媒体控制失败");
        }
    }

    private void refreshLocalMediaUi(Boolean optimisticPlaying) {
        localOptimisticPlaying = optimisticPlaying;
        if (optimisticPlaying != null) localMediaActiveOnce = true;
        refreshLiveMetrics();
    }

    private void refreshOfflineMediaUi(Boolean optimisticPlaying) {
        if (!connected) refreshLocalMediaUi(optimisticPlaying);
    }

    private void ensureMicoMediaController() {
        if (micoController != null || micoBrowserConnecting) return;
        micoBrowserConnecting = true;
        try {
            android.content.ComponentName svc = new android.content.ComponentName(
                    "com.xiaomi.micolauncher",
                    "com.xiaomi.micolauncher.skills.music.service.AudioPlayerService");
            micoBrowser = new android.media.browse.MediaBrowser(
                    this, svc,
                    new android.media.browse.MediaBrowser.ConnectionCallback() {
                        @Override
                        public void onConnected() {
                            micoBrowserConnecting = false;
                            if (isFinishing() || isDestroyed() || replacedByNewInstance || micoBrowser == null) return;
                            try {
                                micoController = new android.media.session.MediaController(
                                        MainActivity.this, micoBrowser.getSessionToken());
                                android.media.session.PlaybackState ps = micoController.getPlaybackState();
                                android.media.MediaMetadata md = micoController.getMetadata();
                                android.util.Log.i("DroidDeckMedia", "connected to MICO AudioPlayerService! state="
                                        + (ps != null ? ps.getState() : -1)
                                        + " title=" + (md != null ? md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) : "null"));
                            } catch (Exception e) {
                                android.util.Log.w("DroidDeckMedia", "controller init failed: " + e);
                            }
                        }

                        @Override
                        public void onConnectionFailed() {
                            micoBrowserConnecting = false;
                            if (micoBrowser != null) {
                                try { micoBrowser.disconnect(); } catch (Exception ignored) {}
                            }
                            micoBrowser = null;
                            android.util.Log.w("DroidDeckMedia", "MICO MediaBrowser connection failed");
                        }

                        @Override
                        public void onConnectionSuspended() {
                            micoBrowserConnecting = false;
                            micoController = null;
                            if (micoBrowser != null) {
                                try { micoBrowser.disconnect(); } catch (Exception ignored) {}
                            }
                            micoBrowser = null;
                            android.util.Log.w("DroidDeckMedia", "MICO MediaBrowser suspended");
                        }
                    }, null);
            micoBrowser.connect();
        } catch (Exception e) {
            micoBrowserConnecting = false;
            android.util.Log.w("DroidDeckMedia", "MICO MediaBrowser init failed: " + e);
        }
    }

    private DeckModels.ButtonItem findButtonById(String buttonId) {
        if (buttonId == null || deckConfig == null || deckConfig.pages == null) return null;
        for (DeckModels.PageItem p : deckConfig.pages) {
            if (p.buttons == null) continue;
            for (DeckModels.ButtonItem b : p.buttons) {
                if (buttonId.equals(b.id)) return b;
            }
        }
        return null;
    }

    /** Offline-capable tile actions for the local (unconnected) pages. */
    private boolean handleLocalAction(String id) {
        if (id == null) return false;
        switch (id) {
            case "local_flip":
                fullscreenMediaMode = false;
                flipClockMode = true;
                renderCurrentView();
                return true;
            case "local_night":
                toggleBrightness();
                return true;
            case "local_brightness":
                toggleBrightness();
                return true;
            case "local_screenoff": {
                sendHelperShellAsync("screenoff", "熄屏需要电脑端在线（ADB）");
                return true;
            }
            case "local_recents":
                sendHelperShellAsync("input keyevent KEYCODE_APP_SWITCH", "需要电脑端在线（ADB）");
                return true;
            case "local_back":
                sendHelperShellAsync("input keyevent KEYCODE_BACK", "需要电脑端在线（ADB）");
                return true;
            case "local_homebtn":
                sendHelperShellAsync("input keyevent KEYCODE_HOME", "需要电脑端在线（ADB）");
                return true;
            default:
                return false;
        }
    }

    /** Ask the root helper (127.0.0.1:18199) to run an allowed shell command off the UI thread. */
    private void sendHelperShellAsync(String cmd, String failToast) {
        new Thread(() -> {
            boolean ok = false;
            for (int attempt = 0; attempt < 2 && !ok; attempt++) {
                if (attempt > 0 && !LocalAdbBootstrap.ensureBlocking(true)) break;
                java.net.Socket sock = null;
                try {
                    sock = new java.net.Socket();
                    sock.connect(new java.net.InetSocketAddress("127.0.0.1", 18199), 800);
                    sock.setSoTimeout(4000);
                    java.io.OutputStream out = sock.getOutputStream();
                    java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(sock.getInputStream()));
                    out.write(("__shell__|" + cmd + "\n").getBytes("UTF-8"));
                    out.flush();
                    String resp = in.readLine();
                    ok = "OK".equals(resp);
                } catch (Exception ignored) {
                } finally {
                    if (sock != null) {
                        try { sock.close(); } catch (Exception ignored) {}
                    }
                }
            }
            if (!ok && failToast != null && !failToast.isEmpty()) {
                ui.post(() -> Toast.makeText(MainActivity.this, failToast, Toast.LENGTH_SHORT).show());
            }
        }, "DDHelperShell").start();
    }

    private void triggerButton(String buttonId) {
        // Local (offline) tiles — work without a PC connection.
        if (handleLocalAction(buttonId)) return;
        if (!connected || ws == null) {
            DeckModels.ButtonItem b = findButtonById(buttonId);
            if (b != null && "media".equals(b.actionKind) && !b.actionValue.isEmpty()) {
                dispatchLocalMediaCmd(b.actionValue);
                return;
            }
            Toast.makeText(this, "未连接到电脑", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "trigger");
            msg.put("buttonId", buttonId);
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private boolean shouldUseLocalVolume() {
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        boolean localActive = am != null && am.isMusicActive();
        boolean pcPlaying = latestMetrics != null && latestMetrics.media != null && latestMetrics.media.isPlaying;
        return shouldUseLocalVolume(pcPlaying, localActive);
    }

    private boolean shouldUseLocalVolume(boolean pcPlayingNow, boolean localActiveNow) {
        if (!connected || ws == null) return true; // offline behavior unchanged
        if ("local".equals(volumeSourceMode)) return true;
        if ("pc".equals(volumeSourceMode)) return false;
        // auto: PC priority when both play; local when only local plays; PC when online idle
        if (pcPlayingNow) return false;
        if (localActiveNow) return true;
        return false;
    }

    private int readLocalMusicVolumePercent() {
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        if (am != null) {
            try {
                int max = Math.max(1, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
                int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                boolean sysMuted = am.isStreamMute(android.media.AudioManager.STREAM_MUSIC);
                return sysMuted ? 0 : Math.round(cur * 100f / max);
            } catch (Exception ignored) {
            }
        }
        return latestMetrics != null ? latestMetrics.volume : 0;
    }

    private void sendVolume(int value) {
        if (shouldUseLocalVolume()) {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                int clamped = Math.max(0, Math.min(100, value));
                int target = Math.round(clamped * max / 100f);
                try {
                    am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0);
                } catch (Exception ignored) {
                }
            }
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "set_volume");
            msg.put("value", value);
            ws.sendText(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private void showConnectDialog() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(Color.parseColor("#0D0F14"), 28, true));
        card.setPadding(dp(22), dp(18), dp(22), dp(18));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = dp(12);

        TextView title = new TextView(this);
        title.setText("连接电脑");
        title.setTextColor(Color.WHITE);
        title.setTextSize(18f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView badge = new TextView(this);
        badge.setText("DroidDeck");
        badge.setTextColor(Color.parseColor("#7DD3FC"));
        badge.setTextSize(11f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setBackground(cardBg(Color.parseColor("#1A38BDF8"), 12, true));
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        header.addView(badge);
        card.addView(header, hLp);

        final int maxScrollH = Math.max(dp(110), getResources().getDisplayMetrics().heightPixels - dp(185));
        ScrollView scroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int capped = View.MeasureSpec.makeMeasureSpec(maxScrollH, View.MeasureSpec.AT_MOST);
                super.onMeasure(widthMeasureSpec, capped);
            }
        };
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(14));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(box);

        // Quick actions at top so they are never crushed off-screen on 800x480
        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qLp.bottomMargin = dp(10);

        TextView scanBtn = new TextView(this);
        scanBtn.setText("自动搜索电脑");
        scanBtn.setTextColor(Color.WHITE);
        scanBtn.setTextSize(13.5f);
        scanBtn.setTypeface(Typeface.DEFAULT_BOLD);
        scanBtn.setGravity(Gravity.CENTER);
        scanBtn.setBackground(cardBg(Color.parseColor("#2563EB"), 20, false));
        LinearLayout.LayoutParams scanLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        scanLp.rightMargin = dp(6);
        quickRow.addView(scanBtn, scanLp);

        TextView usbBtn = new TextView(this);
        usbBtn.setText("USB 有线直连");
        usbBtn.setTextColor(Color.parseColor("#E2E8F0"));
        usbBtn.setTextSize(13.5f);
        usbBtn.setTypeface(Typeface.DEFAULT_BOLD);
        usbBtn.setGravity(Gravity.CENTER);
        usbBtn.setBackground(cardBg(Color.parseColor("#1E222E"), 20, true));
        LinearLayout.LayoutParams usbLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        usbLp.leftMargin = dp(6);
        quickRow.addView(usbBtn, usbLp);
        box.addView(quickRow, qLp);

        // Discovered LAN hosts appear here as clickable one-tap rows
        LinearLayout hostsContainer = new LinearLayout(this);
        hostsContainer.setOrientation(LinearLayout.VERTICAL);
        hostsContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams hcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hcLp.bottomMargin = dp(4);
        box.addView(hostsContainer, hcLp);

        // IP + Port side-by-side on one compact row
        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.bottomMargin = dp(8);

        EditText ipInput = makeDarkInput("电脑 IP，如 192.168.31.219", currentHost, 13.5f, InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams ipLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.4f);
        ipLp.rightMargin = dp(8);
        addrRow.addView(ipInput, ipLp);

        EditText portInput = makeDarkInput("端口", String.valueOf(currentPort), 13.5f, InputType.TYPE_CLASS_NUMBER);
        addrRow.addView(portInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(addrRow, aLp);

        EditText tokenInput = makeDarkInput("配对令牌（局域网免填）", currentToken, 12.5f, InputType.TYPE_CLASS_TEXT);
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tkLp.bottomMargin = dp(14);
        box.addView(tokenInput, tkLp);

        card.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Bottom pill actions
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setTextColor(Color.parseColor("#E2E8F0"));
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setBackground(cardBg(Color.parseColor("#1E222E"), 22, true));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        cLp.rightMargin = dp(8);
        btnRow.addView(cancelBtn, cLp);

        TextView okBtn = new TextView(this);
        okBtn.setText("连接");
        okBtn.setTextColor(Color.WHITE);
        okBtn.setTextSize(14f);
        okBtn.setTypeface(Typeface.DEFAULT_BOLD);
        okBtn.setGravity(Gravity.CENTER);
        okBtn.setBackground(cardBg(Color.parseColor("#2563EB"), 22, false));
        LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        oLp.leftMargin = dp(8);
        btnRow.addView(okBtn, oLp);
        card.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dialog = new AlertDialog.Builder(this).setView(card).create();

        attachSpringTap(cancelBtn, dialog::dismiss);
        attachSpringTap(okBtn, () -> {
            String h = ipInput.getText().toString().trim();
            int p = 18191;
            try {
                p = Integer.parseInt(portInput.getText().toString().trim());
            } catch (Exception ignored) {
                Toast.makeText(this, "端口无效，请填写 1-65535", Toast.LENGTH_SHORT).show();
                return;
            }
            if (p < 1 || p > 65535) {
                Toast.makeText(this, "端口必须在 1-65535 之间", Toast.LENGTH_SHORT).show();
                return;
            }
            String t = tokenInput.getText().toString().trim();
            if (!h.isEmpty()) {
                dialog.dismiss();
                saveAndConnect(h, p, t);
            }
        });

        attachSpringTap(scanBtn, () -> {
            scanBtn.setText("搜索中...");
            scanBtn.setEnabled(false);
            hostsContainer.removeAllViews();
            hostsContainer.setVisibility(View.GONE);
            DiscoveryClient.discoverAsync(getApplicationContext(), 18192, currentHost, hosts -> ui.post(() -> {
                if (isFinishing() || isDestroyed() || replacedByNewInstance || !dialog.isShowing()) return;
                scanBtn.setText("自动搜索电脑");
                scanBtn.setEnabled(true);
                if (hosts.isEmpty()) {
                    Toast.makeText(this, "未搜到局域网电脑", Toast.LENGTH_SHORT).show();
                    return;
                }
                hostsContainer.setVisibility(View.VISIBLE);
                for (DiscoveryClient.HostOffer offer : hosts) {
                    TextView row = new TextView(this);
                    row.setText("●  " + offer.name + "  (" + offer.host + ":" + offer.port + ")");
                    row.setTextColor(Color.WHITE);
                    row.setTextSize(12.5f);
                    row.setSingleLine(true);
                    row.setEllipsize(TextUtils.TruncateAt.END);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setBackground(cardBg(Color.parseColor("#16233B"), 16, true));
                    row.setPadding(dp(12), dp(9), dp(12), dp(9));
                    LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rLp.bottomMargin = dp(6);
                    attachSpringTap(row, () -> {
                        dialog.dismiss();
                        saveAndConnect(offer.host, offer.port, "");
                    });
                    hostsContainer.addView(row, rLp);
                }
            }));
        });

        attachSpringTap(usbBtn, () -> {
            ipInput.setText("127.0.0.1");
            portInput.setText("18191");
            dialog.dismiss();
            saveAndConnect("127.0.0.1", 18191, "");
        });

        styleDarkDialog(dialog, card, 560);
    }

    // ---------------------------------------------------------------------
    // Native Android app launcher (PackageManager backed)
    // ---------------------------------------------------------------------

    /** Hidden entries without a LAUNCHER activity: explicit package -> activity
     *  mappings for the UIs that actually work on this device. */
    private static final String[][] EXTRA_HIDDEN_APPS = new String[][]{
            // LX04 封装的米家设备页（语音音箱壳内的 smart home 面板）
            {"com.xiaomi.micolauncher", "com.xiaomi.micolauncher.module.miot.MiotMainActivity", "米家"},
    };

    /** Scan the launcher activities installed on this device. */
    private void refreshLocalApps(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && !localApps.isEmpty() && now - localAppsTs < 60000L) return;
        localApps.clear();
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            java.util.Set<String> seen = new java.util.HashSet<>();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            final String selfPkg = getPackageName();
            for (ResolveInfo ri : ris) {
                if (ri == null || ri.activityInfo == null) continue;
                DeviceApp app = new DeviceApp();
                app.pkg = ri.activityInfo.packageName == null ? "" : ri.activityInfo.packageName;
                app.activity = ri.activityInfo.name == null ? "" : ri.activityInfo.name;
                if (app.pkg.isEmpty() || app.pkg.equals(selfPkg) || app.activity.isEmpty()) continue;
                String key = app.pkg + "/" + app.activity;
                if (!seen.add(key)) continue;
                CharSequence cs = ri.loadLabel(pm);
                app.label = cs == null ? app.pkg : cs.toString().trim();
                if (app.label.isEmpty()) app.label = app.pkg;
                localApps.add(app);
            }
            // Hidden entries (no LAUNCHER category): fixed package/activity/label rows.
            for (String[] hidden : EXTRA_HIDDEN_APPS) {
                String pkg = hidden[0], act = hidden[1], label = hidden[2];
                if (pkg.equals(selfPkg)) continue;
                try {
                    android.content.pm.PackageInfo pi = pm.getPackageInfo(pkg, 0);
                    if (pi == null || pi.applicationInfo == null) continue;
                    if (pm.getLaunchIntentForPackage(pkg) != null && !pkg.equals("com.xiaomi.micolauncher")) {
                        // package has a real launcher entry already; skip unless it's
                        // micolauncher whose home is not the mijia page
                        continue;
                    }
                    DeviceApp app = new DeviceApp();
                    app.pkg = pkg;
                    app.activity = act;
                    app.label = label;
                    app.bundledIcon = true;
                    localApps.add(app);
                } catch (Exception ignored) {
                }
            }
            Collections.sort(localApps, (a, b) -> a.label.compareToIgnoreCase(b.label));
            localAppsTs = now;
        } catch (Exception ignored) {
        }
    }

    private JSONArray buildDeviceAppsJson() {
        refreshLocalApps(false);
        JSONArray arr = new JSONArray();
        try {
            for (DeviceApp app : localApps) {
                JSONObject o = new JSONObject();
                o.put("package", app.pkg);
                o.put("activity", app.activity);
                o.put("label", app.label);
                arr.put(o);
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private void openAppDrawer() {
        openAppDrawerFrom(null);
    }

    private void openAppDrawerFrom(View anchor) {
        if (anchor != null && gridHost != null && gridHost.getWidth() > 0 && gridHost.getHeight() > 0) {
            int[] aLoc = new int[2];
            int[] hLoc = new int[2];
            anchor.getLocationOnScreen(aLoc);
            gridHost.getLocationOnScreen(hLoc);
            float cx = aLoc[0] + anchor.getWidth() * 0.5f - hLoc[0];
            float cy = aLoc[1] + anchor.getHeight() * 0.5f - hLoc[1];
            appDrawerPivotX = Math.max(0f, Math.min(1f, cx / gridHost.getWidth()));
            appDrawerPivotY = Math.max(0f, Math.min(1f, cy / gridHost.getHeight()));
        } else {
            appDrawerPivotX = 0.5f;
            appDrawerPivotY = 0.5f;
        }
        refreshLocalApps(true);
        if (localApps.isEmpty()) {
            showFeedback("未找到可启动的应用");
            return;
        }
        appDrawerMode = true;
        fullscreenMediaMode = false;
        flipClockMode = false;
        renderCurrentView();
    }

    private void closeAppDrawer() {
        if (!appDrawerMode) return;
        Runnable goBack = () -> {
            appDrawerMode = false;
            renderCurrentView();
        };
        if (gridHost != null && gridHost.getChildCount() > 0) {
            View cur = gridHost.getChildAt(0);
            cur.animate().cancel();
            cur.setPivotX(cur.getWidth() * appDrawerPivotX);
            cur.setPivotY(cur.getHeight() * appDrawerPivotY);
            cur.animate()
                    .scaleX(0.52f)
                    .scaleY(0.52f)
                    .alpha(0f)
                    .setInterpolator(new DecelerateInterpolator(1.8f))
                    .setDuration(220)
                    .withEndAction(goBack)
                    .start();
        } else {
            goBack.run();
        }
    }

    private void launchLocalApp(String pkg, String activity) {
        android.util.Log.i("DroidDeckDrawer", "launchLocalApp " + pkg + " act=" + activity);
        if (pkg == null || pkg.trim().isEmpty()) {
            showFeedback("应用包名为空");
            return;
        }
        // Hidden system activities are not exported (e.g. 米家): launch via root helper.
        // Keep DroidDeck alive in the background (with userExit=true so reFrontCheck does not
        // pull us back over the app, and HomeGuardService pinned so guard=1 won't cold-restart us).
        // Pressing HOME returns to DroidDeck immediately and clears userExit in onWindowFocusChanged.
        if (activity != null && !activity.trim().isEmpty()) {
            launchedExternalApp = true;
            if (appDrawerMode) {
                appDrawerMode = false;
                renderCurrentView();
            }
            showFeedback("正在启动 · " + (labelForPkg(pkg)));
            sendHelperCommandAsync(pkg, activity, null);
            return;
        }
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(pkg.trim());
            if (intent == null) {
                showFeedback("无法启动 · " + pkg);
                return;
            }
            launchedExternalApp = true;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            launchedExternalApp = false;
            showFeedback("启动失败 · " + (e.getMessage() != null ? e.getMessage() : pkg));
        }
    }

    /** Try the root helper daemon on 127.0.0.1:18199 (installed by the PC via adb:
     *  /data/local/tmp/miot_helper.sh, runs `am start` as root). */
    private boolean launchViaLocalHelper(String pkg, String activity) {
        try {
            java.net.Socket sock = new java.net.Socket();
            sock.connect(new java.net.InetSocketAddress("127.0.0.1", 18199), 800);
            sock.setSoTimeout(4000);
            java.io.OutputStream out = sock.getOutputStream();
            java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(sock.getInputStream()));
            out.write((pkg + "|" + (activity != null ? activity : "") + "\n").getBytes("UTF-8"));
            out.flush();
            String resp = in.readLine();
            sock.close();
            if ("OK".equals(resp)) {
                showFeedback("已启动 · " + pkg);
                return true;
            }
        } catch (Exception ignored) {
            // helper not running (PC didn't install it / device rebooted) → fall through
        }
        return false;
    }

    private String labelForPkg(String pkg) {
        for (DeviceApp a : localApps) {
            if (a.pkg != null && a.pkg.equals(pkg)) return a.label;
        }
        return pkg;
    }

    /** Fire-and-forget helper send on a worker thread: returns immediately so the UI
     *  feels instant (the launched app covers the screen on success anyway). */
    private void sendHelperCommandAsync(String pkg, String activity, Runnable onSent) {
        final String fPkg = pkg != null ? pkg.trim() : "";
        final String fAct = activity != null ? activity.trim() : "";
        if (!fPkg.matches("[a-zA-Z0-9._]+") || !fAct.matches("[a-zA-Z0-9._$]+")) {
            ui.post(() -> {
                launchedExternalApp = false;
                showFeedback("应用参数无效");
            });
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            boolean triedBootstrap = false;
            for (int attempt = 0; attempt < 3 && !ok; attempt++) {
                java.net.Socket sock = null;
                try {
                    if (attempt > 0) Thread.sleep(300);
                    sock = new java.net.Socket();
                    sock.connect(new java.net.InetSocketAddress("127.0.0.1", 18199), 1500);
                    sock.setSoTimeout(4000);
                    java.io.OutputStream out = sock.getOutputStream();
                    out.write((fPkg + "|" + fAct + "\n").getBytes("UTF-8"));
                    out.flush();
                    java.io.BufferedReader in = new java.io.BufferedReader(
                            new java.io.InputStreamReader(sock.getInputStream()));
                    String resp = in.readLine();
                    ok = "OK".equals(resp);
                } catch (Exception ignored) {
                    if (!triedBootstrap) {
                        triedBootstrap = true;
                        LocalAdbBootstrap.ensureBlocking(true);
                    }
                } finally {
                    if (sock != null) {
                        try { sock.close(); } catch (Exception ignored) {}
                    }
                }
            }
            final boolean sent = ok;
            if (onSent != null) ui.post(() -> { if (sent) onSent.run(); });
            if (!sent) {
                ui.post(() -> {
                    launchedExternalApp = false;
                    try {
                        java.io.FileWriter fw = new java.io.FileWriter("/data/local/tmp/droiddeck_guard", false);
                        fw.write("1");
                        fw.close();
                    } catch (Exception ignored) {
                    }
                    showFeedback("启动失败 · helper 不可达");
                    renderCurrentView();
                });
            }
        }, "HelperLaunch").start();
    }

    /** Ask the PC server to start a device activity via ADB (shell can bypass
     *  the exported check that blocks normal third-party launches). */
    private void requestServerLaunch(String pkg, String activity) {
        if (!connected || ws == null) {
            showFeedback("启动失败 · 需要电脑端在线 (ADB)");
            return;
        }
        try {
            JSONObject m = new JSONObject();
            m.put("type", "launch_app");
            m.put("package", pkg);
            m.put("activity", activity != null ? activity : "");
            ws.sendText(m.toString());
        } catch (Exception ignored) {
        }
    }

    private Bitmap loadLocalAppIcon(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        if (localAppIcons.containsKey(pkg)) return localAppIcons.get(pkg);
        Bitmap bmp = null;
        try {
            Drawable d = getPackageManager().getApplicationIcon(pkg);
            if (d != null) {
                int sz = dp(56);
                bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(bmp);
                d.setBounds(0, 0, sz, sz);
                d.draw(cv);
            }
        } catch (Exception ignored) {
        }
        localAppIcons.put(pkg, bmp);
        return bmp;
    }

    /** Full-screen app grid. */
    private void renderAppDrawer() {
        gridHost.removeAllViews();
        clearBindings();

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setBackgroundColor(Color.parseColor("#0B0B0E"));
        wrap.setPadding(dp(8), dp(5), dp(8), dp(7));
        wrap.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Same spring zoom-in animation as the fullscreen music vinyl page, anchored at the clicked 应用 button/tile.
        wrap.setScaleX(0.58f);
        wrap.setScaleY(0.58f);
        wrap.setAlpha(0.2f);
        wrap.post(() -> {
            wrap.setPivotX(wrap.getWidth() * appDrawerPivotX);
            wrap.setPivotY(wrap.getHeight() * appDrawerPivotY);
            wrap.animate().scaleX(1f).scaleY(1f).alpha(1f)
                    .setInterpolator(new OvershootInterpolator(0.85f))
                    .setDuration(300).start();
        });

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)));
        View back = makeTopPill("‹ 返回", v -> closeAppDrawer());
        back.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(24)));
        head.addView(back);
        TextView title = new TextView(this);
        title.setText("应用列表 · " + (localApps.isEmpty() ? "0" : String.valueOf(localApps.size())) + " 个");
        title.setTextColor(Color.parseColor("#A1A1AA"));
        title.setTextSize(11);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(8), 0, 0, 0);
        title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(title);
        wrap.addView(head);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);

        final int cols = 5;
        LinearLayout row = null;
        for (int i = 0; i < localApps.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER);
                rows.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            row.addView(buildAppDrawerCell(localApps.get(i)), cellParams(cols));
        }
        // Fill the last row so cells stay aligned
        if (row != null) {
            int filled = localApps.size() % cols;
            if (filled != 0) {
                for (int i = filled; i < cols; i++) {
                    View spacer = new View(this);
                    row.addView(spacer, cellParams(cols));
                }
            }
        }
        wrap.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        gridHost.addView(wrap);
        refreshLiveMetrics();
    }

    private LinearLayout.LayoutParams cellParams(int cols) {
        return new LinearLayout.LayoutParams(0, dp(84), 1f);
    }

    private View buildAppDrawerCell(DeviceApp app) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(2), dp(4), dp(2), dp(4));

        View iconSlot;
        android.graphics.drawable.Drawable bundled = null;
        if (app.bundledIcon && app.label != null && app.label.startsWith("米家")) {
            bundled = getResources().getDrawable(R.drawable.ic_mijia);
        }
        if (bundled != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(bundled);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iconSlot = iv;
        } else {
            Bitmap bmp = loadLocalAppIcon(app.pkg);
            if (bmp != null) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(bmp);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iconSlot = iv;
            } else {
                iconSlot = new BentoWidgets.VectorIconView(this, "apps", Color.parseColor("#A1A1AA"));
            }
        }
        cell.addView(iconSlot, new LinearLayout.LayoutParams(dp(60), dp(60)));

        TextView lbl = new TextView(this);
        lbl.setText(app.label);
        lbl.setTextColor(Color.parseColor("#D4D4D8"));
        lbl.setTextSize(9.5f);
        lbl.setGravity(Gravity.CENTER);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        lbl.setPadding(0, dp(2), 0, 0);
        cell.addView(lbl, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        cell.setOnClickListener(v -> {
            android.util.Log.i("DroidDeckDrawer", "click " + app.pkg);
            launchLocalApp(app.pkg, app.activity);
        });
        return cell;
    }

    /** Dedicated launcher widget card; with app_package set it launches that app,
     *  otherwise it opens the full app drawer. */
    private String[] parseHostPort(String raw) {
        String s = raw != null ? raw.trim() : "";
        if (s.isEmpty()) return new String[]{"", "18191"};
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int colon = s.lastIndexOf(':');
        if (colon > 0 && colon < s.length() - 1) {
            String pStr = s.substring(colon + 1).trim();
            try {
                int p = Integer.parseInt(pStr);
                if (p >= 1 && p <= 65535) {
                    return new String[]{s.substring(0, colon).trim(), String.valueOf(p)};
                }
            } catch (Exception ignored) {
            }
        }
        return new String[]{s.trim(), "18191"};
    }

    private void updatePcSwitchVisuals() {
        for (PcSwitchBinding pb : pcSwitchBindings) {
            boolean isCurrent = connected && !pb.host.isEmpty()
                    && pb.host.equalsIgnoreCase(currentHost) && pb.port == currentPort;
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(pb.baseColor);
            bg.setCornerRadius(dp(16));
            if (isCurrent) {
                bg.setStroke(dp(2), Color.WHITE);
            } else {
                bg.setStroke(1, Color.parseColor("#1FFFFFFF"));
            }
            pb.card.setBackground(bg);

            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            if (isCurrent) {
                dotBg.setColor(Color.parseColor("#22C55E"));
                dotBg.setStroke(dp(2), Color.WHITE);
            } else if (Boolean.TRUE.equals(pb.online)) {
                dotBg.setColor(Color.WHITE);
                dotBg.setStroke(dp(2), Color.parseColor("#66FFFFFF"));
            } else {
                dotBg.setColor(Color.parseColor("#66FFFFFF"));
                dotBg.setStroke(dp(1), Color.parseColor("#33FFFFFF"));
            }
            pb.statusDot.setBackground(dotBg);
        }
    }

    private void probePcSwitchHosts() {
        if (pcSwitchBindings.isEmpty() || isFinishing() || isDestroyed() || replacedByNewInstance) {
            return;
        }
        if (pcSwitchProbing) {
            ui.postDelayed(pcSwitchProbeTask, 4000L);
            return;
        }
        final int gen = pcSwitchGen;
        final List<String> targets = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        for (PcSwitchBinding pb : pcSwitchBindings) {
            if (!pb.host.isEmpty()) {
                String k = pb.host + ":" + pb.port;
                if (seen.add(k)) targets.add(k);
            }
        }
        if (targets.isEmpty()) {
            ui.postDelayed(pcSwitchProbeTask, 4000L);
            return;
        }
        pcSwitchProbing = true;
        Thread t = new Thread(() -> {
            final Map<String, Boolean> status = new HashMap<>();
            for (String key : targets) {
                int idx = key.lastIndexOf(':');
                String h = idx > 0 ? key.substring(0, idx) : key;
                int p = 18191;
                if (idx > 0) {
                    try { p = Integer.parseInt(key.substring(idx + 1)); } catch (Exception ignored) {}
                }
                boolean ok = false;
                java.net.Socket s = null;
                try {
                    s = new java.net.Socket();
                    s.connect(new java.net.InetSocketAddress(h, p), 180);
                    ok = true;
                } catch (Exception ignored) {
                } finally {
                    if (s != null) {
                        try { s.close(); } catch (Exception ignored) {}
                    }
                }
                status.put(key, ok);
            }
            ui.post(() -> {
                pcSwitchProbing = false;
                if (gen != pcSwitchGen || isFinishing() || isDestroyed() || replacedByNewInstance) return;
                for (PcSwitchBinding pb : pcSwitchBindings) {
                    String k = pb.host + ":" + pb.port;
                    if (status.containsKey(k)) {
                        pb.online = status.get(k);
                    }
                }
                updatePcSwitchVisuals();
                if (!pcSwitchBindings.isEmpty()) {
                    ui.removeCallbacks(pcSwitchProbeTask);
                    ui.postDelayed(pcSwitchProbeTask, 4000L);
                }
            });
        }, "DDPcProbe");
        t.setDaemon(true);
        t.start();
    }

    private View buildPcSwitchCard(DeckModels.ButtonItem b) {
        final String[] hp = parseHostPort(b.pcHost);
        final String targetHost = hp[0];
        final int targetPort = Integer.parseInt(hp[1]);
        final int baseColor = safeColor(b.color, "#F97316");
        final String displayName = (b.label != null && !b.label.trim().isEmpty()) ? b.label.trim() : "未命名电脑";

        FrameLayout card = new FrameLayout(this);
        card.setPadding(dp(8), dp(8), dp(8), dp(8));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);

        final BentoWidgets.VectorIconView icon = new BentoWidgets.VectorIconView(
                this, (b.icon != null && !b.icon.isEmpty()) ? b.icon : "monitor", Color.WHITE);
        int iconDp = b.rowSpan >= 2 && b.colSpan >= 2 ? 38 : 28;
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(dp(iconDp), dp(iconDp));
        iLp.bottomMargin = dp(4);
        center.addView(icon, iLp);

        TextView nameTv = new TextView(this);
        nameTv.setText(displayName);
        nameTv.setTextColor(Color.WHITE);
        nameTv.setTextSize(b.colSpan >= 2 ? 13.5f : 11.5f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        nameTv.setGravity(Gravity.CENTER);
        center.addView(nameTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView addrTv = new TextView(this);
        addrTv.setText(targetHost.isEmpty() ? "未设置地址" : (targetHost + ":" + targetPort));
        addrTv.setTextColor(Color.parseColor("#CCFFFFFF"));
        addrTv.setTextSize(9.5f);
        addrTv.setSingleLine(true);
        addrTv.setEllipsize(TextUtils.TruncateAt.END);
        addrTv.setGravity(Gravity.CENTER);
        addrTv.setVisibility(b.rowSpan >= 2 ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aLp.topMargin = dp(2);
        center.addView(addrTv, aLp);

        card.addView(center, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        View dot = new View(this);
        FrameLayout.LayoutParams dLp = new FrameLayout.LayoutParams(dp(11), dp(11), Gravity.TOP | Gravity.END);
        card.addView(dot, dLp);

        PcSwitchBinding pb = new PcSwitchBinding();
        pb.card = card;
        pb.nameView = nameTv;
        pb.addrView = addrTv;
        pb.statusDot = dot;
        pb.host = targetHost;
        pb.port = targetPort;
        pb.baseColor = baseColor;
        pcSwitchBindings.add(pb);
        updatePcSwitchVisuals();

        attachSpringTap(card, () -> {
            if (targetHost.isEmpty()) {
                showFeedback("请先在控制台填写目标电脑 IP:端口");
                return;
            }
            if (connected && targetHost.equalsIgnoreCase(currentHost) && targetPort == currentPort) {
                showFeedback("已连接到 " + displayName);
                return;
            }
            showFeedback("正在切换到 " + displayName + " ...");
            saveAndConnect(targetHost, targetPort, tokenForHost(targetHost, targetPort));
        });

        ui.removeCallbacks(pcSwitchProbeTask);
        ui.postDelayed(pcSwitchProbeTask, 200L);
        return card;
    }

    private View buildAppLauncherCard(DeckModels.ButtonItem b) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(cardBg(safeColor(b.color, "#18181C"), 16, true));
        card.setPadding(dp(6), dp(8), dp(6), dp(8));

        final String pkg = b.appPackage != null ? b.appPackage.trim() : "";
        final ImageView iconView;
        android.graphics.drawable.Drawable bundledCard = null;
        if (!pkg.isEmpty() && (pkg.equals("com.xiaomi.micolauncher") || pkg.equals("com.xiaomi.smarthome"))) {
            // 米家 hidden entries get the bundled mijia glyph unless another card already
            // customized an image; distinguish by label
            if (b.label != null && b.label.startsWith("米家")) {
                bundledCard = getResources().getDrawable(R.drawable.ic_mijia);
            }
        }
        if (!pkg.isEmpty()) {
            Bitmap bmp = (bundledCard != null) ? null : loadLocalAppIcon(pkg);
            final ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            if (bundledCard != null) {
                iv.setImageDrawable(bundledCard);
            } else if (bmp != null) {
                iv.setImageBitmap(bmp);
            } else if (!b.iconImage.isEmpty() && customIcons.containsKey(b.iconImage)) {
                iv.setImageBitmap(customIcons.get(b.iconImage));
            } else {
                iv.setImageBitmap(null);
            }
            int sz = dp(56);
            card.addView(iv, new LinearLayout.LayoutParams(sz, sz));
            iconView = iv;
        } else {
            BentoWidgets.VectorIconView v = new BentoWidgets.VectorIconView(this, "apps", Color.WHITE);
            int sz = dp(38);
            card.addView(v, new LinearLayout.LayoutParams(sz, sz));
            iconView = null;
        }

        TextView lbl = new TextView(this);
        lbl.setText(!b.label.isEmpty() ? b.label : (pkg.isEmpty() ? "应用" : pkg));
        lbl.setTextColor(Color.WHITE);
        lbl.setTextSize(11f);
        lbl.setTypeface(Typeface.DEFAULT_BOLD);
        lbl.setGravity(Gravity.CENTER);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        lbl.setPadding(0, dp(5), 0, 0);
        card.addView(lbl);

        attachSpringTap(card, () -> {
            if ("local:connect".equals(pkg)) {
                showConnectDialog();
                return;
            }
            if (pkg.isEmpty()) {
                openAppDrawerFrom(card);
            } else {
                launchLocalApp(pkg, b.appActivity);
            }
        });
        return card;
    }

    private int safeColor(String hex, String fallbackHex) {
        try {
            return Color.parseColor(hex);
        } catch (Exception e) {
            return Color.parseColor(fallbackHex);
        }
    }
}
