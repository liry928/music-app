package com.liry.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.File;
import java.io.InputStream;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 前台服务：持有 MediaPlayer、MediaSession 与通知栏控制。
 *
 * 队列模型：
 *   base   —— 当前播放列表（从哪个列表点歌，就把那个列表整个装进来），显示顺序始终保持原顺序。
 *             「下一首播放」= 把歌插进 base：位置在当前播放（或最近播放）那首的后面，
 *             插进来后它就是播放列表的一员，播完不会消失。
 *   upNext —— 旧版插队队列，只用于迁移旧状态；新的「下一首播放」不再往里放歌。
 * 单曲循环只重复当前歌曲；随机模式只在需要从 base 取歌时随机。
 */
public class PlaybackService extends Service {

    public static final String ACTION_CMD = "com.liry.music.CMD";
    public static final String EXTRA_CMD = "cmd";
    public static final String EXTRA_ARG = "arg";
    public static final String STATE_EVENT = "com.liry.music.STATE";
    public static final String EXTRA_EVENT = "event";
    public static final String PREF_NAME = "music_prefs";
    public static final String PREF_STATE = "service_state";
    public static final String PREF_STATS = "play_stats";

    private static final String CHANNEL_ID = "music_playback";
    private static final int NOTIF_ID = 1001;

    public static final String MODE_SEQUENCE = "sequence";
    public static final String MODE_SINGLE = "single";
    public static final String MODE_SHUFFLE = "shuffle";

    private static volatile PlaybackService instance = null;

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private HandlerThread loadThread;
    private Handler loadHandler;          // 后台线程：MediaPlayer 的 reset/setDataSource 放在这里，不卡界面
    private volatile boolean loadBusy = false;     // 正在后台加载（reset/setDataSource + prepareAsync），此时主线程不碰 player
    private volatile int prepToken = -1;          // 已经调用过 prepareAsync 的那次加载
    private volatile int loadToken = 0;   // 每次加载的序号，旧任务/旧回调整体失效
    private volatile boolean loadErrorPending = false;   // 加载期间收到的 onError，等加载流程走完再处理
    private int pendingErrWhat = 0;
    private int pendingErrExtra = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            checkTimer();
            accumulatePlayTime();
            emitState("tick");
            handler.postDelayed(this, 500);
        }
    };

    private List<String> baseUris = new ArrayList<>();
    private List<String> baseTitles = new ArrayList<>();
    private List<String> upNextUris = new ArrayList<>();
    private List<String> upNextTitles = new ArrayList<>();
    private int baseIndex = -1;          // 当前播放的 base 下标；播放插队歌曲或已被移除时为 -1
    private int baseNext = 0;            // 顺序模式下，base 中下一首的下标
    private boolean baseNextRandom = false;
    private int lastBaseIndex = -1;      // 最近一次播放的 base 下标，随机时用来避免重复
    private boolean curFromUpNext = false;
    private boolean orphan = false;      // 当前歌曲已从 base 移除，但仍继续播完
    private int orphanAt = -1;           // 当前歌被移除前在 base 里的下标，用来继续「下一首播放」的定位
    // 随机模式下，刚用「下一首播放」插进来的一段歌仍需按插入顺序连播完，再恢复随机
    private int seqRunStart = -1;
    private int seqRunEnd = -1;
    private String curUri = "";
    private String curTitle = "";
    private String mode = MODE_SEQUENCE;
    private boolean playing = false;
    private boolean seeking = false;
    private boolean pauseByFocusLoss = false;
    private boolean ducked = false;
    private boolean allowAudioShare = false;  // 允许与其他应用同时播放：不申请 / 不响应音频焦点
    private float playbackSpeed = 1.0f;       // 本次运行内有效，进程重启回到 1.0
    private boolean pendingPlayAfterSeek = false;
    private int errorRetries = 0;
    private boolean switching = false;   // onCompletion 正在切歌，忽略重复触发
    private boolean foregroundStarted = false;
    private int duration = 0;
    private int position = 0;
    private String artist = "";
    private boolean hasArtwork = false;
    private Bitmap artworkBitmap = null;
    private boolean artLoading = false;
    private int artToken = 0;
    private String metaUri = "";
    private String artUri = "";
    private final java.util.concurrent.ExecutorService metaExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final Random random = new Random();

    // 播放统计：sid -> {累计播放毫秒, 播放次数}；同一首歌改名后仍记在一起
    private final java.util.HashMap<String, long[]> playStats = new java.util.HashMap<>();
    private String statUri = "";
    private String statSid = "";
    private long statSessionMs = 0;
    private boolean statCounted = false;
    private int statTicks = 0;
    private boolean statsDirty = false;
    private long lastTickAt = 0;

    // 定时关闭（只在本次服务运行期间有效，不持久化）
    private long timerEndAt = 0;             // 到点时刻（elapsedRealtime）
    private boolean timerFinishSong = false; // 到点后等当前歌曲播完再停
    private boolean timerPendingSongEnd = false; // 已到点，等 onCompletion

    public static boolean isRunning() {
        return instance != null;
    }

    public static void cmd(Context ctx, String command, String arg) {
        // 服务已在运行：直接投递到主线程，避免每次点击都走 startService→onStartCommand 的队列延迟
        if (instance != null) {
            final PlaybackService svc = instance;
            final String c = command;
            final String a = arg == null ? "" : arg;
            svc.handler.post(new Runnable() {
                @Override
                public void run() {
                    svc.handle(c, a);
                }
            });
            return;
        }
        Intent i = new Intent(ctx, PlaybackService.class);
        i.setAction(ACTION_CMD);
        i.putExtra(EXTRA_CMD, command);
        i.putExtra(EXTRA_ARG, arg == null ? "" : arg);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        AppLog.init(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        allowAudioShare = getSharedPreferences(PREF_NAME, MODE_PRIVATE)
                .getBoolean("allow_audio_share", false);
        loadThread = new HandlerThread("player-load");
        loadThread.start();
        loadHandler = new Handler(loadThread.getLooper());
        player = new MediaPlayer();
        player.setAudioStreamType(AudioManager.STREAM_MUSIC);
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mp) {
                synchronized (PlaybackService.this) {
                    if (loadBusy || prepToken != loadToken) return;   // 新一次加载还在后台进行，这条是旧的
                    seeking = false;
                    duration = mp.getDuration();
                    pendingPlayAfterSeek = position > 0 && position < duration;
                    if (pendingPlayAfterSeek) {
                        try { mp.seekTo(position); } catch (Exception ignored) { pendingPlayAfterSeek = false; }
                    } else if (playing) {
                        if (startPlayback(mp)) { /* started */ }
                    }
                    updateMetadata();
                    emitState("track");
                    updateNotification();
                }
            }
        });
        player.setOnSeekCompleteListener(new MediaPlayer.OnSeekCompleteListener() {
            @Override
            public void onSeekComplete(MediaPlayer mp) {
                synchronized (PlaybackService.this) {
                    if (pendingPlayAfterSeek) {
                        pendingPlayAfterSeek = false;
                        if (playing) startPlayback(mp);
                        emitState("play");
                    }
                    if (ducked) { /* 音量已压低，保持 */ }
                }
            }
        });
        player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                synchronized (PlaybackService.this) {
                    if (switching) return;
                    switching = true;
                    try {
                        if (timerPendingSongEnd) {
                            // 定时「播完整首再停止」：到此为止，不切下一首
                            timerPendingSongEnd = false;
                            timerEndAt = 0;
                            playing = false;
                            position = 0;
                            try { player.seekTo(0); } catch (Exception ignored) {}
                            emitState("play");
                            updateNotification();
                            return;
                        }
                        if (MODE_SINGLE.equals(mode)) {
                            loadCurrent(true, 0);   // 单曲循环：永远重复当前这首
                        } else {
                            playBaseNext(true);
                        }
                    } finally {
                        switching = false;
                    }
                }
            }
        });
        player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                synchronized (PlaybackService.this) {
                    if (loadBusy) {
                        // 加载期间 MediaPlayer 报错：先记下，等这次加载流程结束后统一处理
                        loadErrorPending = true;
                        pendingErrWhat = what;
                        pendingErrExtra = extra;
                        AppLog.i("Play", "onError during load what=" + what + " extra=" + extra + "（稍后统一处理）");
                        return true;
                    }
                    handlePlayerError(mp, what, extra);
                }
                return true;
            }
        });
        setupSession();
        createChannel();
        loadStats();
        handler.post(ticker);
    }

    // MediaPlayer 报错：可恢复的（如 seek 到末尾）按当前位置重载一次，其余报错结束本次播放
    private void handlePlayerError(MediaPlayer mp, int what, int extra) {
        AppLog.e("Play", "MediaPlayer onError what=" + what + " extra=" + extra
                + " uri=" + curUri + " pos=" + position + " retry=" + errorRetries);
        pendingPlayAfterSeek = false;
        seeking = false;
        boolean retry = errorRetries < 1 && !curUri.isEmpty();
        errorRetries++;
        boolean wasPlaying = playing;
        try { mp.reset(); } catch (Exception ignored) {}
        if (retry) {
            // 可恢复错误（如 seek 到末尾触发）：按当前位置重载一次，保持原来的播放状态
            final int pos = Math.max(0, position);
            playing = false;
            loadCurrent(wasPlaying, pos);
        } else {
            playing = false;
            emitState("error");
            errorRetries = 0;
        }
    }

    private void setupSession() {
        Intent act = new Intent(Intent.ACTION_MAIN);
        act.setClassName(getPackageName(), "com.liry.music.MainActivity");
        act.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, act,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        session = new MediaSession(this, "com.liry.music.session");
        session.setSessionActivity(pi);
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { synchronized (PlaybackService.this) { setPlaying(true); } }
            @Override public void onPause() { synchronized (PlaybackService.this) { setPlaying(false); } }
            @Override public void onStop() { synchronized (PlaybackService.this) { setPlaying(false); } }
            @Override public void onSkipToNext() { synchronized (PlaybackService.this) { next(); } }
            @Override public void onSkipToPrevious() { synchronized (PlaybackService.this) { prev(); } }
            @Override public void onSeekTo(long pos) { synchronized (PlaybackService.this) { seek((int) pos); } }
        });
        session.setActive(true);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "音乐播放",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService 后必须 5 秒内进前台，先补一条通知
        if (!foregroundStarted) updateNotification();
        if (intent != null && ACTION_CMD.equals(intent.getAction())) {
            handle(intent.getStringExtra(EXTRA_CMD), intent.getStringExtra(EXTRA_ARG));
        }
        return START_STICKY;
    }

    private void handle(String cmd, String arg) {
        synchronized (this) {
            if (cmd == null) return;
            if ("setList".equals(cmd)) {
                try {
                    JSONObject o = new JSONObject(arg);
                    baseUris = toList(o.optJSONArray("uris"));
                    baseTitles = toList(o.optJSONArray("titles"));
                    upNextUris = new ArrayList<>();
                    upNextTitles = new ArrayList<>();
                    seqRunStart = -1;
                    seqRunEnd = -1;
                    mode = o.optString("mode", mode);
                    int idx = o.optInt("index", 0);
                    boolean autoPlay = o.optBoolean("autoPlay", true);
                    if (baseUris.isEmpty()) {
                        stopPlayback();
                        emitState("track");
                    } else {
                        playBase(Math.max(0, Math.min(idx, baseUris.size() - 1)), autoPlay);
                    }
                } catch (Exception e) {
                    emitState("error");
                }
            } else if ("playAt".equals(cmd)) {
                try { playBase(Integer.parseInt(arg), true); } catch (Exception ignored) {}
            } else if ("playUpNextAt".equals(cmd)) {
                try { playUpNextAt(Integer.parseInt(arg)); } catch (Exception ignored) {}
            } else if ("insertNext".equals(cmd)) {
                try {
                    JSONObject o = new JSONObject(arg);
                    JSONArray items = o.optJSONArray("items");
                    List<String> us = new ArrayList<>();
                    List<String> ts = new ArrayList<>();
                    if (items != null) {
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject it = items.optJSONObject(i);
                            if (it == null) continue;
                            String u = it.optString("uri", "");
                            if (u.isEmpty()) continue;
                            us.add(u);
                            ts.add(it.optString("title", ""));
                        }
                    }
                    if (!us.isEmpty()) insertAfterCurrent(us, ts);
                } catch (Exception e) {
                    emitState("error");
                }
            } else if ("removeBase".equals(cmd)) {
                removeBase(arg);
            } else if ("remapUris".equals(cmd)) {
                remapLibraryUris();
            } else if ("removeUpNext".equals(cmd)) {
                int i = upNextUris.indexOf(arg);
                if (i >= 0) {
                    upNextUris.remove(i);
                    upNextTitles.remove(i);
                    emitState("queue");
                }
            } else if ("clearQueue".equals(cmd)) {
                baseUris = new ArrayList<>();
                baseTitles = new ArrayList<>();
                upNextUris = new ArrayList<>();
                upNextTitles = new ArrayList<>();
                baseIndex = -1;
                baseNext = 0;
                baseNextRandom = false;
                lastBaseIndex = -1;
                seqRunStart = -1;
                seqRunEnd = -1;
                if (!curUri.isEmpty()) {
                    orphan = true;
                    orphanAt = -1;
                    curFromUpNext = false;
                }
                emitState("queue");
            } else if ("playPause".equals(cmd)) {
                setPlaying(!playing);
            } else if ("pause".equals(cmd)) {
                setPlaying(false);
            } else if ("next".equals(cmd)) {
                next();
            } else if ("prev".equals(cmd)) {
                prev();
            } else if ("seek".equals(cmd)) {
                try { seek(Integer.parseInt(arg)); } catch (Exception ignored) {}
            } else if ("setMode".equals(cmd)) {
                mode = arg;
                if (!curFromUpNext && baseIndex >= 0) computeBaseNext(baseIndex);
                emitState("mode");
            } else if ("stop".equals(cmd)) {
                setPlaying(false);
                stopForeground(true);
                foregroundStarted = false;
                stopSelf();
            } else if ("state".equals(cmd)) {
                emitState("state");
            } else if ("restore".equals(cmd)) {
                applyRestore();
            } else if ("reloadStats".equals(cmd)) {
                // 恢复备份后重读：直接丢掉内存里的旧统计（不去 saveStats，免得把刚恢复的覆盖回去）
                playStats.clear();
                statsDirty = false;
                loadStats();
                emitState("stats");
            } else if ("refreshArt".equals(cmd)) {
                refreshArtwork();
            } else if ("setTimer".equals(cmd)) {
                try {
                    JSONObject o = new JSONObject(arg == null ? "{}" : arg);
                    int minutes = o.optInt("minutes", 0);
                    timerFinishSong = o.optBoolean("finishSong", false);
                    timerPendingSongEnd = false;
                    if (minutes <= 0) {
                        timerEndAt = 0;
                    } else {
                        timerEndAt = SystemClock.elapsedRealtime() + minutes * 60000L;
                    }
                } catch (Exception ignored) {}
            } else if ("setTimerFinish".equals(cmd)) {
                timerFinishSong = "1".equals(arg) || "true".equals(arg);
            } else if ("setSpeed".equals(cmd)) {
                try { setSpeed(Float.parseFloat(arg)); } catch (Exception ignored) {}
            } else if ("setAllowShare".equals(cmd)) {
                setAllowAudioShare("1".equals(arg) || "true".equals(arg));
            }
        }
    }

    private static List<String> toList(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) out.add(a.optString(i, ""));
        return out;
    }

    // ==================== 播放控制 ====================

    private void computeBaseNext(int idx) {
        if (baseUris.isEmpty()) {
            baseNext = 0;
            baseNextRandom = false;
            return;
        }
        if (MODE_SHUFFLE.equals(mode)) {
            if (seqRunStart >= 0 && idx >= seqRunStart - 1 && idx < seqRunEnd - 1) {
                // 还有「下一首播放」插进来的歌没播完（或正停在插队段前面那首）：先按插入顺序连播
                baseNextRandom = false;
                baseNext = idx + 1;
            } else {
                // 插队的一段已播完（或不在这一段里）：回到随机
                seqRunStart = -1;
                seqRunEnd = -1;
                baseNextRandom = true;
                baseNext = idx;
            }
        } else {
            baseNextRandom = false;
            baseNext = (idx + 1) % baseUris.size();
            // 顺序模式里插队段播完或已经离开它，就清掉记录，免得之后切随机时误用旧区间
            if (seqRunStart >= 0 && (idx < seqRunStart - 1 || idx >= seqRunEnd - 1)) {
                seqRunStart = -1;
                seqRunEnd = -1;
            }
        }
    }

    private void playBase(int idx, boolean autoPlay) {
        if (idx < 0 || idx >= baseUris.size()) return;
        baseIndex = idx;
        lastBaseIndex = idx;
        curFromUpNext = false;
        orphan = false;
        orphanAt = -1;
        curUri = baseUris.get(idx);
        curTitle = baseTitles.get(idx);
        computeBaseNext(idx);
        loadCurrent(autoPlay, 0);
    }

    private void playUpNextHead(boolean autoPlay) {
        if (upNextUris.isEmpty()) return;
        String u = upNextUris.remove(0);
        String t = upNextTitles.remove(0);
        curFromUpNext = true;
        orphan = false;
        baseIndex = -1;
        curUri = u;
        curTitle = t;
        loadCurrent(autoPlay, 0);
    }

    private void playUpNextAt(int idx) {
        if (idx < 0 || idx >= upNextUris.size()) return;
        String u = upNextUris.remove(idx);
        String t = upNextTitles.remove(idx);
        curFromUpNext = true;
        orphan = false;
        baseIndex = -1;
        curUri = u;
        curTitle = t;
        loadCurrent(true, 0);
    }

    private void playBaseNext(boolean autoPlay) {
        if (baseUris.isEmpty()) {
            finishQueue();
            return;
        }
        int idx;
        if (baseNextRandom && baseUris.size() > 1) {
            int guard = 0;
            do {
                idx = random.nextInt(baseUris.size());
                guard++;
            } while (idx == lastBaseIndex && guard < 12);
        } else {
            idx = baseNext;
            if (idx < 0 || idx >= baseUris.size()) idx = 0;
        }
        playBase(idx, autoPlay);
    }

    /**
     * 「下一首播放」：把歌曲插进当前播放列表（base），位置在当前播放那首的后面；
     * 没有可用的当前下标时放到最近播放那首的后面（都没有就放最前）。
     * 插进去的歌就是 base 的成员，播完不会消失。
     * 插完把 baseNext 指到这批的第一首：顺序模式本来就在那儿；随机模式也先连播这一段，之后恢复随机。
     * @return 插入起始下标；没插入返回 -1
     */
    private int insertAfterCurrent(List<String> us, List<String> ts) {
        if (us == null || us.isEmpty()) return -1;
        int at;
        if (baseIndex >= 0 && baseIndex < baseUris.size()) {
            at = baseIndex + 1;
        } else if (orphan && orphanAt >= 0) {
            at = orphanAt;   // 当前歌已被移出列表：插入它原来的位置，也就是下一首之前
        } else if (lastBaseIndex >= 0 && lastBaseIndex < baseUris.size()) {
            at = lastBaseIndex + 1;
        } else {
            at = 0;
        }
        if (at < 0) at = 0;
        if (at > baseUris.size()) at = baseUris.size();
        int count = us.size();
        baseUris.addAll(at, us);
        while (baseTitles.size() < baseUris.size()) baseTitles.add("");
        baseTitles.addAll(at, ts);
        if (baseTitles.size() > baseUris.size()) baseTitles.subList(baseUris.size(), baseTitles.size()).clear();
        if (at <= lastBaseIndex) lastBaseIndex += count;
        if (at < orphanAt) orphanAt += count;
        // 连续插入时把新旧两段并成一个连续区间，保证仍按插入先后连播
        int runStart = at, runEnd = at + count;
        if (seqRunStart >= 0) {
            int oldStart = seqRunStart, oldEnd = seqRunEnd;
            if (at <= oldStart) {
                oldStart += count; oldEnd += count;        // 插到这段前面：整段后移
                runStart = at; runEnd = oldEnd;
            } else if (at <= oldEnd) {
                oldEnd += count;                           // 插到这段里/紧邻后面：并成一段
                runStart = oldStart; runEnd = oldEnd;
            } else {
                runStart = at; runEnd = at + count;        // 旧的一段已经走过：从新位置重新算
            }
        }
        seqRunStart = runStart;
        seqRunEnd = runEnd;
        baseNext = at;
        baseNextRandom = false;
        if (curUri.isEmpty()) {
            playBase(at, true);   // 当前没在播：直接放这批的第一首
            return at;
        }
        emitState("queue");       // 不重载播放器，音乐继续播
        return at;
    }

    private void next() {
        if (!baseUris.isEmpty()) {
            playBaseNext(true);
        } else if (!upNextUris.isEmpty()) {
            playUpNextHead(true);
        } else {
            finishQueue();
        }
    }

    private void prev() {
        if (player != null && !seeking && getCurrentPosition() > 3000) {
            seek(0);
            return;
        }
        if (baseUris.isEmpty()) {
            if (!curUri.isEmpty()) loadCurrent(playing, 0);
            return;
        }
        int target = lastBaseIndex - 1;
        if (target < 0) target = baseUris.size() - 1;
        playBase(target, playing);
    }

    private void removeBase(String uri) {
        int idx = baseUris.indexOf(uri);
        if (idx < 0) return;
        baseUris.remove(idx);
        if (idx < baseTitles.size()) baseTitles.remove(idx);
        if (!curFromUpNext && idx == baseIndex) {
            orphan = true;      // 正在播的歌被移出列表：播完再走
            orphanAt = idx;
            baseIndex = -1;
        } else if (idx < baseIndex) {
            baseIndex--;
        }
        if (idx < lastBaseIndex) lastBaseIndex--;
        else if (idx == lastBaseIndex) lastBaseIndex = -1;
        if (idx < orphanAt) orphanAt--;
        if (!baseNextRandom) {
            if (idx < baseNext) baseNext--;
            if (baseNext >= baseUris.size()) baseNext = 0;
        }
        if (seqRunStart >= 0) {
            if (idx < seqRunStart) { seqRunStart--; seqRunEnd--; }
            else if (idx < seqRunEnd) seqRunEnd--;
            if (seqRunEnd <= seqRunStart) { seqRunStart = -1; seqRunEnd = -1; }
            else if (baseNext >= baseUris.size()) baseNext = 0;
        }
        emitState("queue");
    }

    /** 扫描后发现歌曲 uri 变了（文件夹/文件改名）：把队列里仍指向旧 uri 的条目换成新 uri，
     *  正在播放的那首如果还是同一 sid，就只更新 curUri，不打断播放。 */
    private void remapLibraryUris() {
        SongLibrary lib = SongLibrary.get(this);
        boolean changed = false;
        for (int i = 0; i < baseUris.size(); i++) {
            String old = baseUris.get(i);
            if (!looksLikeUri(old)) continue;
            String sid = lib.sidForUri(old);
            if (sid.isEmpty()) continue;
            String now = lib.uriForSid(sid);
            if (!now.isEmpty() && !now.equals(old)) { baseUris.set(i, now); changed = true; }
        }
        for (int i = 0; i < upNextUris.size(); i++) {
            String old = upNextUris.get(i);
            if (!looksLikeUri(old)) continue;
            String sid = lib.sidForUri(old);
            if (sid.isEmpty()) continue;
            String now = lib.uriForSid(sid);
            if (!now.isEmpty() && !now.equals(old)) { upNextUris.set(i, now); changed = true; }
        }
        if (looksLikeUri(curUri)) {
            String sid = lib.sidForUri(curUri);
            String now = sid.isEmpty() ? "" : lib.uriForSid(sid);
            if (!now.isEmpty() && !now.equals(curUri)) {
                // 当前这首歌文件确实被改名了：下次播放用它新地址，当前这遍不中断
                if (curUri.equals(statUri)) statUri = now;
                curUri = now;
                changed = true;
            }
        }
        if (changed) {
            saveState();
            emitState("queue");
        }
    }

    private static boolean looksLikeUri(String s) {
        return s != null && s.indexOf("://") > 0;
    }

    private void finishQueue() {
        stopPlayback();
        emitState("track");
        updateNotification();
    }

    private void stopPlayback() {
        final int token = ++loadToken;   // 让后台/主线程里这次加载的后续动作全部失效
        loadBusy = true;
        // reset 也放到加载线程里做，和后台加载串行，避免两个线程同时碰 player
        loadHandler.post(new Runnable() {
            @Override
            public void run() {
                if (token != loadToken) return;
                try {
                    if (player.isPlaying()) player.stop();
                    player.reset();
                } catch (Exception ignored) {}
                loadBusy = false;
            }
        });
        playing = false;
        seeking = false;
        if (statsDirty) saveStats();
        baseIndex = -1;
        curFromUpNext = false;
        orphan = false;
        orphanAt = -1;
        seqRunStart = -1;
        seqRunEnd = -1;
        curUri = "";
        curTitle = "";
        position = 0;
        duration = 0;
        timerEndAt = 0;
        timerPendingSongEnd = false;
        abandonFocus();
    }

    private void loadCurrent(boolean autoPlay, int startPos) {
        // 换歌（或从头重播）时重新开始一次播放会话；出错重试（startPos>0）延续原会话
        if (!(curUri.equals(statUri) && startPos > 0)) {
            if (statsDirty) saveStats();
            statUri = curUri;
            statSid = SongLibrary.get(this).sidForUri(curUri);
            statSessionMs = 0;
            statCounted = false;
            statTicks = 0;
        }
        playing = autoPlay;
        seeking = true;
        position = startPos;
        duration = 0;
        final String uriAt = curUri;
        final int token = ++loadToken;
        prepToken = -1;
        loadErrorPending = false;
        loadBusy = true;
        final long reqAt = SystemClock.elapsedRealtime();
        // reset/setDataSource 放在后台线程做，主线程（WebView 绘制）不再被这几十毫秒挡住
        loadHandler.post(new Runnable() {
            @Override
            public void run() {
                if (token != loadToken) return;   // 已被更新的一次加载取代
                long wait = SystemClock.elapsedRealtime() - reqAt;
                long t0 = SystemClock.elapsedRealtime();
                try {
                    player.reset();
                    long t1 = SystemClock.elapsedRealtime();
                    player.setDataSource(PlaybackService.this, Uri.parse(uriAt));
                    final long t2 = SystemClock.elapsedRealtime();
                    final long resetMs = t1 - t0;
                    final long setDsMs = t2 - t1;
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (token != loadToken) return;
                            if (loadErrorPending) {   // 加载期间报过错：不再 prepare，直接按错误处理
                                loadErrorPending = false;
                                loadBusy = false;
                                handlePlayerError(player, pendingErrWhat, pendingErrExtra);
                                return;
                            }
                            long p0 = SystemClock.elapsedRealtime();
                            prepToken = token;
                            try {
                                player.prepareAsync();
                            } catch (Exception e) {
                                loadBusy = false;
                                loadFailed(uriAt, e);
                                return;
                            }
                            loadBusy = false;
                            if (loadErrorPending) {
                                loadErrorPending = false;
                                handlePlayerError(player, pendingErrWhat, pendingErrExtra);
                            }
                            AppLog.i("Load", "reset=" + resetMs + "ms setDataSource=" + setDsMs
                                    + "ms prepareAsync=" + (SystemClock.elapsedRealtime() - p0)
                                    + "ms wait=" + wait + "ms bgDone->main=" + (p0 - t2)
                                    + "ms uri=" + uriAt);
                        }
                    });
                } catch (Exception e) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (token != loadToken) return;
                            loadBusy = false;
                            loadFailed(uriAt, e);
                        }
                    });
                }
            }
        });
        emitState("track");
        long n0 = SystemClock.elapsedRealtime();
        updateNotification();
        AppLog.i("Load", "emitState+notify=" + (SystemClock.elapsedRealtime() - n0) + "ms");
    }

    // 加载失败（后台线程 try 的 catch 或 prepareAsync 抛异常）：回到主线程统一报错
    private void loadFailed(String uri, Exception e) {
        seeking = false;
        playing = false;
        AppLog.e("Play", "加载失败 " + uri + " : " + e, e);
        emitState("error");
    }

    private void setPlaying(boolean want) {
        if (curUri.isEmpty()) {
            if (!baseUris.isEmpty()) playBaseNext(want);
            else if (!upNextUris.isEmpty()) playUpNextHead(want);
            return;
        }
        if (want) {
            pauseByFocusLoss = false;   // 用户手动播放，清掉之前的临时打断标记
            if (timerPendingSongEnd) { timerPendingSongEnd = false; timerEndAt = 0; }
            requestFocus();
            try {
                if (seeking) {
                    playing = true;
                } else if (position > 0 && position < duration) {
                    // 需要先 seek 到记录位置：等 seek 完成后再 start，避免 seek 与 start 竞态报错
                    pendingPlayAfterSeek = true;
                    player.seekTo(position);
                    playing = true;
                } else {
                    applySpeedBeforeStart(player);
                    player.start();
                    markFirstPlay();
                    playing = true;
                    errorRetries = 0;
                }
            } catch (Exception e) {
                playing = false;
            }
        } else {
            try {
                if (!loadBusy && player.isPlaying()) {
                    position = player.getCurrentPosition();
                    player.pause();
                }
            } catch (Exception ignored) {}
            playing = false;
            pendingPlayAfterSeek = false;
            pauseByFocusLoss = false;   // 用户手动暂停：之后即使收到 GAIN 也不自动恢复
            abandonFocus();
            saveStats();
        }
        emitState("play");
        updateNotification();
    }

    // 临时失去焦点时只暂停，不释放焦点请求；这样对方释放后系统才会回调 GAIN
    private void pauseByFocus() {
        try {
            if (!loadBusy && player.isPlaying()) {
                position = player.getCurrentPosition();
                player.pause();
            }
        } catch (Exception ignored) {}
        playing = false;
        pendingPlayAfterSeek = false;
        if (statsDirty) saveStats();
        emitState("play");
        updateNotification();
    }

    private void duckByFocus() {
        ducked = true;
        if (loadBusy) return;   // 后台线程正在 reset/setDataSource，主线程先不碰 player
        try { player.setVolume(0.3f, 0.3f); } catch (Exception ignored) {}
    }

    private void resumeFromFocus() {
        if (ducked) {
            if (!loadBusy) {
                try { player.setVolume(1f, 1f); } catch (Exception ignored) {}
                ducked = false;
            }
        }
        if (pauseByFocusLoss) {
            pauseByFocusLoss = false;
            setPlaying(true);
        }
    }

    // 启动播放（需调用方已持有 synchronized(this)）。用于 onPrepared / seek 完成后的统一入口
    /** 第一次真正开始播放的时间（乐龄用）。 */
    private void markFirstPlay() {
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            if (sp.getLong("first_play_at", 0L) <= 0L) {
                sp.edit().putLong("first_play_at", System.currentTimeMillis()).apply();
                BackupStore.scheduleWrite(this);
            }
        } catch (Exception ignored) {}
    }

    private boolean startPlayback(MediaPlayer mp) {
        requestFocus();
        try {
            if (ducked) restoreDuck(mp);
            applySpeedBeforeStart(mp);
            mp.start();
            markFirstPlay();
            playing = true;
            errorRetries = 0;
            return true;
        } catch (Exception e) {
            playing = false;
            return false;
        }
    }

    // 恢复被 duck 前的音量
    private void restoreDuck(MediaPlayer mp) {
        ducked = false;
        try { mp.setVolume(1f, 1f); } catch (Exception ignored) {}
    }

    // ==================== 倍速播放（本次运行内有效） ====================

    /** 播放前套上当前倍速：reset 后参数会丢，所以每次启动 / 加载完成 / 续播都要重新套。 */
    private void applySpeedBeforeStart(MediaPlayer mp) {
        if (Math.abs(playbackSpeed - 1.0f) < 0.001f) return;
        try {
            PlaybackParams p = mp.getPlaybackParams();
            p.setSpeed(playbackSpeed);
            p.setPitch(1.0f);
            mp.setPlaybackParams(p);
        } catch (Exception e) {
            AppLog.w("Play", "应用倍速失败: " + e);
        }
    }

    /** 只记录倍速；正在播放时立即生效。暂停时先不碰 player，等续播 / 加载完成再套，避免暂停被自动拉起。 */
    private void setSpeed(float s) {
        if (!(s > 0.2f)) s = 1.0f;
        if (s > 3.0f) s = 3.0f;
        playbackSpeed = s;
        if (playing && !loadBusy && !seeking) {
            try {
                PlaybackParams p = player.getPlaybackParams();
                p.setSpeed(playbackSpeed);
                p.setPitch(1.0f);
                player.setPlaybackParams(p);
            } catch (Exception e) {
                AppLog.w("Play", "设置倍速失败: " + e);
            }
        }
        emitState("tick");
    }

    // ==================== 允许与其他应用同时播放 ====================

    private void setAllowAudioShare(boolean on) {
        if (allowAudioShare == on) return;
        allowAudioShare = on;
        if (on) {
            abandonFocus();   // 回调里会因标记被忽略
            pauseByFocusLoss = false;
            if (ducked && !loadBusy) {
                try { player.setVolume(1f, 1f); } catch (Exception ignored) {}
                ducked = false;
            }
        } else if (playing) {
            requestFocus();
        }
    }

    private void seek(int pos) {
        if (curUri.isEmpty()) return;
        int upper = duration > 500 ? duration - 500 : Math.max(0, duration - 1);
        position = Math.max(0, Math.min(pos, upper));
        try {
            if (!seeking) player.seekTo(position);
        } catch (Exception ignored) {}
        emitState("seek");
    }

    // ==================== 音频焦点 ====================

    private void requestFocus() {
        if (audioManager == null) return;
        if (allowAudioShare) return;   // 允许同时播放：不申请焦点，其他应用发声时本应用继续播
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(new AudioManager.OnAudioFocusChangeListener() {
                            @Override
                            public void onAudioFocusChange(int focusChange) {
                                synchronized (PlaybackService.this) {
                                    if (allowAudioShare) return;
                                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                                        if (playing) {
                                            AppLog.i("Focus", "LOSS_TRANSIENT 暂停等待恢复");
                                            pauseByFocusLoss = true;
                                            pauseByFocus();
                                        }
                                    } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                                        if (playing) {
                                            AppLog.i("Focus", "CAN_DUCK 降音量");
                                            duckByFocus();
                                        }
                                    } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                                        AppLog.i("Focus", "GAIN playing=" + playing + " pauseByFocus=" + pauseByFocusLoss + " ducked=" + ducked);
                                        resumeFromFocus();
                                    } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                                        // 永久丢失：暂停并释放焦点，不自动恢复
                                        AppLog.i("Focus", "LOSS 永久丢失");
                                        pauseByFocusLoss = false;
                                        setPlaying(false);
                                        abandonFocus();
                                    }
                                }
                            }
                        })
                        .build();
            }
            audioManager.requestAudioFocus(focusRequest);
        } else {
            audioManager.requestAudioFocus(new AudioManager.OnAudioFocusChangeListener() {
                @Override
                public void onAudioFocusChange(int focusChange) {
                    if (allowAudioShare) return;
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        pauseByFocusLoss = false;
                        setPlaying(false);
                    }
                }
            }, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); } catch (Exception ignored) {}
        }
    }

    // ==================== 通知 / 媒体会话 ====================

    /** 通知封面：手动歌手封面（按 base 下标奇偶选两张） > 内嵌封面 > 内置默认圆盘。 */
    private Bitmap resolveArtwork(String artist, int index, Bitmap embedded) {
        String a = artist == null ? "" : artist.trim();
        if (a.isEmpty()) a = "未知歌手";
        if (!a.isEmpty()) {
            boolean c1 = false, c2 = false;
            try {
                SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
                JSONObject relMap = new JSONObject(sp.getString("artist_cover_rels", "{}"));
                JSONObject rv = relMap.optJSONObject(a);
                if (rv != null) {
                    c1 = !rv.optString("c1", "").isEmpty();
                    c2 = !rv.optString("c2", "").isEmpty();
                }
                JSONObject map = new JSONObject(sp.getString("artist_covers", "{}"));
                JSONObject v = map.optJSONObject(a);
                if (v != null) {
                    c1 = c1 || !v.optString("c1", "").isEmpty();
                    c2 = c2 || !v.optString("c2", "").isEmpty();
                }
            } catch (Exception ignored) {}
            int slot = 0;
            if (c1 && c2) slot = (index % 2) + 1;
            else if (c1) slot = 1;
            else if (c2) slot = 2;
            if (slot > 0) {
                Bitmap b = loadArtistCover(a, slot);
                if (b != null) return b;
            }
        }
        if (embedded != null) return embedded;
        try { return BitmapFactory.decodeResource(getResources(), R.drawable.cover_default); }
        catch (Exception e) { return null; }
    }

    /** 读某歌手某张手动封面，按裁剪位置裁成正方形。 */
    private Bitmap loadArtistCover(String artist, int slot) {
        Bitmap bm = null;
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            String rel = "";
            try {
                JSONObject relMap = new JSONObject(sp.getString("artist_cover_rels", "{}"));
                JSONObject rv = relMap.optJSONObject(artist);
                if (rv != null) rel = rv.optString("c" + slot, "");
            } catch (Exception ignored) {}
            if (!rel.isEmpty()) {
                Uri u = SongLibrary.get(this).documentUriForRel(rel);
                InputStream in = null;
                try {
                    if (u != null) in = getContentResolver().openInputStream(u);
                    if (in != null) bm = BitmapFactory.decodeStream(in);
                } catch (Exception ignored) {
                } finally {
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                }
            }
            if (bm == null) {
                try {
                    JSONObject map = new JSONObject(sp.getString("artist_covers", "{}"));
                    JSONObject v = map.optJSONObject(artist);
                    String fn = v == null ? "" : v.optString("c" + slot, "");
                    if (!fn.isEmpty() && !fn.contains("/") && !fn.contains("..")) {
                        File f = new File(new File(getFilesDir(), "covers"), fn);
                        if (f.exists() && f.length() > 0) bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        if (bm == null) return null;
        float fx = 50, fy = 50;
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            JSONObject fo = new JSONObject(sp.getString("artist_cover_focus", "{}"));
            JSONObject fv = fo.optJSONObject(artist);
            String foc = fv == null ? "" : fv.optString("c" + slot, "");
            String[] parts = foc.split(",");
            if (parts.length == 2) {
                fx = Float.parseFloat(parts[0].trim());
                fy = Float.parseFloat(parts[1].trim());
            }
        } catch (Exception ignored) {}
        int w = bm.getWidth(), h = bm.getHeight();
        int side = Math.min(w, h);
        int left = Math.round((w - side) * Math.max(0, Math.min(100, fx)) / 100f);
        int top = Math.round((h - side) * Math.max(0, Math.min(100, fy)) / 100f);
        Bitmap sq;
        try { sq = Bitmap.createBitmap(bm, left, top, side, side); }
        catch (Exception e) { sq = bm; }
        if (sq != bm) bm.recycle();
        if (sq.getWidth() > 512) {
            Bitmap sc = Bitmap.createScaledBitmap(sq, 512, 512, true);
            if (sc != sq) sq.recycle();
            return sc;
        }
        return sq;
    }

    /** 手动封面改了：重新读一遍并刷新通知。 */
    private void refreshArtwork() {
        if (curUri.isEmpty()) return;
        metaUri = "";
        artUri = "";
        updateMetadata();
        updateNotification();
    }

    private void updateMetadata() {
        if (session == null) return;
        final String uriAt = curUri;
        final String titleAt = curTitle;
        final int idxAt = baseUris.indexOf(uriAt) >= 0 ? baseUris.indexOf(uriAt) : Math.max(0, baseIndex);
        // 切到新歌：先清掉上一首的歌手，避免通知/会话里短暂显示上一首的歌手
        if (!uriAt.equals(metaUri)) {
            artist = "";
            artworkBitmap = null;
            artUri = "";
        }
        // 先用已知信息立刻更新会话（不读文件，主线程不阻塞）
        android.media.MediaMetadata.Builder b = new android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, titleAt)
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, artist == null || artist.isEmpty() ? "本地音乐" : artist)
                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, duration);
        if (artworkBitmap != null && uriAt.equals(artUri)) {
            b.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, artworkBitmap);
        }
        session.setMetadata(b.build());
        if (uriAt.isEmpty() || uriAt.equals(metaUri)) return;
        final int token = ++artToken;
        artLoading = true;
        metaExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String t = "";
                String a = "";
                Bitmap art = null;
                MediaMetadataRetriever r = null;
                try {
                    r = new MediaMetadataRetriever();
                    r.setDataSource(PlaybackService.this, Uri.parse(uriAt));
                    a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                    if (a == null || a.trim().isEmpty()) {
                        a = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
                    }
                    t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                    byte[] bytes = r.getEmbeddedPicture();
                    if (bytes != null) {
                        Bitmap bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (bm != null) {
                            int max = Math.min(bm.getWidth(), bm.getHeight());
                            if (max > 512) {
                                float scale = 512f / max;
                                art = Bitmap.createScaledBitmap(bm,
                                        Math.max(1, Math.round(bm.getWidth() * scale)),
                                        Math.max(1, Math.round(bm.getHeight() * scale)), true);
                            } else {
                                art = bm;
                            }
                        }
                    }
                } catch (Exception e) {
                    AppLog.w("Meta", "读取标签失败 " + uriAt + ": " + e);
                } finally {
                    if (r != null) { try { r.release(); } catch (Exception ignored) {} }
                }
                final String ft = t == null ? "" : t.trim();
                final String fa = a == null ? "" : a.trim();
                // 封面顺序与页面一致：手动歌手封面 > 歌曲内嵌 > 内置默认圆盘
                final Bitmap fart = resolveArtwork(fa, idxAt, art);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (token != artToken) return;   // 已经切到别的歌，丢弃旧结果
                        metaUri = uriAt;
                        artLoading = false;
                        artist = fa;
                        artworkBitmap = fart;
                        artUri = uriAt;
                        if (!uriAt.equals(curUri)) return;
                        android.media.MediaMetadata.Builder nb = new android.media.MediaMetadata.Builder()
                                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, ft.isEmpty() ? curTitle : ft)
                                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, fa.isEmpty() ? "本地音乐" : fa)
                                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, duration);
                        if (fart != null) nb.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, fart);
                        if (session != null) session.setMetadata(nb.build());
                        updateNotification();
                    }
                });
            }
        });
    }

    private void updatePlaybackState() {
        if (session == null) return;
        int state = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setState(state, getCurrentPosition(), playbackSpeed)
                .setBufferedPosition(duration)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO);
        session.setPlaybackState(b.build());
    }

    private int getCurrentPosition() {
        if (curUri.isEmpty()) return 0;
        if (seeking || loadBusy) return position;   // 后台线程正在 reset/setDataSource，不在主线程碰 player
        try {
            position = player.getCurrentPosition();
        } catch (Exception ignored) {}
        return position;
    }

    private void updateNotification() {
        Intent act = new Intent(Intent.ACTION_MAIN);
        act.setClassName(getPackageName(), "com.liry.music.MainActivity");
        act.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, act,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        if (artworkBitmap != null && curUri.equals(artUri)) b.setLargeIcon(artworkBitmap);
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(curTitle.isEmpty() ? "音乐" : curTitle)
                .setContentText(playing ? "正在播放" : (curUri.isEmpty() ? "未播放" : "已暂停"))
                .setContentIntent(pi)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        b.addAction(android.R.drawable.ic_media_previous, "上一首", controlPendingIntent("prev", 1));
        b.addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playing ? "暂停" : "播放", controlPendingIntent("playPause", 2));
        b.addAction(android.R.drawable.ic_media_next, "下一首", controlPendingIntent("next", 3));
        Notification n = b.build();
        try {
            startForeground(NOTIF_ID, n);
            foregroundStarted = true;
        } catch (Exception ignored) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, n);
        }
    }

    private PendingIntent controlPendingIntent(String cmd, int code) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(ACTION_CMD);
        i.putExtra(EXTRA_CMD, cmd);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // ==================== 状态广播 / 持久化 ====================

    /** 定时关闭：到点后立即暂停，或（finishSong 开启时）等当前歌曲播完再停。 */
    private void checkTimer() {
        if (timerEndAt <= 0) return;
        if (SystemClock.elapsedRealtime() < timerEndAt) return;
        timerEndAt = 0;
        if (timerFinishSong && playing && !curUri.isEmpty()) {
            timerPendingSongEnd = true;
        } else {
            timerPendingSongEnd = false;
            if (playing) setPlaying(false);
        }
    }

    /** 给页面查询定时状态：{active, pendingSongEnd, finishSong, remainingMs}。 */
    public static String timerJson() {
        JSONObject o = new JSONObject();
        try {
            PlaybackService s = instance;
            if (s == null) {
                o.put("active", false);
                o.put("pendingSongEnd", false);
                o.put("finishSong", false);
                o.put("remainingMs", 0);
            } else {
                boolean pending = s.timerPendingSongEnd;
                long rem = pending ? 0 : Math.max(0, s.timerEndAt - SystemClock.elapsedRealtime());
                boolean active = pending || s.timerEndAt > 0;
                o.put("active", active);
                o.put("pendingSongEnd", pending);
                o.put("finishSong", s.timerFinishSong);
                o.put("remainingMs", rem);
            }
        } catch (Exception ignored) {}
        return o.toString();
    }

    private void emitState(String event) {
        updatePlaybackState();
        boolean full = !"tick".equals(event);
        Intent i = new Intent(STATE_EVENT);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_EVENT, event);
        i.putExtra("position", getCurrentPosition());
        i.putExtra("duration", duration);
        i.putExtra("playing", playing);
        i.putExtra("speed", playbackSpeed);
        i.putExtra("mode", mode);
        i.putExtra("uri", curUri);
        i.putExtra("title", curTitle);
        if (full) {
            i.putExtra("baseIndex", baseIndex);
            i.putExtra("curFromUpNext", curFromUpNext);
            i.putExtra("orphan", orphan);
            i.putExtra("baseNextRandom", baseNextRandom);
            i.putExtra("base", new JSONArray(baseUris).toString());
            i.putExtra("baseTitles", new JSONArray(baseTitles).toString());
            i.putExtra("upNext", new JSONArray(upNextUris).toString());
            i.putExtra("upNextTitles", new JSONArray(upNextTitles).toString());
            saveState();
        }
        sendBroadcast(i);
    }

    private void saveState() {
        try {
            JSONObject o = new JSONObject();
            o.put("base", new JSONArray(baseUris));
            o.put("baseTitles", new JSONArray(baseTitles));
            o.put("upNext", new JSONArray(upNextUris));
            o.put("upNextTitles", new JSONArray(upNextTitles));
            o.put("baseIndex", baseIndex);
            o.put("baseNext", baseNext);
            o.put("baseNextRandom", baseNextRandom);
            o.put("lastBaseIndex", lastBaseIndex);
            o.put("seqRunStart", seqRunStart);
            o.put("seqRunEnd", seqRunEnd);
            o.put("curFromUpNext", curFromUpNext);
            o.put("orphan", orphan);
            o.put("orphanAt", orphanAt);
            o.put("curUri", curUri);
            o.put("curTitle", curTitle);
            o.put("mode", mode);
            o.put("position", getCurrentPosition());
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            sp.edit().putString(PREF_STATE, o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    // ==================== 播放统计埋点 ====================

    // 每 500ms tick 时累加实际播放时长；累计达到该曲时长 40% 才记一次播放
    private synchronized void accumulatePlayTime() {
        try {
            if (player == null || loadBusy || !player.isPlaying() || curUri.isEmpty() || duration <= 0) {
                lastTickAt = 0;
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long delta = lastTickAt > 0 ? now - lastTickAt : 0;
            lastTickAt = now;
            if (delta <= 0) return;
            if (delta > 2000) delta = 2000;   // 长时间卡顿/休眠后不误加
            if (!curUri.equals(statUri)) {
                statUri = curUri;
                statSid = SongLibrary.get(this).sidForUri(curUri);
                statSessionMs = 0;
                statCounted = false;
                statTicks = 0;
            }
            if (statSid.isEmpty()) statSid = curUri;   // 没进歌库的（插队等）退回按 uri 记
            long[] st = playStats.get(statSid);
            if (st == null) {
                st = new long[] { 0L, 0L };
                playStats.put(statSid, st);
            }
            st[0] += delta;
            statSessionMs += delta;
            statsDirty = true;
            if (!statCounted && statSessionMs >= duration * 40L / 100L) {
                st[1] += 1;
                statCounted = true;
            }
            if (++statTicks >= 20) {
                statTicks = 0;
                saveStats();
            }
        } catch (Exception ignored) {
        }
    }

    private void loadStats() {
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            String s = sp.getString(PREF_STATS, "");
            if (s == null || s.isEmpty()) return;
            JSONObject o = new JSONObject(s);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                JSONObject v = o.optJSONObject(k);
                if (v == null) continue;
                String dk = k;
                if (k.contains("://")) {   // 旧版按 uri 记的，迁移到 sid，改名后也不丢
                    String sid = SongLibrary.get(this).sidForUri(k);
                    if (sid != null && !sid.isEmpty()) dk = sid;
                }
                long[] cur = playStats.get(dk);
                if (cur == null) {
                    playStats.put(dk, new long[] { v.optLong("ms", 0), v.optLong("count", 0) });
                } else {
                    cur[0] += v.optLong("ms", 0);
                    cur[1] += v.optLong("count", 0);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void saveStats() {
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, long[]> e : playStats.entrySet()) {
                JSONObject v = new JSONObject();
                v.put("ms", e.getValue()[0]);
                v.put("count", e.getValue()[1]);
                o.put(e.getKey(), v);
            }
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            sp.edit().putString(PREF_STATS, o.toString()).apply();
            statsDirty = false;
        } catch (Exception ignored) {
        }
    }

    // 全部歌曲累计听歌毫秒数（内存实时值；服务未运行返回 -1，由调用方读已落盘数据）
    public static long getTotalListenMs() {
        PlaybackService svc = instance;
        if (svc == null) return -1L;
        synchronized (svc) {
            long total = 0;
            for (long[] v : svc.playStats.values()) {
                if (v != null && v[0] > 0) total += v[0];
            }
            return total;
        }
    }

    // 供界面（或后续统计页）读取
    public static String getStatsJson() {
        PlaybackService svc = instance;
        if (svc == null) return "{}";
        try {
            JSONObject o = new JSONObject();
            for (java.util.Map.Entry<String, long[]> e : svc.playStats.entrySet()) {
                JSONObject v = new JSONObject();
                v.put("ms", e.getValue()[0]);
                v.put("count", e.getValue()[1]);
                o.put(e.getKey(), v);
            }
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private void applyRestore() {
        try {
            SharedPreferences sp = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
            String s = sp.getString(PREF_STATE, "");
            if (s == null || s.isEmpty()) {
                emitState("state");
                return;
            }
            JSONObject o = new JSONObject(s);
            baseUris = toList(o.optJSONArray("base"));
            baseTitles = toList(o.optJSONArray("baseTitles"));
            upNextUris = toList(o.optJSONArray("upNext"));
            upNextTitles = toList(o.optJSONArray("upNextTitles"));
            baseIndex = o.optInt("baseIndex", -1);
            baseNext = o.optInt("baseNext", 0);
            baseNextRandom = o.optBoolean("baseNextRandom", false);
            lastBaseIndex = o.optInt("lastBaseIndex", -1);
            curFromUpNext = o.optBoolean("curFromUpNext", false);
            orphan = o.optBoolean("orphan", false);
            orphanAt = o.optInt("orphanAt", -1);
            curUri = o.optString("curUri", "");
            curTitle = o.optString("curTitle", "");
            mode = o.optString("mode", MODE_SEQUENCE);
            int pos = o.optInt("position", 0);
            seqRunStart = o.optInt("seqRunStart", -1);
            seqRunEnd = o.optInt("seqRunEnd", -1);
            if (seqRunStart < 0 || seqRunEnd <= seqRunStart || seqRunEnd > baseUris.size()) {
                seqRunStart = -1;
                seqRunEnd = -1;
            }
            // 旧版把「下一首播放」的歌放在 upNext 里，播完就没了；现在并入 base（当前播放列表）。
            // 旧状态里正在播的是 upNext 的歌：先把它放回 base 的当前位置。
            if (curFromUpNext) {
                int at = -1;
                if (!curUri.isEmpty()) {
                    at = baseUris.indexOf(curUri);
                    if (at < 0) {
                        at = lastBaseIndex + 1;
                        if (at < 0) at = 0;
                        if (at > baseUris.size()) at = baseUris.size();
                        baseUris.add(at, curUri);
                        while (baseTitles.size() < baseUris.size()) baseTitles.add("");
                        baseTitles.add(at, curTitle);
                    }
                }
                if (at >= 0) { baseIndex = at; lastBaseIndex = at; }
                curFromUpNext = false;
                orphan = false;
            }
            // 再把旧 upNext 队列接到当前播放那首后面，并让它们就是 base 的一部分。
            if (!upNextUris.isEmpty()) {
                int at = (baseIndex >= 0 ? baseIndex : lastBaseIndex) + 1;
                if (at < 0) at = 0;
                if (at > baseUris.size()) at = baseUris.size();
                baseUris.addAll(at, upNextUris);
                while (baseTitles.size() < baseUris.size()) baseTitles.add("");
                baseTitles.addAll(at, upNextTitles);
                while (baseTitles.size() < baseUris.size()) baseTitles.add("");
                if (baseTitles.size() > baseUris.size()) baseTitles.subList(baseUris.size(), baseTitles.size()).clear();
                seqRunStart = at;
                seqRunEnd = at + upNextUris.size();
                upNextUris = new ArrayList<>();
                upNextTitles = new ArrayList<>();
                baseNext = at;
                baseNextRandom = false;
            }
            if (!curUri.isEmpty()) {
                loadCurrent(false, pos);   // 恢复为暂停状态，等用户点播放
            } else {
                emitState("state");
            }
        } catch (Exception e) {
            emitState("state");
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        loadToken++;   // 让尚未执行/已排队的加载动作全部失效
        artToken++;
        try { metaExecutor.shutdownNow(); } catch (Exception ignored) {}
        saveState();
        saveStats();
        instance = null;
        final MediaPlayer mp = player;
        if (mp != null && loadHandler != null) {
            // release 也排在加载线程的最后，避免与还在进行的 reset/setDataSource 撞车
            loadHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (mp.isPlaying()) mp.stop();
                        mp.release();
                    } catch (Exception ignored) {}
                }
            });
        }
        if (loadThread != null) loadThread.quitSafely();
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        abandonFocus();
        super.onDestroy();
    }
}
