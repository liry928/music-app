package com.liry.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Foreground service that owns MediaPlayer, MediaSession and notification controls.
 * The JS bridge talks to it through static commands; state is broadcast back to MainActivity.
 */
public class PlaybackService extends Service {

    public static final String ACTION_CMD = "com.liry.music.CMD";
    public static final String EXTRA_CMD = "cmd";
    public static final String EXTRA_ARG = "arg";
    public static final String STATE_EVENT = "com.liry.music.STATE";
    public static final String EXTRA_EVENT = "event";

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
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            emitState("tick");
            handler.postDelayed(this, 500);
        }
    };

    private List<String> uris = new ArrayList<>();
    private List<String> titles = new ArrayList<>();
    private int index = -1;
    private String mode = MODE_SEQUENCE;
    private boolean playing = false;
    private boolean seeking = false;
    private boolean pauseByFocusLoss = false;
    private int duration = 0;
    private int position = 0;
    private final Random random = new Random();
    private int lastShuffled = -1;

    public static boolean isRunning() {
        return instance != null;
    }

    /** Called by MainActivity when it restores saved state on startup. */
    public static void configure(List<String> uris, List<String> titles, int index, String mode, boolean autoPlay) {
        PlaybackService s = instance;
        if (s == null) return;
        synchronized (s) {
            s.uris = new ArrayList<>(uris);
            s.titles = new ArrayList<>(titles);
            s.mode = mode;
            s.index = -1;
            if (index != -1 && index < s.uris.size()) s.load(index, autoPlay);
        }
    }

    public static void cmd(Context ctx, String command, String arg) {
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
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        player = new MediaPlayer();
        player.setAudioStreamType(AudioManager.STREAM_MUSIC);
        player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mp) {
                synchronized (PlaybackService.this) {
                    seeking = false;
                    duration = mp.getDuration();
                    if (position > 0 && position < duration) {
                        try { mp.seekTo(position); } catch (Exception ignored) {}
                    }
                    updateMetadata();
                    if (playing) {
                        requestFocus();
                        try { mp.start(); } catch (Exception e) { playing = false; }
                    }
                    emitState("track");
                    updateNotification();
                }
            }
        });
        player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mp) {
                synchronized (PlaybackService.this) {
                    if (MODE_SINGLE.equals(mode)) {
                        position = 0;
                        playCurrent();
                    } else {
                        next(true);
                    }
                }
            }
        });
        player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mp, int what, int extra) {
                synchronized (PlaybackService.this) {
                    playing = false;
                    Toast.makeText(PlaybackService.this, "无法播放该音频文件", Toast.LENGTH_SHORT).show();
                    emitState("error");
                }
                return true;
            }
        });
        setupSession();
        createChannel();
        handler.post(ticker);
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
            @Override public void onSkipToNext() { synchronized (PlaybackService.this) { next(true); } }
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
                    org.json.JSONObject o = new org.json.JSONObject(arg);
                    org.json.JSONArray ua = o.getJSONArray("uris");
                    org.json.JSONArray ta = o.getJSONArray("titles");
                    List<String> nu = new ArrayList<>();
                    List<String> nt = new ArrayList<>();
                    for (int i = 0; i < ua.length(); i++) {
                        nu.add(ua.getString(i));
                        nt.add(i < ta.length() ? ta.getString(i) : ("歌曲 " + (i + 1)));
                    }
                    uris = nu;
                    titles = nt;
                    mode = o.optString("mode", mode);
                    int idx = o.optInt("index", index);
                    boolean autoPlay = o.optBoolean("autoPlay", false);
                    if (idx >= 0 && idx < uris.size()) {
                        load(idx, autoPlay);
                    } else {
                        stopPlayback();
                        emitState("track");
                    }
                } catch (Exception e) {
                    emitState("error");
                }
            } else if ("playIndex".equals(cmd)) {
                try {
                    int idx = Integer.parseInt(arg);
                    if (idx >= 0 && idx < uris.size()) load(idx, true);
                } catch (Exception ignored) {}
            } else if ("playPause".equals(cmd)) {
                if (index < 0 && !uris.isEmpty()) load(0, true);
                else setPlaying(!playing);
            } else if ("pause".equals(cmd)) {
                setPlaying(false);
            } else if ("next".equals(cmd)) {
                next(false);
            } else if ("prev".equals(cmd)) {
                prev();
            } else if ("seek".equals(cmd)) {
                try { seek(Integer.parseInt(arg)); } catch (Exception ignored) {}
            } else if ("setMode".equals(cmd)) {
                mode = arg;
                emitState("mode");
            } else if ("stop".equals(cmd)) {
                setPlaying(false);
                stopForeground(true);
                stopSelf();
            } else if ("state".equals(cmd)) {
                emitState("state");
            }
        }
    }

    private void load(int idx, boolean autoPlay) {
        if (idx < 0 || idx >= uris.size()) return;
        index = idx;
        position = 0;
        duration = 0;
        playing = autoPlay;
        seeking = true;
        lastShuffled = idx;
        try {
            player.reset();
            player.setDataSource(this, Uri.parse(uris.get(idx)));
            player.prepareAsync();
        } catch (IOException e) {
            seeking = false;
            playing = false;
            emitState("error");
        }
        emitState("track");
        updateNotification();
    }

    private void playCurrent() {
        if (index < 0 || index >= uris.size()) return;
        seeking = true;
        position = 0;
        try {
            player.reset();
            player.setDataSource(this, Uri.parse(uris.get(index)));
            player.prepareAsync();
        } catch (Exception e) {
            seeking = false;
            playing = false;
        }
    }

    private void setPlaying(boolean want) {
        if (index < 0 && !uris.isEmpty()) {
            load(0, want);
            return;
        }
        if (player == null || index < 0) return;
        if (want) {
            requestFocus();
            try {
                if (seeking) {
                    playing = true;
                } else {
                    if (position > 0 && position < duration) player.seekTo(position);
                    player.start();
                    playing = true;
                }
            } catch (Exception e) {
                playing = false;
            }
        } else {
            try {
                if (player.isPlaying()) {
                    position = player.getCurrentPosition();
                    player.pause();
                }
            } catch (Exception ignored) {}
            playing = false;
            abandonFocus();
        }
        emitState("play");
        updateNotification();
    }

    private void seek(int pos) {
        if (index < 0) return;
        position = Math.max(0, pos);
        try {
            if (!seeking) player.seekTo(position);
        } catch (Exception ignored) {}
        emitState("seek");
    }

    private void next(boolean fromCompletion) {
        if (uris.isEmpty()) return;
        int target;
        if (MODE_SHUFFLE.equals(mode) && uris.size() > 1) {
            int tries = 0;
            do {
                target = random.nextInt(uris.size());
                tries++;
            } while (target == lastShuffled && tries < 10);
        } else {
            target = index + 1;
            if (target >= uris.size()) target = 0;
        }
        load(target, playing || !fromCompletion);
    }

    private void prev() {
        if (uris.isEmpty()) return;
        if (player != null && !seeking && player.getCurrentPosition() > 3000) {
            seek(0);
            return;
        }
        int target = index - 1;
        if (target < 0) target = uris.size() - 1;
        load(target, playing);
    }

    private void stopPlayback() {
        try {
            if (player.isPlaying()) player.stop();
            player.reset();
        } catch (Exception ignored) {}
        playing = false;
        seeking = false;
        index = -1;
        position = 0;
        duration = 0;
        abandonFocus();
    }

    private void requestFocus() {
        if (audioManager == null) return;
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
                                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                                            || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                                        pauseByFocusLoss = true;
                                        setPlaying(false);
                                    } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN && pauseByFocusLoss) {
                                        pauseByFocusLoss = false;
                                        setPlaying(true);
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
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        pauseByFocusLoss = true;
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

    private String currentTitle() {
        if (index < 0 || index >= titles.size()) return "";
        return titles.get(index);
    }

    private void updateMetadata() {
        if (session == null || index < 0 || index >= uris.size()) return;
        android.media.MediaMetadata.Builder b = new android.media.MediaMetadata.Builder()
                .putString(android.media.MediaMetadata.METADATA_KEY_TITLE, currentTitle())
                .putString(android.media.MediaMetadata.METADATA_KEY_ARTIST, "本地音乐")
                .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, duration);
        try {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            r.setDataSource(this, Uri.parse(uris.get(index)));
            byte[] art = r.getEmbeddedPicture();
            if (art != null) {
                Bitmap bm = BitmapFactory.decodeByteArray(art, 0, art.length);
                if (bm != null) b.putBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART, bm);
            }
            String t = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            if (t != null && !t.trim().isEmpty()) {
                b.putString(android.media.MediaMetadata.METADATA_KEY_TITLE, t);
            }
            r.release();
        } catch (Exception ignored) {}
        session.setMetadata(b.build());
    }

    private void updatePlaybackState() {
        if (session == null) return;
        int state = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        long pos = getCurrentPosition();
        PlaybackState.Builder b = new PlaybackState.Builder()
                .setState(state, pos, 1.0f)
                .setBufferedPosition(duration)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO);
        session.setPlaybackState(b.build());
    }

    private int getCurrentPosition() {
        if (index < 0) return 0;
        if (seeking) return position;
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
        b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(currentTitle().isEmpty() ? "音乐" : currentTitle())
                .setContentText(playing ? "正在播放" : "已暂停")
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

    private void emitState(String event) {
        updatePlaybackState();
        Intent i = new Intent(STATE_EVENT);
        i.setPackage(getPackageName());
        i.putExtra(EXTRA_EVENT, event);
        i.putExtra("index", index);
        i.putExtra("position", getCurrentPosition());
        i.putExtra("duration", duration);
        i.putExtra("playing", playing);
        i.putExtra("mode", mode);
        i.putExtra("uri", (index >= 0 && index < uris.size()) ? uris.get(index) : "");
        i.putExtra("title", currentTitle());
        sendBroadcast(i);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(ticker);
        instance = null;
        try {
            if (player != null) {
                if (player.isPlaying()) player.stop();
                player.release();
            }
        } catch (Exception ignored) {}
        if (session != null) {
            session.setActive(false);
            session.release();
        }
        abandonFocus();
        super.onDestroy();
    }
}
