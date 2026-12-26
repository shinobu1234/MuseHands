package com.shinobu.musehands;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/**
 * cache/shared/（と Android 9 以下の Download/MuseHands/）のファイルを
 * content://com.shinobu.musehands.files/<dest>/<name> として一時許可付きで渡すための provider。
 * exported=false + grantUriPermissions=true。読み取り専用。
 * URI は dest と単一 basename の2セグメントだけを受け付け、任意パスへは辿れない。
 */
public class SharedFileProvider extends ContentProvider {

    @Override public boolean onCreate() {
        return true;
    }

    private File resolve(Uri uri) {
        if (getContext() == null) return null;
        List<String> seg = uri.getPathSegments();
        if (seg.size() != 2) return null;
        String dest = seg.get(0);
        if (!FileStore.isValidDest(dest)) return null;
        File f = FileStore.resolveFile(getContext(), dest, seg.get(1));
        if (f == null || !f.isFile()) return null;
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && !mode.equals("r") && !mode.equals("rt")) {
            throw new FileNotFoundException("read only: " + uri);
        }
        File f = resolve(uri);
        if (f == null) throw new FileNotFoundException("not found: " + uri);
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File f = resolve(uri);
        if (f == null) return null;
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
            else row[i] = null;
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override public String getType(Uri uri) {
        File f = resolve(uri);
        return f != null ? FileStore.mimeOf(f.getName()) : null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read only");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException("read only");
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException("read only");
    }
}
