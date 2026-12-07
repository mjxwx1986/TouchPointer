package com.example.touchpointer;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

public class MainActivity extends Activity {

    private static final String PREFS = "touchpointer_prefs";
    private static final int PICK_ICON = 1001;

    private Switch swEnabled;
    private SeekBar sbScale, sbAlpha, sbOffX, sbOffY;
    private ImageView ivPreview;
    private SharedPreferences sp;
    private Bitmap customBitmap; // null = builtin

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        sp = getSharedPreferences(PREFS, MODE_PRIVATE);

        swEnabled = findViewById(R.id.sw_enabled);
        sbScale = findViewById(R.id.sb_scale);
        sbAlpha = findViewById(R.id.sb_alpha);
        sbOffX = findViewById(R.id.sb_offx);
        sbOffY = findViewById(R.id.sb_offy);
        ivPreview = findViewById(R.id.iv_preview);
        Button btnPick = findViewById(R.id.btn_pick);
        Button btnBuiltin = findViewById(R.id.btn_builtin);

        // 初始化控件状态（进度值都做了偏移映射）
        swEnabled.setChecked(sp.getBoolean("enabled", true));
        sbScale.setProgress(sp.getInt("scale_pct", 100) - 50);        // 50..300
        sbAlpha.setProgress(sp.getInt("alpha_pct", 100) - 20);        // 20..100
        sbOffX.setProgress(sp.getInt("offset_x", 0) + 100);           // -100..100
        sbOffY.setProgress(sp.getInt("offset_y", 0) + 100);

        String b64 = sp.getString("icon_b64", "");
        if (!b64.isEmpty()) {
            customBitmap = decodeB64(b64);
        }

        swEnabled.setOnCheckedChangeListener((b, v) -> save("enabled", v));
        sbScale.setOnSeekBarChangeListener(simpleListener(v -> save("scale_pct", v + 50)));
        sbAlpha.setOnSeekBarChangeListener(simpleListener(v -> save("alpha_pct", v + 20)));
        sbOffX.setOnSeekBarChangeListener(simpleListener(v -> save("offset_x", v - 100)));
        sbOffY.setOnSeekBarChangeListener(simpleListener(v -> save("offset_y", v - 100)));

        btnPick.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(i, "选择图标"), PICK_ICON);
        });

        btnBuiltin.setOnClickListener(v -> {
            customBitmap = null;
            sp.edit().putString("icon_b64", "").apply();
            notifyConfigChanged();
            updatePreview();
            Toast.makeText(this, "已恢复内置小手", Toast.LENGTH_SHORT).show();
        });

        updatePreview();
    }

    private interface IntSetter { void set(int v); }

    private SeekBar.OnSeekBarChangeListener simpleListener(final IntSetter setter) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                setter.set(v);
                updateLabels();
                updatePreview();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        };
    }

    private void save(String key, Object value) {
        SharedPreferences.Editor e = sp.edit();
        if (value instanceof Boolean) e.putBoolean(key, (Boolean) value);
        else if (value instanceof Integer) e.putInt(key, (Integer) value);
        else if (value instanceof String) e.putString(key, (String) value);
        e.apply();
        notifyConfigChanged();
    }

    /** 通知系统框架里的模块刷新图标（免重启生效） */
    private void notifyConfigChanged() {
        try {
            getContentResolver().notifyChange(
                    android.net.Uri.parse("content://com.example.touchpointer.config/config"), null);
        } catch (Exception ignored) {}
    }

    private void updateLabels() {
        ((android.widget.TextView) findViewById(R.id.lb_scale))
                .setText("大小：" + (sbScale.getProgress() + 50) + "%");
        ((android.widget.TextView) findViewById(R.id.lb_alpha))
                .setText("透明度：" + (sbAlpha.getProgress() + 20) + "%");
        ((android.widget.TextView) findViewById(R.id.lb_offx))
                .setText("触点横向校准：" + (sbOffX.getProgress() - 100));
        ((android.widget.TextView) findViewById(R.id.lb_offy))
                .setText("触点纵向校准：" + (sbOffY.getProgress() - 100));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_ICON && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                InputStream is = getContentResolver().openInputStream(uri);
                BitmapFactory.decodeStream(is, null, o);
                if (is != null) is.close();

                int sample = 1;
                while (o.outWidth / sample > 512 || o.outHeight / sample > 512) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = sample;
                is = getContentResolver().openInputStream(uri);
                Bitmap raw = BitmapFactory.decodeStream(is, null, o2);
                if (is != null) is.close();
                if (raw == null) {
                    Toast.makeText(this, "图片读取失败", Toast.LENGTH_SHORT).show();
                    return;
                }

                // 缩放到最大 200px，方形化避免变形
                int max = 200;
                float ratio = Math.min(max / (float) raw.getWidth(), max / (float) raw.getHeight());
                int w = Math.max(1, Math.round(raw.getWidth() * ratio));
                int h = Math.max(1, Math.round(raw.getHeight() * ratio));
                Bitmap scaled = Bitmap.createScaledBitmap(raw, w, h, true);

                customBitmap = scaled;
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.PNG, 100, bos);
                save("icon_b64", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP));
                updatePreview();
                Toast.makeText(this, "图标已更新", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "选择失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Bitmap decodeB64(String b64) {
        try {
            byte[] bytes = Base64.decode(b64, Base64.NO_WRAP);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap getSourceBitmap() {
        if (customBitmap != null) return customBitmap;
        return BitmapFactory.decodeResource(getResources(), R.drawable.pointer);
    }

    private void updatePreview() {
        Bitmap src = getSourceBitmap();
        if (src == null) return;
        float scale = (sbScale.getProgress() + 50) / 100f;
        int alphaPct = sbAlpha.getProgress() + 20;
        int w = Math.max(8, Math.round(src.getWidth() * scale));
        int h = Math.max(8, Math.round(src.getHeight() * scale));
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint();
        p.setAlpha(Math.round(255 * alphaPct / 100f));
        p.setAntiAlias(true);
        c.drawBitmap(src, null, new android.graphics.RectF(0, 0, w, h), p);
        ivPreview.setImageBitmap(out);
        updateLabels();
    }
}
