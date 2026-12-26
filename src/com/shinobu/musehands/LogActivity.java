package com.shinobu.musehands;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

/**
 * 実行ログを読むだけの画面。本人が、Museを通さずに「いつ何が行われたか」を見られるようにする。
 * 絞り込み・書き出し・消去は持たない。中身は GET /log と同じ記録。
 */
public class LogActivity extends Activity {
    private static final int PAGE = 100;
    private LinearLayout list;
    private Button more;
    private long oldestShown = 0L;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ExecLog.ensure(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        TextView title = new TextView(this);
        title.setText("記録（新しい順）\n"
                + "Museが行った操作と、スクリプトが動いた結果です。いま" + ExecLog.count() + "件あり、古いものから消えます。\n"
                + "打ち込んだ文字は文字数だけ、トークンは記録されません。");
        title.setTextSize(15);
        root.addView(title);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);
        more = new Button(this);
        more.setText("さらに古い記録を表示");
        more.setOnClickListener(v -> loadPage());
        root.addView(more);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        loadPage();
    }

    private void loadPage() {
        JSONArray page = ExecLog.recent(PAGE, oldestShown);
        if (page.length() == 0) {
            TextView end = new TextView(this);
            end.setText(oldestShown == 0L ? "\n（まだ記録はありません）" : "\n（これより古い記録はありません）");
            list.addView(end);
            more.setEnabled(false);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.JAPAN);
        StringBuilder sb = new StringBuilder();
        for (int i = page.length() - 1; i >= 0; i--) {
            JSONObject e = page.optJSONObject(i);
            if (e == null) continue;
            sb.append(fmt.format(new Date(e.optLong("time")))).append("  ").append(describe(e, fmt)).append('\n');
        }
        TextView t = new TextView(this);
        t.setTextSize(13);
        t.setTextIsSelectable(true);
        t.setText(sb.toString());
        list.addView(t);
        oldestShown = page.optJSONObject(0).optLong("time");
        if (page.length() < PAGE) more.setEnabled(false);
    }

    private static String describe(JSONObject e, SimpleDateFormat fmt) {
        String endpoint = e.optString("endpoint");
        JSONObject p = e.optJSONObject("params");
        StringBuilder sb = new StringBuilder();
        if ("script".equals(endpoint) && p != null) {
            sb.append("スクリプト「").append(p.optString("name")).append("」[UID ")
              .append(p.optString("uid")).append("]");
            if (!p.optString("trigger").isEmpty()) {
                sb.append("（きっかけ: ").append(p.optString("trigger")).append("）");
            }
        } else {
            sb.append(endpoint);
            if (p != null) {
                Iterator<String> keys = p.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    sb.append(' ').append(k).append('=').append(p.optString(k));
                }
            }
        }
        sb.append(" → ").append(e.optString("result"));
        int count = e.optInt("count", 1);
        if (count > 1) {
            sb.append(" ×").append(count).append("（")
              .append(fmt.format(new Date(e.optLong("firstTime")))).append(" から）");
        }
        return sb.toString();
    }
}
