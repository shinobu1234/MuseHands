package com.shinobu.musehands;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * ファイル転送の保存先。
 * downloads: Android 10+ は MediaStore.Downloads の Download/MuseHands/、
 *            Android 9 以下は外部ストレージ Download/MuseHands/（要ストレージ権限）。
 * cache: アプリ cache/shared/（秘密情報・一時ファイル向け。content URI で一時許可して渡す）。
 * ファイル名は単一の basename のみ許可し、サブフォルダ指定は受け付けない。
 */
public final class FileStore {
    public static final String DEST_DOWNLOADS = "downloads";
    public static final String DEST_CACHE = "cache";
    public static final String AUTHORITY = "com.shinobu.musehands.files";
    public static final long MAX_UPLOAD_BYTES = 100L * 1024L * 1024L;
    private static final String RELATIVE_PATH = "Download/MuseHands";

    private FileStore() {}

    public static final class Entry {
        public String name;
        public String dest;
        public long size;
        public long modified;
        public String mime;
        public Uri uri;

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("dest", dest);
            o.put("size", size);
            o.put("modified", modified);
            o.put("mime", mime);
            o.put("uri", uri != null ? uri.toString() : "");
            return o;
        }
    }

    public static final class DownloadHandle {
        public InputStream stream;
        public long size;
        public String mime;
        public String name;
    }

    public static final class UploadResult {
        public Entry entry;
        public String sha256;
    }

    public static boolean isValidDest(String dest) {
        return DEST_DOWNLOADS.equals(dest) || DEST_CACHE.equals(dest);
    }

    /** 単一 basename のみ許可。スラッシュ・制御文字・.・.. は拒否する。 */
    public static String validateName(String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..") || n.length() > 200) return null;
        for (int i = 0; i < n.length(); i++) {
            char c = n.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) return null;
        }
        return n;
    }

    public static String mimeOf(String name) {
        String ext = "";
        int dot = name != null ? name.lastIndexOf('.') : -1;
        if (dot >= 0 && dot < name.length() - 1) {
            ext = name.substring(dot + 1).toLowerCase(Locale.US);
        }
        if ("apk".equals(ext)) return "application/vnd.android.package-archive";
        if (!ext.isEmpty()) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
        }
        if ("txt".equals(ext) || "log".equals(ext) || "md".equals(ext)) return "text/plain";
        if ("json".equals(ext)) return "application/json";
        if ("jsonl".equals(ext)) return "application/x-ndjson";
        return "application/octet-stream";
    }

    public static File cacheDir(Context c) {
        File d = new File(c.getCacheDir(), "shared");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static File legacyDownloadsDir() {
        File base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        return new File(base, "MuseHands");
    }

    public static Uri providerUri(String dest, String name) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(dest)
                .appendPath(name)
                .build();
    }

    /** cache（と Android 9 以下の downloads）の実ファイルを安全に解決する。範囲外は null。 */
    public static File resolveFile(Context c, String dest, String name) {
        String n = validateName(name);
        if (n == null) return null;
        File base;
        if (DEST_CACHE.equals(dest)) base = cacheDir(c);
        else if (DEST_DOWNLOADS.equals(dest) && Build.VERSION.SDK_INT < 29) base = legacyDownloadsDir();
        else return null;
        try {
            File f = new File(base, n);
            String basePath = base.getCanonicalPath();
            String path = f.getCanonicalPath();
            if (!path.startsWith(basePath + File.separator)) return null;
            return f;
        } catch (Exception e) {
            return null;
        }
    }

    // ---- upload ----

    /**
     * body を一時ファイルへ受けて SHA-256 を計算し、成功してから保存先へ確定する。
     * contentLength は呼び出し側で検証済み（必須・上限内）であること。
     */
    public static UploadResult upload(Context c, String dest, String name,
                                      InputStream body, long contentLength) throws Exception {
        File tmpDir = new File(c.getCacheDir(), "upload-tmp");
        if (!tmpDir.exists()) tmpDir.mkdirs();
        File tmp = File.createTempFile("up-", ".part", tmpDir);
        String sha;
        try {
            sha = receiveToFile(body, tmp, contentLength);
            Entry e;
            if (DEST_CACHE.equals(dest)) e = commitToCache(c, name, tmp);
            else if (Build.VERSION.SDK_INT >= 29) e = commitToMediaStore(c, name, tmp);
            else e = commitToLegacyDownloads(name, tmp);
            UploadResult r = new UploadResult();
            r.entry = e;
            r.sha256 = sha;
            return r;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    // ---- 分けて送る upload ----

    public static final class PartResult {
        /** この呼び出しの後、アプリ側にたまっているバイト数。 */
        public long received;
        /** offset が、たまっている量と合わなかった（何も書いていない）。 */
        public boolean offsetMismatch;
        /** 書くと total を超える（何も書いていない）。 */
        public boolean overTotal;
        /** total に達して保存先へ確定したときだけ入る。 */
        public UploadResult done;
    }

    private static File partFile(Context c, String dest, String name) throws Exception {
        File dir = new File(c.getCacheDir(), "upload-parts");
        if (!dir.exists()) dir.mkdirs();
        // 名前が長くてもファイル名の上限に当たらないよう、置き場の名前は短いハッシュにする
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        String key = hex(md.digest((dest + "/" + name).getBytes("UTF-8"))).substring(0, 32);
        return new File(dir, key + ".part");
    }

    /**
     * 大きなファイルを何回かに分けて受ける。offset は「これまでに送った量」。
     * 0 なら最初から。たまっている量と合えば後ろへ足し、total に達したら通常の upload と
     * 同じ保存先へ確定して全体の SHA-256 を返す。合わなければ何も書かずに今の量を返す。
     */
    public static synchronized PartResult uploadPart(Context c, String dest, String name,
                                                     InputStream body, long length,
                                                     long offset, long total) throws Exception {
        File part = partFile(c, dest, name);
        PartResult r = new PartResult();
        long have = part.exists() ? part.length() : 0L;
        if (offset == 0L) {
            have = 0L; // 最初からやり直す（下で上書き）
        } else if (offset != have) {
            r.received = have;
            r.offsetMismatch = true;
            return r;
        }
        if (have + length > total) {
            r.received = have;
            r.overTotal = true;
            return r;
        }
        byte[] buf = new byte[64 * 1024];
        long remaining = length;
        try (OutputStream out = new FileOutputStream(part, offset != 0L)) {
            while (remaining > 0) {
                int n = body.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) throw new IOException("unexpected end of body: " + remaining + " bytes missing");
                out.write(buf, 0, n);
                remaining -= n;
            }
        } catch (Exception e) {
            // 途中で切れた分は捨て、この呼び出しの前の量へ戻す。次は同じ offset から送り直せる
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(part, "rw")) {
                raf.setLength(have);
            } catch (Exception ignored) {}
            throw e;
        }
        r.received = part.length();
        if (r.received == total) {
            Entry e;
            if (DEST_CACHE.equals(dest)) e = commitToCache(c, name, part);
            else if (Build.VERSION.SDK_INT >= 29) e = commitToMediaStore(c, name, part);
            else e = commitToLegacyDownloads(name, part);
            UploadResult u = new UploadResult();
            u.entry = e;
            u.sha256 = sha256OfFile(part);
            part.delete();
            r.done = u;
        }
        return r;
    }

    private static String receiveToFile(InputStream in, File tmp, long length) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        long remaining = length;
        try (OutputStream out = new FileOutputStream(tmp)) {
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, want);
                if (n < 0) throw new IOException("unexpected end of body: " + remaining + " bytes missing");
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                remaining -= n;
            }
        }
        return hex(md.digest());
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    public static String sha256OfFile(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
        }
        return hex(md.digest());
    }

    private static Entry commitToCache(Context c, String name, File tmp) throws Exception {
        File dst = resolveFile(c, DEST_CACHE, name);
        if (dst == null) throw new IOException("invalid name");
        copyFile(tmp, dst);
        return entryOfFile(DEST_CACHE, dst);
    }

    private static Entry commitToLegacyDownloads(String name, File tmp) throws Exception {
        File dir = legacyDownloadsDir();
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("cannot create Download/MuseHands (storage permission?)");
        }
        File dst = new File(dir, name);
        copyFile(tmp, dst);
        return entryOfFile(DEST_DOWNLOADS, dst);
    }

    private static Entry commitToMediaStore(Context c, String name, File tmp) throws Exception {
        ContentResolver resolver = c.getContentResolver();
        // 同名があれば置き換える（受信完了後にだけ消す）
        Entry existing = findInMediaStore(c, name);
        if (existing != null && existing.uri != null) {
            try { resolver.delete(existing.uri, null, null); } catch (Exception ignored) {}
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, mimeOf(name));
        values.put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("MediaStore insert failed");
        try {
            try (InputStream in = new FileInputStream(tmp);
                 OutputStream out = resolver.openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("cannot open MediaStore output");
                copyStream(in, out);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
        } catch (Exception e) {
            try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }
        Entry found = queryMediaStoreByUri(c, uri);
        if (found != null) return found;
        Entry e = new Entry();
        e.name = name;
        e.dest = DEST_DOWNLOADS;
        e.size = tmp.length();
        e.modified = System.currentTimeMillis();
        e.mime = mimeOf(name);
        e.uri = uri;
        return e;
    }

    private static void copyFile(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst, false)) {
            copyStream(in, out);
        }
    }

    public static void copyStream(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        out.flush();
    }

    private static Entry entryOfFile(String dest, File f) {
        Entry e = new Entry();
        e.name = f.getName();
        e.dest = dest;
        e.size = f.length();
        e.modified = f.lastModified();
        e.mime = mimeOf(f.getName());
        e.uri = providerUri(dest, f.getName());
        return e;
    }

    // ---- list / find ----

    public static JSONArray list(Context c, String dest) throws Exception {
        List<Entry> items = new ArrayList<>();
        if (DEST_CACHE.equals(dest)) {
            File[] files = cacheDir(c).listFiles();
            if (files != null) for (File f : files) {
                if (f.isFile()) items.add(entryOfFile(DEST_CACHE, f));
            }
        } else if (Build.VERSION.SDK_INT >= 29) {
            items.addAll(queryMediaStore(c, null));
        } else {
            File[] files = legacyDownloadsDir().listFiles();
            if (files != null) for (File f : files) {
                if (f.isFile()) items.add(entryOfFile(DEST_DOWNLOADS, f));
            }
        }
        Collections.sort(items, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        JSONArray a = new JSONArray();
        for (Entry e : items) a.put(e.toJson());
        return a;
    }

    public static Entry find(Context c, String dest, String name) throws Exception {
        if (DEST_CACHE.equals(dest) || Build.VERSION.SDK_INT < 29) {
            File f = resolveFile(c, dest, name);
            if (f == null || !f.isFile()) return null;
            return entryOfFile(dest, f);
        }
        return findInMediaStore(c, name);
    }

    private static Entry findInMediaStore(Context c, String name) throws Exception {
        List<Entry> list = queryMediaStore(c, name);
        return list.isEmpty() ? null : list.get(0);
    }

    private static List<Entry> queryMediaStore(Context c, String onlyName) {
        List<Entry> items = new ArrayList<>();
        String[] projection = new String[]{
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.RELATIVE_PATH,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.MIME_TYPE
        };
        String selection = null;
        String[] args = null;
        if (onlyName != null) {
            selection = MediaStore.Downloads.DISPLAY_NAME + "=?";
            args = new String[]{onlyName};
        }
        Cursor cursor = null;
        try {
            cursor = c.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null);
            if (cursor == null) return items;
            int idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID);
            int nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME);
            int pathCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.RELATIVE_PATH);
            int sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE);
            int modCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED);
            int mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE);
            while (cursor.moveToNext()) {
                String rel = cursor.getString(pathCol);
                if (rel == null) continue;
                String norm = rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel;
                if (!RELATIVE_PATH.equals(norm)) continue;
                Entry e = new Entry();
                e.name = cursor.getString(nameCol);
                e.dest = DEST_DOWNLOADS;
                e.size = cursor.isNull(sizeCol) ? 0 : cursor.getLong(sizeCol);
                e.modified = cursor.isNull(modCol) ? 0 : cursor.getLong(modCol) * 1000L;
                String mime = cursor.getString(mimeCol);
                e.mime = mime != null ? mime : mimeOf(e.name);
                e.uri = Uri.withAppendedPath(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        String.valueOf(cursor.getLong(idCol)));
                items.add(e);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return items;
    }

    private static Entry queryMediaStoreByUri(Context c, Uri uri) {
        String[] projection = new String[]{
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.MIME_TYPE
        };
        Cursor cursor = null;
        try {
            cursor = c.getContentResolver().query(uri, projection, null, null, null);
            if (cursor == null || !cursor.moveToFirst()) return null;
            Entry e = new Entry();
            e.name = cursor.getString(0);
            e.dest = DEST_DOWNLOADS;
            e.size = cursor.isNull(1) ? 0 : cursor.getLong(1);
            e.modified = cursor.isNull(2) ? 0 : cursor.getLong(2) * 1000L;
            String mime = cursor.getString(3);
            e.mime = mime != null ? mime : mimeOf(e.name);
            e.uri = uri;
            return e;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    // ---- download / install 用 ----

    public static DownloadHandle openDownload(Context c, String dest, String name) throws Exception {
        Entry e = find(c, dest, name);
        if (e == null) return null;
        InputStream in;
        long size = e.size;
        if (DEST_DOWNLOADS.equals(dest) && Build.VERSION.SDK_INT >= 29) {
            try {
                android.content.res.AssetFileDescriptor afd =
                        c.getContentResolver().openAssetFileDescriptor(e.uri, "r");
                if (afd != null) {
                    if (afd.getLength() > size) size = afd.getLength();
                    afd.close();
                }
            } catch (Exception ignored) {}
            in = c.getContentResolver().openInputStream(e.uri);
        } else {
            File f = resolveFile(c, dest, name);
            if (f == null || !f.isFile()) return null;
            in = new FileInputStream(f);
        }
        if (in == null) return null;
        DownloadHandle h = new DownloadHandle();
        h.stream = in;
        h.size = size;
        h.mime = e.mime;
        h.name = e.name;
        return h;
    }

    /** APK解析など、実ファイルパスが要る処理用に cache へコピーする。呼び出し側が削除する。 */
    public static File copyToTempFile(Context c, String dest, String name) throws Exception {
        DownloadHandle h = openDownload(c, dest, name);
        if (h == null) return null;
        File dir = new File(c.getCacheDir(), "install-tmp");
        if (!dir.exists()) dir.mkdirs();
        File tmp = File.createTempFile("pkg-", ".apk", dir);
        try (InputStream in = h.stream; OutputStream out = new FileOutputStream(tmp)) {
            copyStream(in, out);
        }
        return tmp;
    }
}
