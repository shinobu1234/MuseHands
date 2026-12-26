package com.shinobu.musehands;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 登録スクリプト一覧（別画面）。 */
public class ScriptListActivity extends Activity {
    private LinearLayout scriptList;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScriptEngine.init(this, null);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        TextView title = new TextView(this);
        title.setText("登録スクリプト（タップで中身を表示）");
        title.setTextSize(17);
        root.addView(title);
        scriptList = new LinearLayout(this);
        scriptList.setOrientation(LinearLayout.VERTICAL);
        root.addView(scriptList);
        Button reload = new Button(this);
        reload.setText("スクリプト一覧を再読み込み");
        reload.setOnClickListener(v -> refreshScripts());
        root.addView(reload);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        refreshScripts();
    }

    private void refreshScripts() {
        if (scriptList == null) return;
        scriptList.removeAllViews();
        JSONArray scripts = ScriptEngine.list();
        if (scripts.length() == 0) {
            TextView empty = new TextView(this);
            empty.setText("（まだスクリプトはありません）");
            scriptList.addView(empty);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN);
        for (int i = 0; i < scripts.length(); i++) {
            JSONObject sc = scripts.optJSONObject(i);
            if (sc == null) continue;
            int uid = sc.optInt("uid");
            boolean enabled = sc.optBoolean("enabled", true);
            String desc = sc.optString("description");
            if (desc.isEmpty()) desc = "（説明なし：何をするものか不明）";
            long updated = sc.optLong("updatedAt", 0);

            Button header = new Button(this);
            String title = sc.optString("title");
            if (title.isEmpty()) title = sc.optString("name");
            header.setText((enabled ? "● " : "○ ") + title + " (" + sc.optString("name") + ")"
                    + "  [UID " + uid + "] "
                    + ("trigger".equals(sc.optString("kind")) ? "トリガー" : "タスク")
                    + "\n" + sc.optString("summary") + "\n" + desc
                    + (updated > 0 ? "\n更新: " + fmt.format(new Date(updated)) : ""));
            header.setAllCaps(false);
            scriptList.addView(header);

            TextView detail = new TextView(this);
            detail.setTypeface(android.graphics.Typeface.MONOSPACE);
            detail.setTextSize(13);
            String[] lines = sc.optString("text").split("\\r?\\n");
            StringBuilder sb = new StringBuilder();
            for (int n = 0; n < lines.length; n++) {
                sb.append(String.format(Locale.JAPAN, "%3d: %s\n", n + 1, lines[n]));
            }
            detail.setText(sb.toString());
            detail.setVisibility(android.view.View.GONE);
            scriptList.addView(detail);
            header.setOnClickListener(v -> detail.setVisibility(
                    detail.getVisibility() == android.view.View.VISIBLE
                            ? android.view.View.GONE : android.view.View.VISIBLE));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button toggle = new Button(this);
            toggle.setText(enabled ? "無効化" : "有効化");
            toggle.setOnClickListener(v -> {
                try { ScriptEngine.setEnabled(uid, !enabled, "owner_ui"); } catch (Exception ignored) {}
                refreshScripts();
            });
            row.addView(toggle);
            Button stop = new Button(this);
            stop.setText("実行中なら停止");
            stop.setOnClickListener(v -> {
                boolean was = ScriptEngine.stop(uid);
                Toast.makeText(this, was ? "停止を指示しました" : "実行中ではありません",
                        Toast.LENGTH_SHORT).show();
            });
            row.addView(stop);
            Button del = new Button(this);
            del.setText("削除");
            del.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                    .setTitle("スクリプトを削除しますか？")
                    .setMessage(sc.optString("name") + " [UID " + uid + "]\n" + sc.optString("description"))
                    .setPositiveButton("削除", (d, w) -> {
                        try { ScriptEngine.delete(uid); } catch (Exception ignored) {}
                        refreshScripts();
                    })
                    .setNegativeButton("やめる", null)
                    .show());
            row.addView(del);
            scriptList.addView(row);
        }
    }

}
