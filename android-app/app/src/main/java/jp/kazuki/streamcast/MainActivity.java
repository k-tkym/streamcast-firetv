package jp.kazuki.streamcast;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * StreamCast for Fire TV.
 *
 * Waits for a stream URL from the Chrome extension over the LAN
 * (see CastServer) and plays it fullscreen, video only.
 *
 * Remote:
 *   UP / DOWN    switch quality (when a quality map was provided)
 *   CENTER       pause / resume
 *   MENU / INFO  toggle info overlay
 *   BACK         stop playback -> waiting screen (again to exit)
 */
public class MainActivity extends Activity implements CastServer.Handler {

    private static final String TAG = "StreamCast";
    private static final int MAX_RETRIES = 5;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private CastServer server;
    private ExoPlayer player;
    private PlayerView playerView;
    private LinearLayout waitingView;
    private TextView waitingStatus;
    private TextView overlayView;

    // Current playback state
    private String currentTitle = "";
    private String currentQuality = "";
    private String currentUrl = "";
    private String currentType = "";
    private final LinkedHashMap<String, String> qualityUrls = new LinkedHashMap<>();
    private boolean playing = false;
    private int retryCount = 0;
    private boolean overlayVisible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        initPlayer();
        server = new CastServer(this);
        server.start();
        updateWaitingScreen();
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        if (player != null) player.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        playerView = new PlayerView(this);
        playerView.setUseController(false);
        playerView.setVisibility(View.GONE);
        root.addView(playerView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        waitingView = new LinearLayout(this);
        waitingView.setOrientation(LinearLayout.VERTICAL);
        waitingView.setGravity(Gravity.CENTER);
        waitingView.setPadding(64, 48, 64, 48);

        TextView appName = new TextView(this);
        appName.setText("StreamCast");
        appName.setTextColor(Color.WHITE);
        appName.setTextSize(44);
        appName.setGravity(Gravity.CENTER);
        waitingView.addView(appName);

        TextView ipView = new TextView(this);
        String ip = getLanIp();
        ipView.setText(ip == null ? "IPアドレスを取得できませんでした"
                : ip + ":" + CastServer.PORT);
        ipView.setTextColor(Color.rgb(0x8E, 0xC8, 0xFF));
        ipView.setTextSize(36);
        ipView.setGravity(Gravity.CENTER);
        ipView.setPadding(0, 24, 0, 24);
        waitingView.addView(ipView);

        TextView hint = new TextView(this);
        hint.setText("Chrome拡張に上のIPアドレスを入力して、\n再生したい配信を送信してください。\n（この画面を開いたままにしてください）");
        hint.setTextColor(Color.LTGRAY);
        hint.setTextSize(20);
        hint.setGravity(Gravity.CENTER);
        waitingView.addView(hint);

        waitingStatus = new TextView(this);
        waitingStatus.setTextColor(Color.GRAY);
        waitingStatus.setTextSize(16);
        waitingStatus.setGravity(Gravity.CENTER);
        waitingStatus.setPadding(0, 32, 0, 0);
        waitingView.addView(waitingStatus);

        root.addView(waitingView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        overlayView = new TextView(this);
        overlayView.setTextColor(Color.WHITE);
        overlayView.setTextSize(18);
        overlayView.setBackgroundColor(Color.argb(160, 0, 0, 0));
        overlayView.setPadding(24, 16, 24, 16);
        overlayView.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setMargins(32, 32, 0, 0);
        root.addView(overlayView, lp);

        setContentView(root);
    }

    private void updateWaitingScreen() {
        waitingStatus.setText(playing ? "再生中: " + currentTitle : "待機中…");
    }

    private void showOverlay(String text, boolean sticky) {
        overlayView.setText(text);
        overlayView.setVisibility(View.VISIBLE);
        overlayVisible = true;
        mainHandler.removeCallbacks(hideOverlay);
        if (!sticky) mainHandler.postDelayed(hideOverlay, 4000);
    }

    private final Runnable hideOverlay = () -> {
        overlayView.setVisibility(View.GONE);
        overlayVisible = false;
    };

    private String infoText() {
        StringBuilder sb = new StringBuilder();
        sb.append(currentTitle.isEmpty() ? "(タイトルなし)" : currentTitle);
        if (!currentQuality.isEmpty()) sb.append("\n画質: ").append(qualityLabel(currentQuality));
        if (!currentType.isEmpty()) sb.append("\n形式: ").append(currentType.toUpperCase(Locale.US));
        if (player != null && player.getVideoFormat() != null) {
            sb.append("\n解像度: ")
                    .append(player.getVideoFormat().width).append("x")
                    .append(player.getVideoFormat().height);
            if (player.getVideoFormat().bitrate > 0) {
                sb.append(" / ").append(player.getVideoFormat().bitrate / 1000).append(" kbps");
            }
        }
        if (!qualityUrls.isEmpty()) sb.append("\n▲▼ 画質切替　● 一時停止/再開　戻る 停止");
        return sb.toString();
    }

    private static String qualityLabel(String q) {
        switch (q) {
            case "abr": return "自動 (ABR)";
            case "1080": return "1080p";
            case "360": return "360p";
            case "144": return "144p";
            default: return q;
        }
    }

    // -------------------------------------------------------------- Player

    private void initPlayer() {
        // Live playlists here can have a very short window (~3s), so keep a
        // generous buffer and require a bit more before (re)starting.
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(15000, 50000, 2500, 5000)
                .build();
        player = new ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .build();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlayerError(PlaybackException error) {
                Log.w(TAG, "Playback error", error);
                if (playing && retryCount < MAX_RETRIES) {
                    retryCount++;
                    long delay = Math.min(15000, 2000L * retryCount);
                    showOverlay("再生エラー。再接続中… (" + retryCount + "/" + MAX_RETRIES + ")", false);
                    mainHandler.postDelayed(() -> {
                        if (playing && !currentUrl.isEmpty()) startPlayback(currentUrl, currentType);
                    }, delay);
                } else if (playing) {
                    showOverlay("再生できませんでした。\n配信が終了しているか、URLの有効期限が切れている可能性があります。\nChrome拡張からもう一度送信してください。", true);
                }
            }

            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) retryCount = 0;
            }
        });
    }

    private void startPlayback(String url, String type) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(url);
        String mime = mimeFor(type, url);
        if (mime != null) builder.setMimeType(mime);
        player.setMediaItem(builder.build());
        player.prepare();
        player.play();
    }

    private static String mimeFor(String type, String url) {
        String t = type == null ? "" : type.toLowerCase(Locale.US);
        if (t.isEmpty()) {
            String u = url.toLowerCase(Locale.US);
            int q = u.indexOf('?');
            if (q >= 0) u = u.substring(0, q);
            if (u.endsWith(".m3u8")) t = "hls";
            else if (u.endsWith(".mpd")) t = "dash";
            else if (u.endsWith(".mp4") || u.endsWith(".webm") || u.endsWith(".m4v")) t = "mp4";
        }
        switch (t) {
            case "hls": return MimeTypes.APPLICATION_M3U8;
            case "dash": return MimeTypes.APPLICATION_MPD;
            default: return null; // progressive: let ExoPlayer sniff
        }
    }

    private static String inferType(String url) {
        String u = url.toLowerCase(Locale.US);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".m3u8")) return "hls";
        if (u.endsWith(".mpd")) return "dash";
        return "mp4";
    }

    private void playOnUi(String title, LinkedHashMap<String, String> urls,
                          String quality, String singleUrl, String type) {
        currentTitle = title == null ? "" : title;
        qualityUrls.clear();
        if (urls != null) qualityUrls.putAll(urls);
        retryCount = 0;
        playing = true;

        if (!qualityUrls.isEmpty()) {
            String q = (quality != null && qualityUrls.containsKey(quality))
                    ? quality : qualityUrls.keySet().iterator().next();
            currentQuality = q;
            currentUrl = qualityUrls.get(q);
            currentType = inferType(currentUrl);
        } else {
            currentQuality = "";
            currentUrl = singleUrl;
            currentType = (type == null || type.isEmpty()) ? inferType(singleUrl) : type;
        }

        waitingView.setVisibility(View.GONE);
        playerView.setVisibility(View.VISIBLE);
        startPlayback(currentUrl, currentType);
        showOverlay(infoText(), false);
        updateWaitingScreen();
    }

    private void stopOnUi() {
        playing = false;
        currentTitle = "";
        currentQuality = "";
        currentUrl = "";
        currentType = "";
        qualityUrls.clear();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        playerView.setVisibility(View.GONE);
        waitingView.setVisibility(View.VISIBLE);
        hideOverlay.run();
        updateWaitingScreen();
    }

    private void switchQuality(int direction) {
        if (qualityUrls.size() < 2) {
            Toast.makeText(this, "画質切替はこの配信では使えません", Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> keys = new ArrayList<>(qualityUrls.keySet());
        int idx = keys.indexOf(currentQuality);
        int next = (idx + direction + keys.size()) % keys.size();
        currentQuality = keys.get(next);
        currentUrl = qualityUrls.get(currentQuality);
        currentType = inferType(currentUrl);
        retryCount = 0;
        startPlayback(currentUrl, currentType);
        showOverlay("画質: " + qualityLabel(currentQuality), false);
    }

    // -------------------------------------------------------- Remote keys

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (playing) { switchQuality(-1); return true; }
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (playing) { switchQuality(1); return true; }
                break;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (playing && player != null) {
                    if (player.isPlaying()) {
                        player.pause();
                        showOverlay("一時停止中", false);
                    } else {
                        player.play();
                        showOverlay("再生中", false);
                    }
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
                if (playing) {
                    if (overlayVisible) hideOverlay.run();
                    else showOverlay(infoText(), true);
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_BACK:
                if (playing) {
                    stopOnUi();
                    return true;
                }
                break;
        }
        return super.onKeyDown(keyCode, event);
    }

    // --------------------------------------------------------- HTTP handler

    @Override
    public String onPlayRequest(JSONObject body) throws Exception {
        final String title = body.optString("title", "");
        final String quality = body.optString("quality", "");
        final String type = body.optString("type", "");
        final String singleUrl = body.optString("url", "");
        final LinkedHashMap<String, String> urls = new LinkedHashMap<>();
        JSONObject urlsObj = body.optJSONObject("urls");
        if (urlsObj != null) {
            // Stable preferred order first, then anything else provided.
            for (String key : new String[]{"abr", "1080", "360", "144"}) {
                String v = urlsObj.optString(key, "");
                if (!v.isEmpty()) urls.put(key, v);
            }
            List<String> names = new ArrayList<>();
            java.util.Iterator<String> it = urlsObj.keys();
            while (it.hasNext()) names.add(it.next());
            Collections.sort(names);
            for (String key : names) {
                if (!urls.containsKey(key)) {
                    String v = urlsObj.optString(key, "");
                    if (!v.isEmpty()) urls.put(key, v);
                }
            }
        }
        if (urls.isEmpty() && singleUrl.isEmpty()) {
            return "{\"ok\":false,\"error\":\"url or urls required\"}";
        }
        mainHandler.post(() -> playOnUi(title, urls, quality, singleUrl, type));
        return "{\"ok\":true}";
    }

    @Override
    public String onStopRequest() {
        mainHandler.post(this::stopOnUi);
        return "{\"ok\":true}";
    }

    @Override
    public String onStatusRequest() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("playing", playing);
        o.put("title", currentTitle);
        o.put("quality", currentQuality);
        o.put("type", currentType);
        return o.toString();
    }

    // ---------------------------------------------------------------- Misc

    private String getLanIp() {
        try {
            List<NetworkInterface> ifaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallback = null;
            for (NetworkInterface iface : ifaces) {
                if (!iface.isUp() || iface.isLoopback()) continue;
                for (InetAddress addr : Collections.list(iface.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && (ip.startsWith("192.168.") || ip.startsWith("10.")
                                || ip.startsWith("172."))) {
                            return ip;
                        }
                        if (fallback == null) fallback = ip;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            Log.w(TAG, "IP lookup failed", e);
            return null;
        }
    }
}
