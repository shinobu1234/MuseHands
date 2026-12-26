package com.shinobu.musehands;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.net.Uri;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private Button updateButton;
    private TextView status;
    private Switch relaySwitch;
    private EditText relayUrl;
    private EditText deviceNameField;

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleSetupIntent(intent);
    }

    private void handleSetupIntent(Intent intent) {
        if (intent == null || intent.getData() == null) return;
        Uri data = intent.getData();
        if (!"musehands".equals(data.getScheme()) || !"setup".equals(data.getHost())) return;
        String relay = data.getQueryParameter("relay");
        String name = data.getQueryParameter("name");
        if (relay == null || relay.isEmpty()) return;
        if (!relay.contains("/relay/poll")) {
            Toast.makeText(this, "中継URLの形式が違います（/relay/poll が必要）",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String host = relay;
        String scheme = "";
        try {
            Uri u = Uri.parse(relay);
            host = u.getHost();
            scheme = u.getScheme() == null ? "" : u.getScheme();
        } catch (Exception ignored) {}
        String msg = "中継サーバー: " + scheme + "://" + host + "\n"
                + (name != null && !name.isEmpty() ? "端末名: " + name + "\n" : "")
                + "\nこの設定を保存して中継ポーリングを有効にしますか？";
        new AlertDialog.Builder(this)
                .setTitle("MuseHands セットアップ")
                .setMessage(msg)
                .setPositiveButton("保存する", (d, w) -> {
                    KeepAlive.prefs(this).edit()
                            .putBoolean(KeepAlive.KEY_RELAY_ENABLED, true)
                            .putString(KeepAlive.KEY_RELAY_URL, relay.trim())
                            .apply();
                    if (name != null && !name.trim().isEmpty()) {
                        getSharedPreferences("abridge", MODE_PRIVATE).edit()
                                .putString("device_name", name.trim()).apply();
                    }
                    RelayPoller.refresh(this);
                    if (relayUrl != null) relayUrl.setText(relay.trim());
                    if (relaySwitch != null) relaySwitch.setChecked(true);
                    if (deviceNameField != null && name != null && !name.trim().isEmpty()) {
                        deviceNameField.setText(name.trim());
                    }
                    Toast.makeText(this, "セットアップを保存しました", Toast.LENGTH_SHORT).show();
                    refreshStatus();
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        KeepAlive.startAll(this);
        ScriptEngine.init(this, null);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);

        status = new TextView(this);
        status.setTextSize(16);
        root.addView(status);

        EditText deviceName = new EditText(this);
        deviceNameField = deviceName;
        deviceName.setHint("この端末の名前（例: メイン機、車載機）");
        deviceName.setText(BridgeService.deviceName(this));
        root.addView(deviceName);
        Button saveDevice = new Button(this);
        saveDevice.setText("端末名を保存");
        saveDevice.setOnClickListener(v -> {
            getSharedPreferences("abridge", MODE_PRIVATE).edit()
                    .putString("device_name", deviceName.getText().toString().trim()).apply();
            Toast.makeText(this, "端末名を保存しました", Toast.LENGTH_SHORT).show();
            refreshStatus();
        });
        root.addView(saveDevice);

        Button testPing = new Button(this);
        testPing.setText("Museへテスト通知を送る");
        testPing.setOnClickListener(v -> {
            try {
                SharedPreferences prefs = getSharedPreferences("abridge", MODE_PRIVATE);
                int count = prefs.getInt("test_ping_count", 0) + 1;
                prefs.edit().putInt("test_ping_count", count).apply();
                JSONObject data = new JSONObject();
                data.put("source", "main_activity_button");
                data.put("message", "MuseHands test ping");
                data.put("count", count);
                data.put("pressedAt", System.currentTimeMillis());
                long eventId = EventQueue.post("test_ping", data);
                Toast.makeText(this,
                        "テスト通知をイベントキューへ入れました（ID " + eventId + "）",
                        Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "テスト通知に失敗しました", Toast.LENGTH_LONG).show();
            }
        });
        root.addView(testPing);

        Button copyToken = new Button(this);
        copyToken.setText("トークンをコピー");
        copyToken.setOnClickListener(v -> copyText(BridgeService.token(this), "トークンをコピーしました"));
        root.addView(copyToken);

        Button copySetup = new Button(this);
        copySetup.setText("接続情報をコピー（Museへ貼る用）");
        copySetup.setOnClickListener(v -> copyText(
                "{\"app\":\"MuseHands\",\"port\":" + BridgeService.PORT
                + ",\"token\":\"" + BridgeService.token(this) + "\"}",
                "接続情報をコピーしました。自分のMuseにだけ貼ってください"));
        root.addView(copySetup);

        TextView restricted = new TextView(this);
        restricted.setText("\n「制限付き設定」で有効にできない場合:\n"
                + "1. 下の「アプリ詳細を開く」を押す\n"
                + "2. 右上の ⋮ から「制限付き設定を許可」\n"
                + "3. 戻ってユーザー補助と通知アクセスを有効にする\n"
                + "「制限付き設定を許可」が見当たらないときは、先に一度ユーザー補助を有効にしようとして、断られてから開いてください。");
        restricted.setTextSize(15);
        root.addView(restricted);

        Button bDetails = new Button(this);
        bDetails.setText("アプリ詳細を開く（制限付き設定の許可用）");
        bDetails.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        });
        root.addView(bDetails);

        Button b1 = new Button(this);
        b1.setText("ユーザー補助設定を開く");
        b1.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(b1);

        Button bInstall = new Button(this);
        bInstall.setText("自己更新のインストール許可設定を開く");
        bInstall.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        });
        root.addView(bInstall);

        Button b2 = new Button(this);
        b2.setText("通知アクセス設定を開く");
        b2.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        root.addView(b2);

        TextView relayTitle = new TextView(this);
        relayTitle.setText("\n外向き常時接続（中継ロングポーリング）\n"
                + "既定OFF。Tailscaleなしで中継サーバー経由でMuseと繋がります。");
        relayTitle.setTextSize(15);
        root.addView(relayTitle);

        SharedPreferences p = KeepAlive.prefs(this);
        relaySwitch = new Switch(this);
        relaySwitch.setText("中継ポーリングを有効にする");
        relaySwitch.setChecked(p.getBoolean(KeepAlive.KEY_RELAY_ENABLED, false));
        root.addView(relaySwitch);

        relayUrl = new EditText(this);
        relayUrl.setHint("中継URL（例: https://.../relay/poll?key=...）");
        relayUrl.setSingleLine(true);
        relayUrl.setText(p.getString(KeepAlive.KEY_RELAY_URL, ""));
        root.addView(relayUrl);

        Button save = new Button(this);
        save.setText("中継設定を保存");
        save.setOnClickListener(v -> {
            String typed = relayUrl.getText().toString().trim();
            if (!typed.isEmpty() && !typed.contains("/relay/poll")) {
                Toast.makeText(this, "中継URLの形式が違います（/relay/poll が必要）。保存していません",
                        Toast.LENGTH_LONG).show();
                return;
            }
            KeepAlive.prefs(this).edit()
                    .putBoolean(KeepAlive.KEY_RELAY_ENABLED, relaySwitch.isChecked())
                    .putString(KeepAlive.KEY_RELAY_URL, relayUrl.getText().toString().trim())
                    .apply();
            RelayPoller.refresh(this);
            Toast.makeText(this, "保存しました", Toast.LENGTH_SHORT).show();
            refreshStatus();
        });
        root.addView(save);

        Button openScripts = new Button(this);
        openScripts.setText("登録スクリプト一覧を開く");
        openScripts.setOnClickListener(v ->
                startActivity(new Intent(this, ScriptListActivity.class)));
        root.addView(openScripts);
        Button openWaivers = new Button(this);
        openWaivers.setText("確認なしでやってもいいことリストを開く");
        openWaivers.setOnClickListener(v ->
                startActivity(new Intent(this, WaiverActivity.class)));
        root.addView(openWaivers);
        updateButton = new Button(this);
        updateButton.setOnClickListener(v -> openDownloadedApk());
        root.addView(updateButton);
        Button openLog = new Button(this);
        openLog.setText("記録を見る");
        openLog.setOnClickListener(v ->
                startActivity(new Intent(this, LogActivity.class)));
        root.addView(openLog);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        handleSetupIntent(getIntent());
        refreshStatus();
    }

    @Override protected void onResume() {
        super.onResume();
        BridgeService.ensureServer();
        ScriptEngine.init(this, null);
        refreshStatus();
        refreshUpdateButton();
    }


    /** 更新ボタンの表示: 今の版と、届いている新しい版。 */
    private void refreshUpdateButton() {
        if (updateButton == null) return;
        String current = "";
        try {
            current = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception ignored) {}
        SelfUpdate.Candidate next = SelfUpdate.newestDownloaded(this);
        updateButton.setText(next == null
                ? "更新ボタン（今 v" + current + "、新しい版は届いていません）"
                : "更新ボタン（今 v" + current + " → v" + next.versionName + "）");
    }

    /** 届いている新しい版をインストーラーで開く。 */
    private void openDownloadedApk() {
        try {
            SelfUpdate.Candidate next = SelfUpdate.newestDownloaded(this);
            refreshUpdateButton();
            if (next == null) {
                Toast.makeText(this, "新しい版は届いていません",
                        Toast.LENGTH_LONG).show();
                return;
            }
            JSONObject o = SelfUpdate.install(
                    this, FileStore.DEST_CACHE, next.file.getName(), false);
            if (!o.optBoolean("ok", false)) {
                Toast.makeText(this, "開けませんでした: " + o.optString("error"),
                        Toast.LENGTH_LONG).show();
            }
        } catch (Exception e) {
            Toast.makeText(this, "開けませんでした: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private void copyText(String text, String message) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("MuseHands", text));
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    /** 中継がつながっているか、最後に何で失敗したかを一言で。 */
    private String relayDetail(boolean on) {
        if (!on) return "";
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.JAPAN);
        String ok = RelayPoller.lastOkAt > 0 ? f.format(new Date(RelayPoller.lastOkAt)) : "まだなし";
        String err = RelayPoller.lastErrorAt > RelayPoller.lastOkAt
                ? "\n  いまのエラー: " + RelayPoller.lastError
                        + "（" + f.format(new Date(RelayPoller.lastErrorAt)) + "）"
                : "";
        return "（最後に通じた時刻: " + ok + "）" + err;
    }

    private void refreshStatus() {
        if (status == null) return;
        long last = KeepAlive.lastSelfCheck(this);
        String lastText = last > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.JAPAN).format(new Date(last))
                : "未実施";
        boolean relay = KeepAlive.prefs(this).getBoolean(KeepAlive.KEY_RELAY_ENABLED, false);
        String ver; try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { ver = "?"; }
        status.setText("MuseHands " + ver + "（" + BridgeService.deviceName(this) + "）\n\n"
            + "ユーザー補助サービス: " + (BridgeService.instance != null ? "有効" : "無効") + "\n"
            + "通知リスナー: " + (NotifService.instance != null ? "有効" : "無効") + "\n"
            + "常駐サービス(FGS): " + (KeepAliveService.running ? "動作中" : "停止中") + "\n"
            + "HTTPサーバー: " + (BridgeService.isServerRunning() ? "動作中" : "停止中") + "\n"
            + "最終自己点検: " + lastText + "\n"
            + "中継ポーリング: " + (relay ? "ON" : "OFF") + relayDetail(relay) + "\n"
            + "自己更新インストール許可: " + (Build.VERSION.SDK_INT < 26
                    || getPackageManager().canRequestPackageInstalls() ? "許可" : "未許可") + "\n"
            + "ポート: " + BridgeService.PORT + "\n"
            + "トークン: " + BridgeService.token(this) + "\n\n"
            + "直結は Tailscale (100.64.0.0/10) と localhost からのみ受け付けます。中継は、上のURLへこの端末からつなぎます。");
    }
}
