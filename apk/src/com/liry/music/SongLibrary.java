package com.liry.music;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

/**
 * 歌曲库：给每首歌一个稳定的 sid（不随路径变化），文件移动/改名后重新扫描时，
 * 用 文件名+大小 或 音频内容指纹 认回原来的记录。找不到的歌只标记失效，不自动删除。
 */
class SongLibrary {
    private static final String KEY_LIB = "song_library";
    private static final int FP_HEAD = 65536;      // 指纹读取的头部/尾部字节数
    private static final List<String> AUDIO_EXT = Arrays.asList(
            ".m4a", ".mp3", ".flac", ".wav", ".ogg", ".aac", ".opus", ".wma", ".aiff", ".m4b");
    private static SongLibrary sInstance;

    private final Context ctx;
    private final SharedPreferences prefs;
    private JSONObject doc;       // {seq, songs:[{sid,uri,prevUri,name,size,fp,missing}]}
    private boolean filling = false;

    static synchronized SongLibrary get(Context c) {
        if (sInstance == null) sInstance = new SongLibrary(c.getApplicationContext());
        return sInstance;
    }

    private SongLibrary(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("music_prefs", Context.MODE_PRIVATE);
    }

    // ==================== 存取 ====================

    private void ensureLoadedLocked() {
        if (doc != null) return;
        String s = prefs.getString(KEY_LIB, "");
        if (s != null && !s.isEmpty()) {
            try { doc = new JSONObject(s); } catch (Exception e) { doc = null; }
        }
        if (doc == null) doc = seedFromUiState();
        if (doc.optJSONArray("songs") == null) {
            try { doc.put("songs", new JSONArray()); } catch (Exception ignored) {}
        }
    }

    /** 首次升级：用旧版 ui_state 里的 allSongs 建库，升级前刚改过名的歌曲也能被认回来。 */
    private JSONObject seedFromUiState() {
        JSONObject d = new JSONObject();
        try {
            JSONArray songs = new JSONArray();
            int seq = 0;
            JSONObject st = new JSONObject(prefs.getString("ui_state", "{}"));
            JSONArray old = st.optJSONArray("allSongs");
            if (old != null) {
                for (int i = 0; i < old.length(); i++) {
                    JSONObject o = old.optJSONObject(i);
                    if (o == null) continue;
                    String uri = o.optString("uri", "");
                    if (uri.isEmpty()) continue;
                    JSONObject e = new JSONObject();
                    String oldSid = o.optString("sid", "");
                    if (!oldSid.isEmpty() && oldSid.startsWith("s")) {
                        e.put("sid", oldSid);
                        try { seq = Math.max(seq, Integer.parseInt(oldSid.substring(1))); } catch (Exception ignored) {}
                    } else {
                        e.put("sid", "s" + (++seq));
                    }
                    e.put("uri", uri);
                    e.put("name", o.optString("name", ""));
                    e.put("size", o.optLong("size", 0));
                    e.put("fp", "");
                    e.put("missing", 0);
                    songs.put(e);
                }
            }
            d.put("seq", seq);
            d.put("songs", songs);
        } catch (Exception e) {
            try {
                d = new JSONObject();
                d.put("seq", 0);
                d.put("songs", new JSONArray());
            } catch (Exception ignored) {}
        }
        return d;
    }

    private void saveLocked() {
        try { prefs.edit().putString(KEY_LIB, doc.toString()).apply(); } catch (Exception ignored) {}
    }

    private JSONArray songsLocked() {
        ensureLoadedLocked();
        JSONArray a = doc.optJSONArray("songs");
        if (a == null) {
            a = new JSONArray();
            try { doc.put("songs", a); } catch (Exception ignored) {}
        }
        return a;
    }

    // ==================== 查询 ====================

    /** uri 对应的 sid；也会查 prevUri（改名前最后一次的 uri）。 */
    public synchronized String sidForUri(String uri) {
        if (uri == null || uri.isEmpty()) return "";
        JSONArray songs = songsLocked();
        String viaPrev = "";
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e == null) continue;
            if (uri.equals(e.optString("uri", ""))) return e.optString("sid", "");
            if (viaPrev.isEmpty() && uri.equals(e.optString("prevUri", ""))) viaPrev = e.optString("sid", "");
        }
        return viaPrev;
    }

    /** sid 当前可用的 uri；找不到或已失效返回 ""。 */
    public synchronized String uriForSid(String sid) {
        if (sid == null || sid.isEmpty()) return "";
        JSONArray songs = songsLocked();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e != null && sid.equals(e.optString("sid", "")) && e.optInt("missing", 0) != 1) {
                return e.optString("uri", "");
            }
        }
        return "";
    }

    /** 相对音频文件夹的路径（用 / 分隔）；没有记录返回 ""。 */
    public synchronized String relForSid(String sid) {
        if (sid == null || sid.isEmpty()) return "";
        JSONArray songs = songsLocked();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e != null && sid.equals(e.optString("sid", ""))) return e.optString("rel", "");
        }
        return "";
    }

    /** 相对路径 → sid（优先未失效的）；找不到返回 ""。 */
    public synchronized String sidForRel(String rel) {
        if (rel == null || rel.isEmpty()) return "";
        JSONArray songs = songsLocked();
        String hit = "";
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e == null || !rel.equals(e.optString("rel", ""))) continue;
            if (e.optInt("missing", 0) != 1) return e.optString("sid", "");
            if (hit.isEmpty()) hit = e.optString("sid", "");
        }
        return hit;
    }

    /** 音频文件夹内的相对路径 → 文档 Uri（走已授权的目录树）；路径不存在返回 null。 */
    public Uri documentUriForRel(String rel) {
        if (rel == null || rel.isEmpty()) return null;
        String uriStr = prefs.getString("dir_uri", "");
        if (uriStr == null || uriStr.isEmpty()) return null;
        try {
            Uri treeUri = Uri.parse(uriStr);
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            Uri cur = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
            String[] segs = rel.split("/");
            for (String seg : segs) {
                if (seg.isEmpty() || seg.equals("..")) return null;
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(cur, DocumentsContract.getDocumentId(cur));
                Cursor c = null;
                Uri hit = null;
                try {
                    c = ctx.getContentResolver().query(children, new String[]{
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
                    while (c != null && c.moveToNext()) {
                        if (seg.equals(c.getString(1))) {
                            hit = DocumentsContract.buildDocumentUriUsingTree(cur, c.getString(0));
                            break;
                        }
                    }
                } finally {
                    if (c != null) c.close();
                }
                if (hit == null) return null;
                cur = hit;
            }
            return cur;
        } catch (Exception e) {
            return null;
        }
    }

    /** 封面磁盘缓存键：sid + 大小；找不到 sid 时退回 uri 的哈希。 */
    public synchronized String coverKey(String uri) {
        String sid = sidForUri(uri);
        long size = 0;
        JSONArray songs = songsLocked();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e != null && uri.equals(e.optString("uri", ""))) { size = e.optLong("size", 0); break; }
        }
        if (sid.isEmpty()) sid = "u" + sha1(uri).substring(0, 12);
        return sid + "_" + size;
    }

    public synchronized void purgeMissing() {
        JSONArray songs = songsLocked();
        JSONArray out = new JSONArray();
        for (int i = 0; i < songs.length(); i++) {
            JSONObject e = songs.optJSONObject(i);
            if (e != null && e.optInt("missing", 0) != 1) out.put(e);
        }
        try { doc.put("songs", out); } catch (Exception ignored) {}
        saveLocked();
    }

    // ==================== 扫描与核对 ====================

    /** 扫描目录并与歌曲库核对。返回 {songs:[...], missing:[...], complete:true} */
    public JSONObject scan() {
        JSONArray present = new JSONArray();
        JSONArray missing = new JSONArray();
        JSONArray unread = new JSONArray();
        boolean complete = true;
        String uriStr = prefs.getString("dir_uri", "");
        List<String[]> found = new ArrayList<>();
        if (uriStr.isEmpty()) {
            complete = false;   // 没配目录：不把已有歌曲误判为失效
        } else {
            Uri treeUri = Uri.parse(uriStr);
            try {
                Uri root = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri));
                List<String[]> dirs = new ArrayList<>();   // {uri, 相对音频文件夹的路径}
                dirs.add(new String[]{root.toString(), ""});
                int guard = 0;
                while (!dirs.isEmpty() && guard++ < 500) {
                    String[] di = dirs.remove(0);
                    Uri dir = Uri.parse(di[0]);
                    String dirRel = di[1];
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(dir,
                            DocumentsContract.getDocumentId(dir));
                    Cursor c = null;
                    try {
                        c = ctx.getContentResolver().query(children, new String[]{
                                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                DocumentsContract.Document.COLUMN_MIME_TYPE,
                                DocumentsContract.Document.COLUMN_SIZE,
                                DocumentsContract.Document.COLUMN_FLAGS
                        }, null, null, null);
                        if (c == null) {
                            complete = false;
                            continue;
                        }
                        while (c.moveToNext()) {
                            String id = c.getString(0);
                            String name = c.getString(1);
                            String mime = c.getString(2);
                            long size = c.getLong(3);
                            int flags = c.getInt(4);
                            if (name == null) continue;
                            boolean isDir = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)
                                    || (mime == null && (flags & DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0);
                            Uri child = DocumentsContract.buildDocumentUriUsingTree(dir, id);
                            String rel = dirRel.isEmpty() ? name : dirRel + "/" + name;
                            if (isDir) {
                                dirs.add(new String[]{child.toString(), rel});
                            } else if (isAudio(name, mime)) {
                                found.add(new String[]{child.toString(), name, String.valueOf(size), rel});
                            }
                        }
                    } catch (Exception e) {
                        complete = false;   // 这一层没读全，不做失效标记
                    } finally {
                        if (c != null) c.close();
                    }
                }
                if (!dirs.isEmpty()) complete = false;   // 目录超过上限被截断
            } catch (Exception e) {
                complete = false;
                AppLog.e("Scan", "扫描目录失败: " + e, e);
            }
        }

        synchronized (this) {
            JSONArray songs = songsLocked();
            int n = songs.length();
            List<JSONObject> entries = new ArrayList<>();
            HashMap<String, Integer> byUri = new HashMap<>();
            for (int i = 0; i < n; i++) {
                JSONObject e = songs.optJSONObject(i);
                if (e == null) e = new JSONObject();
                entries.add(e);
                String u = e.optString("uri", "");
                if (!u.isEmpty()) byUri.put(u, i);
            }
            boolean[] used = new boolean[n];
            boolean[] seen = new boolean[n];
            String[] foundSid = new String[found.size()];

            // 1. URI 原样匹配
            for (int fi = 0; fi < found.size(); fi++) {
                String[] f = found.get(fi);
                Integer idx = byUri.get(f[0]);
                if (idx == null || used[idx]) continue;
                JSONObject e = entries.get(idx);
                used[idx] = true;
                seen[idx] = true;
                foundSid[fi] = e.optString("sid", "");
                try {
                    e.put("name", f[1]);
                    e.put("size", Long.parseLong(f[2]));
                    e.put("rel", f[3]);
                    e.remove("prevUri");
                    e.put("missing", 0);
                } catch (Exception ignored) {}
            }

            // 2. 文件名 + 大小 唯一匹配（改目录名最常用的情况）
            List<Integer> freeIdx = new ArrayList<>();
            for (int i = 0; i < n; i++) if (!used[i]) freeIdx.add(i);
            for (int fi = 0; fi < found.size(); fi++) {
                if (foundSid[fi] != null) continue;
                String[] f = found.get(fi);
                long sz = Long.parseLong(f[2]);
                List<Integer> cand = new ArrayList<>();
                for (int i : freeIdx) {
                    if (used[i]) continue;
                    JSONObject e = entries.get(i);
                    if (f[1].equals(e.optString("name", "")) && sz == e.optLong("size", 0)) cand.add(i);
                }
                if (cand.size() == 1) {
                    int i = cand.get(0);
                    attach(entries.get(i), f[0], f[1], sz);
                    try { entries.get(i).put("rel", f[3]); } catch (Exception ignored) {}
                    used[i] = true;
                    seen[i] = true;
                    foundSid[fi] = entries.get(i).optString("sid", "");
                } else if (cand.size() > 1) {
                    // 同名同大小有多个：用指纹区分
                    String fp = computeFingerprint(f[0], sz);
                    Integer pick = null;
                    for (int i : cand) {
                        if (!fp.isEmpty() && fp.equals(entries.get(i).optString("fp", ""))) {
                            if (pick != null) { pick = null; break; }
                            pick = i;
                        }
                    }
                    if (pick != null) {
                        attach(entries.get(pick), f[0], f[1], sz);
                        try { entries.get(pick).put("rel", f[3]); } catch (Exception ignored) {}
                        used[pick] = true;
                        seen[pick] = true;
                        foundSid[fi] = entries.get(pick).optString("sid", "");
                    }
                }
            }

            // 3. 内容指纹匹配（连文件名也改了）：只有存在未匹配的旧记录时才读指纹
            boolean anyFree = false;
            for (int i = 0; i < n; i++) if (!used[i]) { anyFree = true; break; }
            for (int fi = 0; fi < found.size(); fi++) {
                if (foundSid[fi] != null) continue;
                String[] f = found.get(fi);
                long sz = Long.parseLong(f[2]);
                String fp = anyFree ? computeFingerprint(f[0], sz) : "";
                int pick = -1;
                if (!fp.isEmpty()) {
                    for (int i = 0; i < n; i++) {
                        if (used[i]) continue;
                        JSONObject e = entries.get(i);
                        if (fp.equals(e.optString("fp", ""))) { pick = i; break; }
                    }
                }
                if (pick >= 0) {
                    attach(entries.get(pick), f[0], f[1], sz);
                    try { entries.get(pick).put("rel", f[3]); } catch (Exception ignored) {}
                    used[pick] = true;
                    seen[pick] = true;
                    foundSid[fi] = entries.get(pick).optString("sid", "");
                } else {
                    // 3b. 新歌（指纹交给后台补算）
                    JSONObject e = new JSONObject();
                    try {
                        int seq = doc.optInt("seq", 0) + 1;
                        doc.put("seq", seq);
                        e.put("sid", "s" + seq);
                        e.put("uri", f[0]);
                        e.put("name", f[1]);
                        e.put("size", sz);
                        e.put("rel", f[3]);
                        e.put("fp", fp);
                        e.put("missing", 0);
                    } catch (Exception ignored) {}
                    entries.add(e);
                    used = Arrays.copyOf(used, entries.size());
                    seen = Arrays.copyOf(seen, entries.size());
                    used[entries.size() - 1] = true;
                    seen[entries.size() - 1] = true;
                    foundSid[fi] = e.optString("sid", "");
                }
            }

            // 4. 标记失效（只在扫描完整时）
            if (complete) {
                for (int i = 0; i < n && i < entries.size(); i++) {
                    if (!seen[i]) {
                        try { entries.get(i).put("missing", 1); } catch (Exception ignored) {}
                    }
                }
            }

            // 5. 写回 songs
            JSONArray out = new JSONArray();
            for (JSONObject e : entries) out.put(e);
            try { doc.put("songs", out); } catch (Exception ignored) {}
            saveLocked();

            // 6. 输出（按歌名自然排序）；absent 是扫描不完整时没读到的歌，未判失效但也要保留
            List<JSONObject> ps = new ArrayList<>();
            List<JSONObject> ms = new ArrayList<>();
            List<JSONObject> absent = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                JSONObject e = entries.get(i);
                if (e.optInt("missing", 0) == 1) ms.add(e);
                else if (i < seen.length && !seen[i]) absent.add(e);
                else ps.add(e);
            }
            Comparator<JSONObject> cmp = new Comparator<JSONObject>() {
                @Override
                public int compare(JSONObject a, JSONObject b) {
                    return MainActivity.naturalCompare(a.optString("name", ""), b.optString("name", ""));
                }
            };
            Collections.sort(ps, cmp);
            Collections.sort(ms, cmp);
            Collections.sort(absent, cmp);
            for (JSONObject e : ps) present.put(toOut(e));
            for (JSONObject e : ms) missing.put(toOut(e));
            for (JSONObject e : absent) unread.put(toOut(e));
        }

        JSONObject result = new JSONObject();
        try {
            result.put("songs", present);
            result.put("missing", missing);
            result.put("absent", unread);
            result.put("complete", complete);
        } catch (Exception ignored) {}
        return result;
    }

    private JSONObject toOut(JSONObject e) {
        JSONObject o = new JSONObject();
        try {
            o.put("sid", e.optString("sid", ""));
            o.put("uri", e.optString("uri", ""));
            o.put("name", e.optString("name", ""));
            o.put("size", e.optLong("size", 0));
            o.put("rel", e.optString("rel", ""));
            if (e.has("prevUri") && !e.optString("prevUri", "").isEmpty()) {
                o.put("prevUri", e.optString("prevUri", ""));
            }
        } catch (Exception ignored) {}
        return o;
    }

    private void attach(JSONObject e, String uri, String name, long size) {
        try {
            String old = e.optString("uri", "");
            if (!old.isEmpty() && !old.equals(uri)) e.put("prevUri", old);
            e.put("uri", uri);
            e.put("name", name);
            e.put("size", size);
            e.put("missing", 0);
        } catch (Exception ignored) {}
    }

    private static boolean isAudio(String name, String mime) {
        if (mime != null && mime.startsWith("audio/")) return true;
        String lower = name.toLowerCase(Locale.US);
        for (String ext : AUDIO_EXT) if (lower.endsWith(ext)) return true;
        return false;
    }

    // ==================== 指纹（后台补算） ====================

    /** 启动后台线程，给所有还没有指纹的歌补算；只需读每首歌头尾各 64KB。 */
    public void startFingerprintFill() {
        final List<String[]> targets = new ArrayList<>();
        synchronized (this) {
            if (filling) return;
            filling = true;
            JSONArray songs = songsLocked();
            for (int i = 0; i < songs.length(); i++) {
                JSONObject e = songs.optJSONObject(i);
                if (e == null || e.optInt("missing", 0) == 1) continue;
                if (!e.optString("fp", "").isEmpty()) continue;
                targets.add(new String[]{e.optString("sid", ""), e.optString("uri", ""), String.valueOf(e.optLong("size", 0))});
            }
            if (targets.isEmpty()) { filling = false; return; }
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int done = 0;
                    for (String[] t : targets) {
                        String fp = computeFingerprint(t[1], Long.parseLong(t[2]));
                        if (fp.isEmpty()) fp = "-";   // 算不出来也记一下，避免每次重试
                        synchronized (SongLibrary.this) {
                            JSONArray songs = songsLocked();
                            for (int i = 0; i < songs.length(); i++) {
                                JSONObject e = songs.optJSONObject(i);
                                if (e != null && t[0].equals(e.optString("sid", "")) && e.optString("fp", "").isEmpty()) {
                                    try { e.put("fp", fp); } catch (Exception ignored) {}
                                    break;
                                }
                            }
                            if (++done % 5 == 0) saveLocked();
                        }
                    }
                    synchronized (SongLibrary.this) { saveLocked(); }
                } catch (Exception e) {
                    AppLog.w("Scan", "补算指纹失败: " + e);
                } finally {
                    synchronized (SongLibrary.this) { filling = false; }
                }
            }
        }, "fingerprint-fill").start();
    }

    /** 音频指纹：解码无关。m4a 取 mdat 盒子头尾各 64KB，其它格式取文件头尾各 64KB。 */
    String computeFingerprint(String uri, long fileSize) {
        try {
            long[] md = findMdat(uri);
            if (md != null) {
                long off = md[0], len = md[1];
                if (len < 0) len = fileSize > off ? fileSize - off : 0;
                if (len > 0) {
                    int hl = (int) Math.min(FP_HEAD, len);
                    byte[] head = readAt(uri, off, hl);
                    byte[] tail = null;
                    if (len > FP_HEAD) tail = readAt(uri, off + len - hl, hl);
                    if (head != null) {
                        MessageDigest d = MessageDigest.getInstance("SHA-256");
                        d.update(("m4a:" + len + ":").getBytes("UTF-8"));
                        d.update(head);
                        if (tail != null) d.update(tail);
                        return hex(d.digest());
                    }
                }
            }
        } catch (Exception ignored) {}
        try {
            int hl = (int) Math.min(FP_HEAD, fileSize > 0 ? fileSize : FP_HEAD);
            byte[] head = readAt(uri, 0, hl);
            if (head == null) return "";
            byte[] tail = null;
            if (fileSize > FP_HEAD) tail = readAt(uri, fileSize - (int) Math.min(FP_HEAD, fileSize), hl);
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(("raw:" + fileSize + ":").getBytes("UTF-8"));
            d.update(head);
            if (tail != null) d.update(tail);
            return hex(d.digest());
        } catch (Exception e) {
            return "";
        }
    }

    /** 找到 mp4/m4a 的 mdat 盒子，返回 [数据偏移, 长度(-1 表示到文件尾)]；不是 mp4 返回 null。 */
    private long[] findMdat(String uri) {
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(Uri.parse(uri));
            if (in == null) return null;
            byte[] h = new byte[16];
            long pos = 0;
            for (int guard = 0; guard < 200; guard++) {
                if (!readFully(in, h, 8)) return null;
                long size = ((long) (h[0] & 0xFF) << 24) | ((h[1] & 0xFF) << 16)
                        | ((h[2] & 0xFF) << 8) | (h[3] & 0xFF);
                String type = new String(h, 4, 4, "ISO-8859-1");
                int hdr = 8;
                if (size == 1) {
                    if (!readFully(in, h, 8)) return null;
                    size = 0;
                    for (int k = 0; k < 8; k++) size = (size << 8) | (h[k] & 0xFF);
                    hdr = 16;
                } else if (size == 0) {
                    size = -1;
                }
                if ("mdat".equals(type)) return new long[]{pos + hdr, size};
                if (size < hdr) return null;
                if (size == -1) return null;
                if (!skipFully(in, size - hdr)) return null;
                pos += size;
                if (pos > 4L * 1024 * 1024 * 1024L) return null;
            }
        } catch (Exception ignored) {
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
        return null;
    }

    private byte[] readAt(String uri, long offset, int len) {
        if (len <= 0) return null;
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(Uri.parse(uri));
            if (in == null) return null;
            if (!skipFully(in, offset)) return null;
            byte[] buf = new byte[len];
            int got = 0;
            while (got < len) {
                int n = in.read(buf, got, len - got);
                if (n < 0) break;
                got += n;
            }
            return got == len ? buf : (got > 0 ? Arrays.copyOf(buf, got) : null);
        } catch (Exception e) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) {}
        }
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) {
        int got = 0;
        try {
            while (got < len) {
                int n = in.read(buf, got, len - got);
                if (n < 0) return false;
                got += n;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean skipFully(InputStream in, long n) {
        try {
            long left = n;
            byte[] tmp = null;
            while (left > 0) {
                long s = in.skip(left);
                if (s > 0) { left -= s; continue; }
                if (tmp == null) tmp = new byte[8192];
                int r = in.read(tmp, 0, (int) Math.min(tmp.length, left));
                if (r < 0) return false;
                left -= r;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    static String sha1(String s) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-1");
            return hex(d.digest((s == null ? "" : s).getBytes("UTF-8")));
        } catch (Exception e) {
            return Integer.toHexString(s == null ? 0 : s.hashCode());
        }
    }
}
