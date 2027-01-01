package com.liry.music;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 备份：把昵称、歌单、喜欢、封面相对路径、播放统计写进音频文件夹根目录的 music-backup.json。
 * 歌曲与封面都用相对音频文件夹的路径记录，卸载重装后重新授权文件夹即可恢复。
 * 不保存 sid（重装会重新生成）和播放队列等临时状态。
 */
class BackupStore {
    static final String FILE_NAME = "music-backup.json";
    static final String PREF_PL_COVER_REL = "playlist_cover_rels";
    static final String PREF_ARTIST_COVER_REL = "artist_cover_rels";

    private static final Handler H = new Handler(Looper.getMainLooper());
    private static Context appCtx;
    private static volatile boolean held = false;

    /** 弹出恢复确认框时先别自动写回备份，等用户选择；别处调保存也不会把它覆盖掉。 */
    static void hold(Context ctx, boolean hold) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        held = hold;
        if (hold) H.removeCallbacks(WRITE);
    }
    private static final Runnable WRITE = new Runnable() {
        @Override
        public void run() {
            final Context c = appCtx;
            if (c == null) return;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    writeNow(c);
                }
            }, "backup-write").start();
        }
    };

    /** 合并短时间内的多次请求，稍后写一次备份。 */
    static void scheduleWrite(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        if (held) return;
        H.removeCallbacks(WRITE);
        H.postDelayed(WRITE, 800);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("music_prefs", Context.MODE_PRIVATE);
    }

    private static Uri rootDocUri(Context ctx) {
        try {
            String s = prefs(ctx).getString("dir_uri", "");
            if (s == null || s.isEmpty()) return null;
            Uri tree = Uri.parse(s);
            return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 写备份 ====================

    private static JSONObject buildBackup(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            SharedPreferences sp = prefs(ctx);
            SongLibrary lib = SongLibrary.get(ctx);
            out.put("app", "music");
            out.put("version", 1);
            out.put("savedAt", System.currentTimeMillis());
            JSONObject ui;
            try { ui = new JSONObject(sp.getString("ui_state", "{}")); } catch (Exception e) { ui = new JSONObject(); }
            out.put("nickname", ui.optString("nickname", "我的音乐"));
            out.put("signature", ui.optString("signature", ""));
            out.put("profileBg", sp.getString("profile_bg_rel", ""));
            out.put("profileAvatar", sp.getString("profile_avatar_rel", ""));
            out.put("profileAvatarFocus", sp.getString("profile_avatar_focus", ""));
            out.put("firstPlayAt", sp.getLong("first_play_at", 0L));
            out.put("homeCollapsed", ui.optBoolean("homeCollapsed", false));
            out.put("allowShare", sp.getBoolean("allow_audio_share", false));
            JSONObject rels;
            try { rels = new JSONObject(sp.getString(PREF_PL_COVER_REL, "{}")); } catch (Exception e) { rels = new JSONObject(); }
            out.put("allCover", rels.optString("all", ""));
            JSONObject plFoc;
            try { plFoc = new JSONObject(sp.getString("playlist_cover_focus", "{}")); } catch (Exception e) { plFoc = new JSONObject(); }
            out.put("allCoverFocus", plFoc.optString("all", ""));

            JSONArray pls = ui.optJSONArray("playlists");
            JSONArray bpls = new JSONArray();
            if (pls != null) {
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject p = pls.optJSONObject(i);
                    if (p == null) continue;
                    JSONObject bp = new JSONObject();
                    String id = p.optString("id", "");
                    bp.put("name", p.optString("name", ""));
                    bp.put("fav", "fav".equals(id));
                    String sort = p.optString("sort", "");
                    if ("name".equals(sort)) bp.put("sort", sort);
                    String cover = rels.optString(id, "");
                    if (!cover.isEmpty()) bp.put("cover", cover);
                    String foc = plFoc.optString(id, "");
                    if (!cover.isEmpty() && !foc.isEmpty()) bp.put("coverFocus", foc);
                    JSONArray sids = p.optJSONArray("sids");
                    JSONArray songs = new JSONArray();
                    if (sids != null) {
                        for (int k = 0; k < sids.length(); k++) {
                            String sid = sids.optString(k, "");
                            String rel = lib.relForSid(sid);
                            if (rel.isEmpty() && sid.startsWith("pend:")) rel = sid.substring(5);
                            if (!rel.isEmpty()) songs.put(rel);
                        }
                    }
                    bp.put("songs", songs);
                    bpls.put(bp);
                }
            }
            out.put("playlists", bpls);

            JSONObject art;
            try { art = new JSONObject(sp.getString(PREF_ARTIST_COVER_REL, "{}")); } catch (Exception e) { art = new JSONObject(); }
            out.put("artistCovers", art);
            JSONObject artFoc;
            try { artFoc = new JSONObject(sp.getString("artist_cover_focus", "{}")); } catch (Exception e) { artFoc = new JSONObject(); }
            out.put("artistCoverFocus", artFoc);

            JSONObject stats;
            try { stats = new JSONObject(sp.getString(PlaybackService.PREF_STATS, "{}")); } catch (Exception e) { stats = new JSONObject(); }
            JSONObject bst = new JSONObject();
            java.util.Iterator<String> it = stats.keys();
            while (it.hasNext()) {
                String sid = it.next();
                String rel = lib.relForSid(sid);
                if (rel.isEmpty() && sid.startsWith("pend:")) rel = sid.substring(5);
                JSONObject v = stats.optJSONObject(sid);
                if (v == null || rel.isEmpty()) continue;
                bst.put(rel, v);
            }
            out.put("stats", bst);
        } catch (Exception e) {
            AppLog.e("Backup", "生成备份失败: " + e, e);
        }
        return out;
    }

    private static void writeNow(Context ctx) {
        if (held) return;
        try {
            Uri root = rootDocUri(ctx);
            if (root == null) return;
            JSONObject b = buildBackup(ctx);
            byte[] data = b.toString().getBytes("UTF-8");
            Uri f = SongLibrary.get(ctx).documentUriForRel(FILE_NAME);
            if (f == null) {
                try {
                    f = DocumentsContract.createDocument(ctx.getContentResolver(), root, "application/json", FILE_NAME);
                } catch (Exception e) {
                    AppLog.e("Backup", "创建备份文件失败: " + e, e);
                }
            }
            if (f == null) return;
            OutputStream out = ctx.getContentResolver().openOutputStream(f, "wt");
            if (out == null) return;
            out.write(data);
            out.close();
        } catch (SecurityException e) {
            AppLog.e("Backup", "写入备份缺少权限（需要重新授权文件夹）: " + e, e);
        } catch (Exception e) {
            AppLog.e("Backup", "写入备份失败: " + e, e);
        }
    }

    // ==================== 读备份 ====================

    static String readBackup(Context ctx) {
        try {
            Uri f = SongLibrary.get(ctx).documentUriForRel(FILE_NAME);
            if (f == null) return "";
            InputStream in = ctx.getContentResolver().openInputStream(f);
            if (in == null) return "";
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            AppLog.e("Backup", "读取备份失败: " + e, e);
            return "";
        }
    }

    // ==================== 恢复 ====================

    /** 把备份内容还原为当前应用数据（覆盖）。返回 {ok, playlists, songs} 或 {ok:false, error}。 */
    static String restore(Context ctx, String json) {
        try {
            JSONObject b = new JSONObject(json == null ? "{}" : json);
            SharedPreferences sp = prefs(ctx);
            SongLibrary lib = SongLibrary.get(ctx);
            long now = System.currentTimeMillis();

            JSONArray bpls = b.optJSONArray("playlists");
            JSONArray newPls = new JSONArray();
            JSONObject plRels = new JSONObject();
            JSONObject plFoc = new JSONObject();
            int songCount = 0;
            if (bpls != null) {
                for (int i = 0; i < bpls.length(); i++) {
                    JSONObject bp = bpls.optJSONObject(i);
                    if (bp == null) continue;
                    boolean fav = bp.optBoolean("fav", false);
                    String id = fav ? "fav" : ("p" + now + "_" + i);
                    JSONObject p = new JSONObject();
                    p.put("id", id);
                    p.put("name", bp.optString("name", fav ? "喜欢" : "歌单"));
                    if ("name".equals(bp.optString("sort", ""))) p.put("sort", "name");
                    JSONArray sids = new JSONArray();
                    JSONArray songs = bp.optJSONArray("songs");
                    if (songs != null) {
                        for (int k = 0; k < songs.length(); k++) {
                            String rel = songs.optString(k, "");
                            String sid = lib.sidForRel(rel);
                            if (sid.isEmpty()) sid = "pend:" + rel;
                            if (rel.isEmpty()) continue;
                            boolean dup = false;
                            for (int q = 0; q < sids.length(); q++) if (sid.equals(sids.optString(q, ""))) { dup = true; break; }
                            if (!dup) { sids.put(sid); songCount++; }
                        }
                    }
                    p.put("sids", sids);
                    newPls.put(p);
                    String cover = bp.optString("cover", "");
                    if (!cover.isEmpty()) plRels.put(id, cover);
                    String foc = bp.optString("coverFocus", "");
                    if (!cover.isEmpty() && !foc.isEmpty()) plFoc.put(id, foc);
                }
            }
            String allCover = b.optString("allCover", "");
            if (!allCover.isEmpty()) plRels.put("all", allCover);
            String allFoc = b.optString("allCoverFocus", "");
            if (!allCover.isEmpty() && !allFoc.isEmpty()) plFoc.put("all", allFoc);

            JSONObject art = b.optJSONObject("artistCovers");
            if (art == null) art = new JSONObject();
            JSONObject artFoc = b.optJSONObject("artistCoverFocus");
            if (artFoc == null) artFoc = new JSONObject();

            JSONObject bst = b.optJSONObject("stats");
            JSONObject newStats = new JSONObject();
            if (bst != null) {
                java.util.Iterator<String> it = bst.keys();
                while (it.hasNext()) {
                    String rel = it.next();
                    JSONObject v = bst.optJSONObject(rel);
                    String sid = lib.sidForRel(rel);
                    if (v == null) continue;
                    if (sid.isEmpty()) sid = "pend:" + rel;
                    newStats.put(sid, v);
                }
            }

            JSONObject ui;
            try { ui = new JSONObject(sp.getString("ui_state", "{}")); } catch (Exception e) { ui = new JSONObject(); }
            ui.put("nickname", b.optString("nickname", "我的音乐"));
            ui.put("signature", b.optString("signature", ""));
            ui.put("homeCollapsed", b.optBoolean("homeCollapsed", false));
            ui.put("profileBgRel", b.optString("profileBg", ""));
            ui.put("profileAvatarRel", b.optString("profileAvatar", ""));
            ui.put("profileAvatarFocus", b.optString("profileAvatarFocus", ""));
            ui.put("playlists", newPls);

            sp.edit()
                    .putString("ui_state", ui.toString())
                    .putString("playlist_covers", "{}")      // 旧版私有目录封面不迁移，恢复时清掉旧图
                    .putString(PREF_PL_COVER_REL, plRels.toString())
                    .putString("playlist_cover_focus", plFoc.toString())
                    .putString("artist_covers", "{}")
                    .putString(PREF_ARTIST_COVER_REL, art.toString())
                    .putString("artist_cover_focus", artFoc.toString())
                    .putString("profile_bg_rel", b.optString("profileBg", ""))
                    .putString("profile_avatar_rel", b.optString("profileAvatar", ""))
                    .putString("profile_avatar_focus", b.optString("profileAvatarFocus", ""))
                    .putBoolean("allow_audio_share", b.optBoolean("allowShare", false))
                    .putLong("first_play_at", b.optLong("firstPlayAt", 0L))
                    .putString(PlaybackService.PREF_STATS, newStats.toString())
                    .apply();
            if (PlaybackService.isRunning()) PlaybackService.cmd(ctx, "reloadStats", "");
            if (PlaybackService.isRunning()) {
                PlaybackService.cmd(ctx, "setAllowShare", b.optBoolean("allowShare", false) ? "1" : "0");
            }
            H.removeCallbacks(WRITE);   // 恢复前扫描排队的那次自动写回也算数，一并取消

            JSONObject res = new JSONObject();
            res.put("ok", true);
            res.put("playlists", newPls.length());
            res.put("songs", songCount);
            return res.toString();
        } catch (Exception e) {
            AppLog.e("Backup", "恢复备份失败: " + e, e);
            try {
                JSONObject res = new JSONObject();
                res.put("ok", false);
                res.put("error", String.valueOf(e));
                return res.toString();
            } catch (Exception ignored) {
                return "{}";
            }
        }
    }

    // ==================== 文件夹里的图片 ====================

    private static boolean isImage(String name, String mime) {
        if (mime != null && mime.startsWith("image/")) return true;
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".bmp") || lower.endsWith(".gif");
    }

    /** 音频文件夹内所有图片（递归）：[{rel, name}]，按路径自然排序。 */
    static JSONArray listImages(Context ctx) {
        JSONArray out = new JSONArray();
        try {
            Uri root = rootDocUri(ctx);
            if (root == null) return out;
            List<String[]> dirs = new ArrayList<>();
            dirs.add(new String[]{root.toString(), ""});
            List<String[]> imgs = new ArrayList<>();
            int guard = 0;
            while (!dirs.isEmpty() && guard++ < 500) {
                String[] di = dirs.remove(0);
                Uri dir = Uri.parse(di[0]);
                String dirRel = di[1];
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(dir, DocumentsContract.getDocumentId(dir));
                Cursor c = null;
                try {
                    c = ctx.getContentResolver().query(children, new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE,
                            DocumentsContract.Document.COLUMN_FLAGS
                    }, null, null, null);
                    while (c != null && c.moveToNext()) {
                        String id = c.getString(0);
                        String name = c.getString(1);
                        String mime = c.getString(2);
                        int flags = c.getInt(3);
                        if (name == null) continue;
                        boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)
                                || (mime == null && (flags & DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0);
                        String rel = dirRel.isEmpty() ? name : dirRel + "/" + name;
                        if (isDir) dirs.add(new String[]{DocumentsContract.buildDocumentUriUsingTree(dir, id).toString(), rel});
                        else if (isImage(name, mime)) imgs.add(new String[]{rel, name});
                    }
                } catch (Exception ignored) {
                } finally {
                    if (c != null) c.close();
                }
            }
            Collections.sort(imgs, new Comparator<String[]>() {
                @Override
                public int compare(String[] a, String[] b) {
                    return MainActivity.naturalCompare(a[0], b[0]);
                }
            });
            for (String[] im : imgs) {
                JSONObject o = new JSONObject();
                o.put("rel", im[0]);
                o.put("name", im[1]);
                out.put(o);
            }
        } catch (Exception e) {
            AppLog.e("Backup", "列出图片失败: " + e, e);
        }
        return out;
    }
}
