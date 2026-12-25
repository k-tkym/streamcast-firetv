package jp.kazuki.streamcast;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
 * Remote:
 *   LEFT / RIGHT seek -/+10s (hold to accelerate: 30s, then 60s steps)
 *   UP / DOWN    switch quality (quality-map URL switch when a map was
 *                provided, otherwise fixed-track / auto cycle)
 *   CENTER       pause / resume
 *   MENU / INFO  toggle info overlay + seek bar (auto-hides after 4s)
 *   BACK         hide overlay/seek bar if shown, else stop -> waiting (again to exit)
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
    private LinearLayout seekBarContainer;
    private TextView seekTimeLeft;
    private TextView seekTimeRight;
    private SeekBarView seekBarView;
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

        seekBarContainer = new LinearLayout(this);
        seekBarContainer.setOrientation(LinearLayout.VERTICAL);
        seekBarContainer.setBackgroundColor(Color.argb(160, 0, 0, 0));
        seekBarContainer.setPadding(48, 20, 48, 24);
        seekBarContainer.setVisibility(View.GONE);
        seekBarContainer.setFocusable(false);

        LinearLayout seekTimeRow = new LinearLayout(this);
        seekTimeRow.setOrientation(LinearLayout.HORIZONTAL);
        seekTimeLeft = new TextView(this);
        seekTimeLeft.setTextColor(Color.WHITE);
        seekTimeLeft.setTextSize(20);
        seekTimeRight = new TextView(this);
        seekTimeRight.setTextColor(Color.LTGRAY);
        seekTimeRight.setTextSize(20);
        seekTimeRight.setGravity(Gravity.END);
        seekTimeRow.addView(seekTimeLeft, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        seekTimeRow.addView(seekTimeRight, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        seekBarContainer.addView(seekTimeRow);

        seekBarView = new SeekBarView(this);
        seekBarView.setFocusable(false);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(28));
        barLp.topMargin = dp(8);
        seekBarContainer.addView(seekBarView, barLp);

        FrameLayout.LayoutParams seekLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        seekLp.gravity = Gravity.BOTTOM;
        seekLp.setMargins(48, 0, 48, 48);
        root.addView(seekBarContainer, seekLp);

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

    private final Runnable updateSeekBar = new Runnable() {
        @Override
        public void run() {
            refreshSeekBar();
            if (seekBarContainer.getVisibility() == View.VISIBLE) {
                mainHandler.postDelayed(this, 250);
            }
        }
    };

    private final Runnable hideSeekBar = () -> {
        seekBarContainer.setVisibility(View.GONE);
        mainHandler.removeCallbacks(updateSeekBar);
    };

    /** Show the bottom seek bar (or a plain LIVE label when not seekable). */
    private void showSeekBar() {
        if (!playing || player == null) return;
        seekBarContainer.setVisibility(View.VISIBLE);
        mainHandler.removeCallbacks(hideSeekBar);
        mainHandler.postDelayed(hideSeekBar, 4000);
        mainHandler.removeCallbacks(updateSeekBar);
        mainHandler.post(updateSeekBar);
    }

    private void refreshSeekBar() {
        if (player == null) return;
        boolean live = player.isCurrentMediaItemLive();
        Timeline.Window window = currentWindow();
        if (live && seekNotPossible(window)) {
            seekBarView.setVisibility(View.GONE);
            seekTimeLeft.setText("● LIVE");
            seekTimeLeft.setTextColor(Color.rgb(0xFF, 0x52, 0x52));
            seekTimeRight.setText("");
            return;
        }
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

    /** Non-focusable custom seek bar: track, buffered range, played range, thumb. */
    private static class SeekBarView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long positionMs;
        private long bufferedMs;
        private long durationMs = C.TIME_UNSET;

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
            float thumbR = getHeight() * 0.38f;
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

    private String infoText() {
        StringBuilder sb = new StringBuilder();
        sb.append(currentTitle.isEmpty() ? "(タイトルなし)" : currentTitle);
        if (!currentQuality.isEmpty()) {
            sb.append("\n画質: ").append(qualityLabel(currentQuality));
        } else if (!fixedTrackLabel.isEmpty()) {
            sb.append("\n画質: ").append(fixedTrackLabel).append("（固定）");
        } else {
            sb.append("\n画質: 自動");
        }
        if (!currentType.isEmpty()) sb.append("\n形式: ").append(currentType.toUpperCase(Locale.US));
        if (player != null && player.getVideoFormat() != null) {
            sb.append("\n解像度: ")
                    .append(player.getVideoFormat().width).append("x")
                    .append(player.getVideoFormat().height);
            if (player.getVideoFormat().bitrate > 0) {
                sb.append(" / ").append(player.getVideoFormat().bitrate / 1000).append(" kbps");
            }
        }
        sb.append("\n◀▶ シーク（長押しで加速）　早送りキー/▶長押し LIVEに戻る");
        sb.append("\n▲▼ 画質切替");
        sb.append("　● 一時停止/再開　戻る 表示を消す/停止");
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
        resetFixedTrack();
        if (player != null) {
            player.stop();
            player.clearMediaItems();
        }
        playerView.setVisibility(View.GONE);
        waitingView.setVisibility(View.VISIBLE);
        hideOverlay.run();
        hideSeekBar.run();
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
            showOverlay("画質: " + qualityLabel(currentQuality), false);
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
        if (tracks.isEmpty()) {
            showOverlay("画質情報を取得中です", false);
            return;
        }
        if (tracks.size() == 1) {
            showOverlay("画質は1種類だけです（" + tracks.get(0).label + "）", false);
            return;
        }
        // Cycle positions: 0 = auto, 1..n = tracks highest..lowest.
        int current = 0;
        for (int i = 0; i < tracks.size(); i++) {
            if (tracks.get(i).key.equals(fixedTrackKey)) { current = i + 1; break; }
        }
        int cycle = tracks.size() + 1;
        int next = (current + direction + cycle) % cycle;
        if (next == 0) {
            resetFixedTrack();
            showOverlay("画質: 自動", false);
        } else {
            VideoTrack track = tracks.get(next - 1);
            fixedTrackKey = track.key;
            fixedTrackLabel = track.label;
            player.setTrackSelectionParameters(
                    player.getTrackSelectionParameters().buildUpon()
                            .setOverrideForType(new TrackSelectionOverride(
                                    track.group.getMediaTrackGroup(), track.index))
                            .build());
            showOverlay("画質: " + track.label + "（固定）", false);
        }
    }

    /** Clear any fixed video track, back to auto (ABR). */
    private void resetFixedTrack() {
        fixedTrackKey = "";
        fixedTrackLabel = "";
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
            showOverlay("この配信はシークできません", false);
            showSeekBar();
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
        showSeekBar();
        String arrow = direction < 0 ? "◀◀" : "▶▶";
        String pos;
        if (live) {
            long lag = duration == C.TIME_UNSET ? 0 : Math.max(0, duration - target);
            pos = lag < 5000 ? "LIVE" : "LIVE -" + formatTime(lag);
        } else {
            pos = formatTime(target);
            if (duration != C.TIME_UNSET) pos += " / " + formatTime(duration);
        }
        showOverlay(pos + "　" + arrow + stepSec + "秒", false);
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
        showOverlay("LIVEに戻りました", false);
        showSeekBar();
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

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (playing) { seekBy(-1, event.getRepeatCount()); return true; }
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (playing) { seekBy(1, event.getRepeatCount()); return true; }
                break;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (playing) { returnToLive(); return true; }
                break;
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
                    showSeekBar();
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
                if (playing) {
                    if (overlayVisible) {
                        hideOverlay.run();
                        hideSeekBar.run();
                    } else {
                        showOverlay(infoText(), true);
                        showSeekBar();
                    }
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_BACK:
                if (playing) {
                    if (overlayVisible
                            || seekBarContainer.getVisibility() == View.VISIBLE) {
                        hideOverlay.run();
                        hideSeekBar.run();
                    } else {
                        stopOnUi();
                    }
                    return true;
                }
                break;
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
