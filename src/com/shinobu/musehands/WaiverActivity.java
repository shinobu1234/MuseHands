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

/** 確認なしでやってよいことリスト。取り消すとMuseへ通知が飛ぶ。 */
public class WaiverActivity extends Activity {
    private LinearLayout list;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        TextView title = new TextView(this);
        title.setText("確認なしでやってもいいこと\n"
                + "Museに「次から確認しなくていい」と言ったことが並びます。\n"
                + "取り消すと、その旨がMuseへ通知されます。");
        title.setTextSize(16);
        root.addView(title);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        refresh();
    }

    private void refresh() {
        list.removeAllViews();
        JSONArray a = Waivers.list(this);
        if (a.length() == 0) {
            TextView empty = new TextView(this);
            empty.setText("\n（まだありません）");
            list.addView(empty);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.JAPAN);
        for (int i = 0; i < a.length(); i++) {
            JSONObject w = a.optJSONObject(i);
            if (w == null) continue;
            String scope = w.optString("scope");
            TextView t = new TextView(this);
            long at = w.optLong("grantedAt", 0);
            t.setText("\n● " + scope
                    + (w.optString("note").isEmpty() ? "" : "\n" + w.optString("note"))
                    + (at > 0 ? "\n許可: " + fmt.format(new Date(at)) : ""));
            t.setTextSize(15);
            list.addView(t);
            Button revoke = new Button(this);
            revoke.setText("取り消す");
            revoke.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                    .setTitle("この許可を取り消しますか？")
                    .setMessage(scope + "\n次からはMuseが確認してから行うようになります。")
                    .setPositiveButton("取り消す", (d, which) -> {
                        Waivers.revoke(this, scope, "owner_ui");
                        Toast.makeText(this, "取り消しました。Museには次の受信で伝わります", Toast.LENGTH_LONG).show();
                        refresh();
                    })
                    .setNegativeButton("やめる", null)
                    .show());
            list.addView(revoke);
        }
    }
}
