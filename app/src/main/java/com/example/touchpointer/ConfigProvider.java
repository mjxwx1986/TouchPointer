package com.example.touchpointer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

import org.json.JSONObject;

/**
 * 配置查询通道：system_server（系统框架 hook）跨进程读取设置用。
 * XSharedPreferences 在部分系统上被 SELinux 拦截，走这里兜底。
 */
public class ConfigProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        SharedPreferences sp = getContext().getSharedPreferences("touchpointer_prefs", 0);
        try {
            JSONObject json = new JSONObject();
            json.put("enabled", sp.getBoolean("enabled", true));
            json.put("scale", sp.getInt("scale_pct", 100));
            json.put("alpha", sp.getInt("alpha_pct", 100));
            json.put("offx", sp.getInt("offset_x", 0));
            json.put("offy", sp.getInt("offset_y", 0));
            json.put("icon", sp.getString("icon_b64", ""));
            MatrixCursor c = new MatrixCursor(new String[]{"json"});
            c.addRow(new String[]{json.toString()});
            return c;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.touchpointer.config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
