package com.liry.music;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 极简本地日志：写 filesDir/logs/music.log，单线程写入，512KB 轮转保留 2 个文件。
 * 只存本机，不自动上传；供界面查看/分享/清空。
 */
public final class AppLog {

    private static final long MAX_BYTES = 512L * 1024L;
    private static final int KEEP_FILES = 2;
    private static final Object LOCK = new Object();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static volatile File logDir = null;
    private static volatile boolean crashInstalled = false;

    private AppLog() {}

    /** 捕获未处理异常写入日志，再交回系统默认处理（不吞崩溃）。 */
    public static void installCrashHandler() {
        if (crashInstalled) return;
        crashInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    e("Crash", "线程 " + (t == null ? "" : t.getName()) + " 未捕获异常", e);
                    // 同步写一次，确保崩溃前落盘
                    File d = dir();
                    if (d != null) {
                        try {
                            File f = new File(d, "music.log");
                            FileOutputStream out = new FileOutputStream(f, true);
                            out.write((FMT.format(new Date()) + " E/Crash: " + e + "\n").getBytes("UTF-8"));
                            out.write((android.util.Log.getStackTraceString(e) + "\n").getBytes("UTF-8"));
                            out.close();
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {}
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    public static void init(Context c) {
        if (c == null || logDir != null) return;
        try {
            File d = new File(c.getFilesDir(), "logs");
            if (!d.exists()) d.mkdirs();
            logDir = d;
        } catch (Exception ignored) {}
    }

    private static File dir() {
        return logDir;
    }

    public static void i(String tag, String msg) { write("I", tag, msg, null); }
    public static void w(String tag, String msg) { write("W", tag, msg, null); }
    public static void e(String tag, String msg) { write("E", tag, msg, null); }
    public static void e(String tag, String msg, Throwable t) { write("E", tag, msg, t); }

    private static void write(final String level, final String tag, final String msg, final Throwable t) {
        final File d = dir();
        if (d == null) return;
        try {
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (LOCK) {
                        try {
                            File f = new File(d, "music.log");
                            if (f.length() > MAX_BYTES) rotate(d, f);
                            FileOutputStream out = new FileOutputStream(f, true);
                            try {
                                String line = FMT.format(new Date()) + " " + level + "/" + tag + ": "
                                        + (msg == null ? "" : msg) + "\n";
                                out.write(line.getBytes("UTF-8"));
                                if (t != null) {
                                    String st = android.util.Log.getStackTraceString(t);
                                    if (st != null) out.write(st.getBytes("UTF-8"));
                                }
                            } finally {
                                try { out.close(); } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception ignored) {
            try { d.getName(); } catch (Exception ignored2) {}
        }
    }

    private static void rotate(File d, File f) {
        try {
            for (int i = KEEP_FILES - 1; i >= 1; i--) {
                File old = new File(d, "music.log." + i);
                File cur = new File(d, "music.log." + (i - 1));
                if (cur.exists()) {
                    if (old.exists()) old.delete();
                    cur.renameTo(old);
                }
            }
            File first = new File(d, "music.log.1");
            if (first.exists()) first.delete();
            f.renameTo(first);
        } catch (Exception ignored) {}
    }

    /** 读取最近 maxLines 行（含轮转后的旧文件开头），按时间顺序拼接。 */
    public static String readTail(int maxLines) {
        File d = dir();
        if (d == null) return "";
        synchronized (LOCK) {
            try {
                StringBuilder sb = new StringBuilder();
                for (int i = KEEP_FILES - 1; i >= 0; i--) {
                    File f = i == 0 ? new File(d, "music.log") : new File(d, "music.log." + i);
                    if (!f.exists()) continue;
                    RandomAccessFile raf = new RandomAccessFile(f, "r");
                    try {
                        long len = raf.length();
                        long maxBytes = Math.min(len, 64L * 1024L);
                        byte[] buf = new byte[(int) maxBytes];
                        raf.seek(len - maxBytes);
                        raf.readFully(buf);
                        sb.append(new String(buf, "UTF-8"));
                    } finally {
                        try { raf.close(); } catch (Exception ignored) {}
                    }
                }
                String all = sb.toString();
                String[] lines = all.split("\n");
                if (lines.length <= maxLines) return all;
                StringBuilder out = new StringBuilder();
                for (int i = lines.length - maxLines; i < lines.length; i++) {
                    out.append(lines[i]).append('\n');
                }
                return out.toString();
            } catch (Exception e) {
                return "";
            }
        }
    }

    public static void clear() {
        final File d = dir();
        if (d == null) return;
        try {
            EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (LOCK) {
                        try {
                            for (int i = 0; i < KEEP_FILES; i++) {
                                File f = i == 0 ? new File(d, "music.log") : new File(d, "music.log." + i);
                                if (f.exists()) f.delete();
                            }
                        } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception ignored) {}
    }

    /** 供分享使用的日志文件（可能尚不存在）。 */
    public static File logFile() {
        File d = dir();
        if (d == null) return null;
        return new File(d, "music.log");
    }
}
