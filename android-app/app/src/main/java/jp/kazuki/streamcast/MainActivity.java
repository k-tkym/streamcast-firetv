package jp.kazuki.streamcast;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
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

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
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
 * Remote (any key shows the bottom panel; it auto-hides after 4s):
 *   LEFT / RIGHT seek -/+10s (hold to accelerate: 30s, then 60s steps);
 *                on the settings row, move the button selection instead
 *   REWIND / FF  seek -/+10s (hold FF in live to return to the live edge)
 *   UP / DOWN    move between the seek row and the settings row
 *                (play/pause, quality, speed, LIVE buttons)
 *   CENTER       pause / resume; on the settings row, activate the
 *                selected button (quality and speed cycle on each press)
 *   MENU / INFO  open the panel focused on the settings row (quality)
 *   BACK         hide the panel if shown, else stop -> waiting (again to exit)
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
    private LinearLayout panelContainer;
    private TextView panelTitle;
    private TextView panelMessage;
    private TextView seekTimeLeft;
    private TextView seekTimeRight;
    private SeekBarView seekBarView;
    private final TextView[] panelButtons = new TextView[4];
    private boolean panelVisible = false;
    private boolean settingsRowFocused = false;
    private int selectedButton = BTN_PLAY;
    private String panelMessageText = "";
    private long panelMessageUntil = 0;

    private static final int BTN_PLAY = 0;
    private static final int BTN_QUALITY = 1;
    private static final int BTN_SPEED = 2;
    private static final int BTN_LIVE = 3;
    private static final float[] SPEEDS = {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f};
    private static final String[] SPEED_LABELS =
            {"0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "1.75x", "2.0x"};
    private int speedIndex = 2; // 1.0x
    private long seekDisplayOverrideMs = -1;
    private long seekDisplayOverrideUntil = 0;

    // Current playback state
    private String currentTitle = "";
    private String currentQuality = "";
    private String currentUrl = "";
    private String currentType = "";
    private final LinkedHashMap<String, String> qualityUrls = new LinkedHashMap<>();
    // Fixed video track for generic (single-URL) streams; "" means auto (ABR).
    // Key is "widthxheight@bitrate" so it survives track list rebuilds.
    private String fixedTrackKey = "";
    private String fixedTrackLabel = "";
    private String fixedTrackShortLabel = "";
    private boolean playing = false;
    private volatile boolean foreground = false;
    private int retryCount = 0;
    private boolean overlayVisible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        initPlayer();
        server = new CastServer(this);
        updateWaitingScreen();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        // Only accept cast requests while the app is in the foreground.
        if (server != null) server.start();
    }

    @Override
    protected void onStop() {
        // Going home / switching apps closes the unauthenticated LAN
        // server so nothing can send playback requests in the background,
        // and stops playback so audio does not keep playing unseen.
        // Returning to the app shows the waiting screen; a new cast
        // request is needed to play again.
        foreground = false;
        if (server != null) server.stop();
        if (playing) stopOnUi();
        super.onStop();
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

        panelContainer = new LinearLayout(this);
        panelContainer.setOrientation(LinearLayout.VERTICAL);
        panelContainer.setBackgroundColor(Color.argb(170, 0, 0, 0));
        panelContainer.setPadding(dp(24), dp(14), dp(24), dp(16));
        panelContainer.setVisibility(View.GONE);
        panelContainer.setFocusable(false);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        panelTitle = new TextView(this);
        panelTitle.setTextColor(Color.WHITE);
        panelTitle.setTextSize(20);
        panelTitle.setSingleLine(true);
        panelTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleRow.addView(panelTitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        panelMessage = new TextView(this);
        panelMessage.setTextColor(Color.rgb(0x8E, 0xC8, 0xFF));
        panelMessage.setTextSize(18);
        panelMessage.setGravity(Gravity.END);
        titleRow.addView(panelMessage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        panelContainer.addView(titleRow);

        LinearLayout seekTimeRow = new LinearLayout(this);
        seekTimeRow.setOrientation(LinearLayout.HORIZONTAL);
        seekTimeRow.setPadding(0, dp(6), 0, 0);
        seekTimeLeft = new TextView(this);
        seekTimeLeft.setTextColor(Color.WHITE);
        seekTimeLeft.setTextSize(18);
        seekTimeRight = new TextView(this);
        seekTimeRight.setTextColor(Color.LTGRAY);
        seekTimeRight.setTextSize(18);
        seekTimeRight.setGravity(Gravity.END);
        seekTimeRow.addView(seekTimeLeft, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        seekTimeRow.addView(seekTimeRight, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        panelContainer.addView(seekTimeRow);

        seekBarView = new SeekBarView(this);
        seekBarView.setFocusable(false);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24));
        barLp.topMargin = dp(4);
        panelContainer.addView(seekBarView, barLp);

        LinearLayout buttonRow = new LinearLayout(this);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setPadding(0, dp(10), 0, 0);
        for (int i = 0; i < panelButtons.length; i++) {
            TextView button = new TextView(this);
            button.setTextSize(18);
            button.setGravity(Gravity.CENTER);
            button.setSingleLine(true);
            button.setPadding(dp(16), dp(8), dp(16), dp(8));
            button.setFocusable(false);
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) btnLp.leftMargin = dp(12);
            buttonRow.addView(button, btnLp);
            panelButtons[i] = button;
        }
        panelContainer.addView(buttonRow);

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.BOTTOM;
        panelLp.setMargins(dp(24), 0, dp(24), dp(24));
        root.addView(panelContainer, panelLp);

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

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final Runnable updatePanel = new Runnable() {
        @Override
        public void run() {
            refreshPanel();
            if (panelVisible) {
                mainHandler.postDelayed(this, 250);
            }
        }
    };

    private final Runnable hidePanel = () -> {
        panelVisible = false;
        // Always reopen on the seek row: otherwise a MENU-opened panel
        // that auto-hid would turn later LEFT/RIGHT presses (including
        // held-key repeats) into button navigation instead of seeking.
        settingsRowFocused = false;
        panelContainer.setVisibility(View.GONE);
        mainHandler.removeCallbacks(updatePanel);
    };

    /** Show the bottom panel and (re)start its 4s auto-hide timer. */
    private void showPanel() {
        if (!playing || player == null) return;
        panelVisible = true;
        panelContainer.setVisibility(View.VISIBLE);
        mainHandler.removeCallbacks(hidePanel);
        mainHandler.postDelayed(hidePanel, 4000);
        mainHandler.removeCallbacks(updatePanel);
        mainHandler.post(updatePanel);
    }

    private void showPanelMessage(String text) {
        panelMessageText = text;
        panelMessageUntil = System.currentTimeMillis() + 4000;
        showPanel();
    }

    private void refreshPanel() {
        if (player == null) return;
        panelTitle.setText(currentTitle.isEmpty() ? "(タイトルなし)" : currentTitle);
        panelMessage.setText(System.currentTimeMillis() < panelMessageUntil
                ? panelMessageText : "");
        seekBarView.setRowFocused(!settingsRowFocused);
        seekTimeLeft.setTypeface(null,
                settingsRowFocused ? Typeface.NORMAL : Typeface.BOLD);

        boolean live = player.isCurrentMediaItemLive();
        Timeline.Window window = currentWindow();
        if (live && seekNotPossible(window)) {
            seekBarView.setVisibility(View.GONE);
            seekTimeLeft.setText("● LIVE");
            seekTimeLeft.setTextColor(Color.rgb(0xFF, 0x52, 0x52));
            seekTimeRight.setText("");
        } else {
            seekBarView.setVisibility(View.VISIBLE);
            seekTimeLeft.setTextColor(Color.WHITE);
            long duration = player.getDuration();
            long position = player.getCurrentPosition();
            // While a seek is settling, keep the thumb at the requested target
            // so repeated seeks show the destination immediately.
            if (seekDisplayOverrideMs >= 0
                    && System.currentTimeMillis() < seekDisplayOverrideUntil
                    && Math.abs(position - seekDisplayOverrideMs) > 2000) {
                position = seekDisplayOverrideMs;
            } else {
                seekDisplayOverrideMs = -1;
            }
            long buffered = Math.max(position, player.getBufferedPosition());
            seekBarView.setProgress(position, buffered, duration);
            if (live) {
                long lag = duration == C.TIME_UNSET ? 0 : Math.max(0, duration - position);
                seekTimeLeft.setText(lag < 5000 ? "● LIVE" : "● LIVE -" + formatTime(lag));
                seekTimeRight.setText(duration == C.TIME_UNSET ? "" : "LIVE");
            } else {
                seekTimeLeft.setText(formatTime(position));
                seekTimeRight.setText(duration == C.TIME_UNSET ? "" : formatTime(duration));
            }
        }
        refreshButtons(live);
    }

    /**
     * True only when the timeline is known to be VOD. While a live
     * manifest is still loading, isCurrentMediaItemLive() can be false
     * on the placeholder timeline, so "!live" alone must not enable
     * playback-speed changes (the speed would stick once live).
     */
    private boolean isConfirmedVod() {
        if (player == null) return false;
        Timeline.Window window = currentWindow();
        return window != null && !window.isLive() && !window.isDynamic
                && player.getDuration() != C.TIME_UNSET
                && player.getPlaybackState() != Player.STATE_IDLE;
    }

    private void refreshButtons(boolean live) {
        panelButtons[BTN_PLAY].setText(player.isPlaying() ? "⏸ 一時停止" : "▶ 再生");
        panelButtons[BTN_QUALITY].setText(qualityButtonText());
        panelButtons[BTN_SPEED].setText("速度 " + SPEED_LABELS[speedIndex]);
        panelButtons[BTN_LIVE].setText("● LIVE");
        boolean vod = isConfirmedVod();
        for (int i = 0; i < panelButtons.length; i++) {
            boolean enabled = i == BTN_PLAY || i == BTN_QUALITY
                    || (i == BTN_SPEED && vod) || (i == BTN_LIVE && live);
            boolean selected = settingsRowFocused && i == selectedButton;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(8));
            if (selected) {
                bg.setColor(enabled ? Color.WHITE : Color.rgb(0x9E, 0x9E, 0x9E));
                panelButtons[i].setTextColor(
                        enabled ? Color.BLACK : Color.rgb(0x42, 0x42, 0x42));
            } else {
                bg.setColor(Color.argb(enabled ? 70 : 30, 255, 255, 255));
                panelButtons[i].setTextColor(
                        enabled ? Color.WHITE : Color.rgb(0x75, 0x75, 0x75));
            }
            panelButtons[i].setBackground(bg);
        }
    }

    /** Short resolution label like "1080p" (no bitrate). */
    private static String shortLabel(Format format) {
        if (format == null) return "";
        if (format.height > 0) return format.height + "p";
        if (format.width > 0) return format.width + "x" + format.height;
        return "";
    }

    private String actualResolutionLabel() {
        return player == null ? "" : shortLabel(player.getVideoFormat());
    }

    /**
     * Quality button label: always shows the current resolution.
     * Auto (ABR) shows the actual resolution, a fixed quality is marked
     * 固定, and a single available quality is marked のみ.
     */
    private String qualityButtonText() {
        String actual = actualResolutionLabel();
        if (qualityUrls.size() >= 2) {
            // Plugin quality-map mode: URL switching between named qualities.
            // A one-entry map falls through to track cycling in
            // switchQuality(), so its label must be track-based too.
            if ("abr".equals(currentQuality)) {
                return "画質 " + (actual.isEmpty() ? "自動" : actual + "・自動");
            }
            return "画質 " + qualityLabel(currentQuality) + "・固定";
        }
        List<VideoTrack> tracks = videoTracks();
        if (tracks.isEmpty()) return "画質 取得中";
        if (tracks.size() == 1) return "画質 " + shortLabel(tracks.get(0).format) + "のみ";
        if (!fixedTrackKey.isEmpty()) return "画質 " + fixedTrackShortLabel + "・固定";
        return "画質 " + (actual.isEmpty() ? "自動" : actual + "・自動");
    }

    /** Non-focusable custom seek bar: track, buffered range, played range, thumb. */
    private static class SeekBarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long positionMs;
        private long bufferedMs;
        private long durationMs = C.TIME_UNSET;
        private boolean rowFocused = true;

        void setRowFocused(boolean focused) {
            if (rowFocused != focused) {
                rowFocused = focused;
                invalidate();
            }
        }

        SeekBarView(Context context) {
            super(context);
            setFocusable(false);
        }

        void setProgress(long position, long buffered, long duration) {
            positionMs = position;
            bufferedMs = buffered;
            durationMs = duration;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float cy = getHeight() / 2f;
            float trackH = Math.max(4f, getHeight() * 0.18f);
            float thumbR = getHeight() * (rowFocused ? 0.42f : 0.30f);
            float left = thumbR;
            float right = w - thumbR;
            float span = Math.max(1f, right - left);
            float posFrac = durationMs > 0
                    ? Math.min(1f, Math.max(0f, (float) positionMs / durationMs)) : 0f;
            float bufFrac = durationMs > 0
                    ? Math.min(1f, Math.max(posFrac, (float) bufferedMs / durationMs)) : 0f;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.argb(90, 255, 255, 255));
            canvas.drawRoundRect(left, cy - trackH / 2, right, cy + trackH / 2,
                    trackH / 2, trackH / 2, paint);
            paint.setColor(Color.argb(160, 255, 255, 255));
            if (bufFrac > 0) {
                canvas.drawRoundRect(left, cy - trackH / 2, left + span * bufFrac,
                        cy + trackH / 2, trackH / 2, trackH / 2, paint);
            }
            paint.setColor(Color.rgb(0x38, 0x96, 0xFF));
            if (posFrac > 0) {
                canvas.drawRoundRect(left, cy - trackH / 2, left + span * posFrac,
                        cy + trackH / 2, trackH / 2, trackH / 2, paint);
            }
            canvas.drawCircle(left + span * posFrac, cy, thumbR, paint);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(left + span * posFrac, cy, thumbR * 0.45f, paint);
        }
    }

    private static String qualityLabel(String q) {
        switch (q) {
            case "abr": return "自動";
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
        resetFixedTrack();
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

        // New playback always starts at normal speed, seek row focused.
        speedIndex = 2;
        if (player != null) player.setPlaybackSpeed(1.0f);
        settingsRowFocused = false;
        selectedButton = BTN_PLAY;
        panelMessageText = "";
        // Clear any sticky error overlay from the previous stream so it
        // does not linger over the new playback.
        mainHandler.removeCallbacks(hideOverlay);
        hideOverlay.run();
        waitingView.setVisibility(View.GONE);
        playerView.setVisibility(View.VISIBLE);
        startPlayback(currentUrl, currentType);
        showPanel();
        updateWaitingScreen();
    }

    private void stopOnUi() {
        playing = false;
        currentTitle = "";
        currentQuality = "";
        currentUrl = "";
        currentType = "";
        qualityUrls.clear();
        resetFixedTrack();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        playerView.setVisibility(View.GONE);
        waitingView.setVisibility(View.VISIBLE);
        hideOverlay.run();
        hidePanel.run();
        updateWaitingScreen();
    }

    private void switchQuality(int direction) {
        // A provided quality map (plugin mode) keeps the URL-switch behavior.
        if (qualityUrls.size() >= 2) {
            List<String> keys = new ArrayList<>(qualityUrls.keySet());
            int idx = keys.indexOf(currentQuality);
            int next = (idx + direction + keys.size()) % keys.size();
            currentQuality = keys.get(next);
            currentUrl = qualityUrls.get(currentQuality);
            currentType = inferType(currentUrl);
            resetFixedTrack();
            retryCount = 0;
            startPlayback(currentUrl, currentType);
            showPanel();
            return;
        }
        switchTrackQuality(direction);
    }

    // ---------------------------------------------------- Track quality
    // For generic single-URL streams (master playlist / mpd), cycle
    // auto (ABR) -> highest -> ... -> lowest -> auto by fixing the
    // video track via TrackSelectionParameters overrides.

    private static class VideoTrack {
        final Tracks.Group group;
        final int index;
        final Format format;
        final String key;
        final String label;

        VideoTrack(Tracks.Group group, int index, Format format) {
            this.group = group;
            this.index = index;
            this.format = format;
            this.key = format.width + "x" + format.height + "@" + format.bitrate;
            this.label = trackLabel(format);
        }
    }

    private static String trackLabel(Format format) {
        StringBuilder sb = new StringBuilder();
        if (format.height > 0) {
            sb.append(format.height).append("p");
        } else if (format.width > 0) {
            sb.append(format.width).append("x").append(format.height);
        }
        if (format.bitrate > 0) {
            if (sb.length() > 0) sb.append("・");
            sb.append(String.format(Locale.US, "%.1fMbps", format.bitrate / 1_000_000f));
        }
        return sb.length() > 0 ? sb.toString() : "不明";
    }

    /** Supported video tracks, highest quality first, duplicates removed. */
    private List<VideoTrack> videoTracks() {
        List<VideoTrack> result = new ArrayList<>();
        if (player == null) return result;
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                VideoTrack track = new VideoTrack(group, i, group.getTrackFormat(i));
                boolean duplicate = false;
                for (VideoTrack existing : result) {
                    if (existing.key.equals(track.key)) { duplicate = true; break; }
                }
                if (!duplicate) result.add(track);
            }
        }
        Collections.sort(result, (a, b) -> {
            int byHeight = Integer.compare(b.format.height, a.format.height);
            if (byHeight != 0) return byHeight;
            int byWidth = Integer.compare(b.format.width, a.format.width);
            if (byWidth != 0) return byWidth;
            return Integer.compare(b.format.bitrate, a.format.bitrate);
        });
        return result;
    }

    private void switchTrackQuality(int direction) {
        List<VideoTrack> tracks = videoTracks();
        // Nothing to cycle through; the button label already says so
        // (取得中 / 〜のみ), so pressing it is a silent no-op.
        if (tracks.size() <= 1) return;
        // Cycle positions: 0 = auto, 1..n = tracks highest..lowest.
        int current = 0;
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).key.equals(fixedTrackKey)) { current = i + 1; break; }
        }
        int cycle = tracks.size() + 1;
        int next = (current + direction + cycle) % cycle;
        if (next == 0) {
            resetFixedTrack();
        } else {
            VideoTrack track = tracks.get(next - 1);
            fixedTrackKey = track.key;
            fixedTrackLabel = track.label;
            fixedTrackShortLabel = shortLabel(track.format);
            player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters().buildUpon()
                            .setOverrideForType(new TrackSelectionOverride(
                                    track.group.getMediaTrackGroup(), track.index))
                            .build());
        }
        showPanel();
    }

    /** Clear any fixed video track, back to auto (ABR). */
    private void resetFixedTrack() {
        fixedTrackKey = "";
        fixedTrackLabel = "";
        fixedTrackShortLabel = "";
        if (player != null) {
            player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters().buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                            .build());
        }
    }

    private Timeline.Window currentWindow() {
        Timeline timeline = player.getCurrentTimeline();
        if (timeline.isEmpty()) return null;
        return timeline.getWindow(player.getCurrentMediaItemIndex(), new Timeline.Window());
    }

    /** True when the seekable window is too small to bother (typical live). */
    private boolean seekNotPossible(Timeline.Window window) {
        return window == null || !window.isSeekable
                || (window.getDurationMs() != C.TIME_UNSET && window.getDurationMs() < 30000);
    }

    /**
     * Seek by a step that grows while the key is held (repeatCount from
     * onKeyDown): first press 10s, held repeats 30s, longer holds 60s.
     * VOD shows position/total; DVR live shows lag behind the live edge.
     * Holding RIGHT long in live jumps back to the live edge.
     */
    private void seekBy(int direction, int repeatCount) {
        if (player == null) return;
        boolean live = player.isCurrentMediaItemLive();
        if (live && direction > 0 && repeatCount >= 12) {
            returnToLive();
            return;
        }
        Timeline.Window window = currentWindow();
        if (seekNotPossible(window)) {
            showPanelMessage("シークできません");
            return;
        }
        long stepSec = repeatCount == 0 ? 10 : (repeatCount < 5 ? 30 : 60);
        long duration = player.getDuration();
        long target = player.getCurrentPosition() + direction * stepSec * 1000L;
        if (target < 0) target = 0;
        if (duration != C.TIME_UNSET && target > duration) target = duration;
        player.seekTo(target);
        seekDisplayOverrideMs = target;
        seekDisplayOverrideUntil = System.currentTimeMillis() + 3000;
        showPanelMessage((direction < 0 ? "◀◀ " : "▶▶ ") + stepSec + "秒");
    }

    private void returnToLive() {
        if (player == null) return;
        if (!player.isCurrentMediaItemLive()) {
            seekBy(1, 0);
            return;
        }
        player.seekToDefaultPosition();
        player.play();
        seekDisplayOverrideMs = -1;
        showPanelMessage("LIVEに戻りました");
    }

    private static String formatTime(long ms) {
        long totalSec = Math.max(0, ms / 1000);
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%d:%02d", m, s);
    }

    // -------------------------------------------------------- Remote keys

    private void togglePlayPause() {
        if (player == null) return;
        if (player.isPlaying()) {
            player.pause();
        } else {
            player.play();
        }
        showPanel();
    }

    private void activateSelectedButton() {
        switch (selectedButton) {
            case BTN_PLAY:
                togglePlayPause();
                break;
            case BTN_QUALITY:
                // Cycle: auto -> highest -> ... -> lowest -> auto
                // (quality-map mode cycles its named qualities in order).
                switchQuality(1);
                showPanel();
                break;
            case BTN_SPEED:
                // Confirmed VOD only; greyed out and inert during live
                // and while the timeline is still a placeholder.
                if (isConfirmedVod()) {
                    speedIndex = (speedIndex + 1) % SPEEDS.length;
                    player.setPlaybackSpeed(SPEEDS[speedIndex]);
                }
                showPanel();
                break;
            case BTN_LIVE:
                if (player.isCurrentMediaItemLive()) {
                    returnToLive();
                } else {
                    showPanel();
                }
                break;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!playing || player == null) return super.onKeyDown(keyCode, event);
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (panelVisible && settingsRowFocused) {
                    selectedButton = (selectedButton + panelButtons.length - 1)
                            % panelButtons.length;
                    showPanel();
                } else {
                    seekBy(-1, event.getRepeatCount());
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (panelVisible && settingsRowFocused) {
                    selectedButton = (selectedButton + 1) % panelButtons.length;
                    showPanel();
                } else {
                    seekBy(1, event.getRepeatCount());
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seekBy(-1, event.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                // Single press seeks +10s; holding in live returns to
                // the live edge (handled inside seekBy).
                seekBy(1, event.getRepeatCount());
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                settingsRowFocused = false;
                showPanel();
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                settingsRowFocused = true;
                showPanel();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                if (event.getRepeatCount() == 0) {
                    if (panelVisible && settingsRowFocused) {
                        activateSelectedButton();
                    } else {
                        togglePlayPause();
                    }
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                if (event.getRepeatCount() == 0) togglePlayPause();
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
                // Like subtitle settings on other players: straight to
                // the settings row, quality button selected.
                settingsRowFocused = true;
                selectedButton = BTN_QUALITY;
                showPanel();
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (panelVisible || overlayVisible) {
                    hideOverlay.run();
                    hidePanel.run();
                } else {
                    stopOnUi();
                }
                return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // --------------------------------------------------------- HTTP handler

    @Override
    public String onPlayRequest(JSONObject body, int session) throws Exception {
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
        mainHandler.post(() -> {
            // Drop requests from a stopped server session (e.g. accepted
            // before going home but processed afterwards) and never start
            // playback while in the background.
            if (foreground && server != null && server.isCurrentSession(session)) {
                playOnUi(title, urls, quality, singleUrl, type);
            }
        });
        return "{\"ok\":true}";
    }

    @Override
    public String onStopRequest(int session) {
        mainHandler.post(() -> {
            if (server != null && server.isCurrentSession(session)) stopOnUi();
        });
        return "{\"ok\":true}";
    }

    @Override
    public String onStatusRequest() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("playing", playing);
        o.put("title", currentTitle);
        o.put("quality", !currentQuality.isEmpty() ? currentQuality
                : (!fixedTrackLabel.isEmpty() ? fixedTrackLabel : "auto"));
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
