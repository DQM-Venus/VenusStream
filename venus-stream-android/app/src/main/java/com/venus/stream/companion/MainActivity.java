package com.venus.stream.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Rational;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int FOREGROUND = Color.rgb(241, 244, 236);
    private static final int MUTED = Color.rgb(184, 193, 180);
    private static final int GROUND = Color.rgb(16, 18, 16);
    private static final int SURFACE = Color.rgb(25, 29, 23);
    private static final int SIGNAL = Color.rgb(208, 233, 165);
    private static Program lastProgram;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService network = Executors.newSingleThreadExecutor();

    private LinearLayout root;
    private LinearLayout sessionControls;
    private LinearLayout loginPanel;
    private TextView heading;
    private TextView details;
    private TextView caption;
    private FrameLayout captionPanel;
    private TextView feedback;
    private TextView time;
    private EditText username;
    private EditText password;
    private Button login;
    private Button play;
    private Button pip;
    private SeekBar seek;
    private Spinner tracks;
    private ListenableFuture<MediaController> connection;
    private MediaController controller;
    private ServerConnection.Handoff handoff;
    private Program program;
    private String selectedCaption;
    private List<Cue> cues = Collections.emptyList();
    private int requestVersion;
    private int captionVersion;
    private boolean scrubbing;
    private boolean openPipWhenReady;
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            renderPlayback();
            main.postDelayed(this, 150);
        }
    };
    private final Player.Listener listener = new Player.Listener() {
        @Override
        public void onIsPlayingChanged(boolean playing) {
            renderPlayback();
            if (playing && openPipWhenReady) {
                openPipWhenReady = false;
                enterSubtitlePip();
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            openPipWhenReady = false;
            feedback.setText("无法播放音频。请检查网络或重新从网页打开。");
        }

        @Override
        public void onPlaybackStateChanged(int state) {
            renderPlayback();
        }
    };

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        buildView();
        connection = new MediaController.Builder(this, new SessionToken(this, new ComponentName(this, AudioService.class)))
                .buildAsync();
        connection.addListener(() -> {
            if (isDestroyed()) return;
            try {
                controller = connection.get();
                controller.addListener(listener);
                if (getIntent().getData() == null && lastProgram != null && controller.getCurrentMediaItem() != null) {
                    showTrack(lastProgram);
                } else {
                    handleIntent(getIntent());
                }
            } catch (Exception error) {
                feedback.setText("无法连接安卓播放服务。");
            }
        }, main::post);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (controller != null) handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        Uri data = intent.getData();
        if (data == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return;
        try {
            var incoming = ServerConnection.Handoff.parse(data);
            String origin = incoming.server().base.toString();
            String known = getPreferences(MODE_PRIVATE).getString("server", "");
            if (known.equals(origin)) {
                openTrack(incoming);
            } else {
                new AlertDialog.Builder(this).setTitle("连接到 VenusStream")
                        .setMessage(origin)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("连接", (dialog, which) -> {
                            getPreferences(MODE_PRIVATE).edit().putString("server", origin).apply();
                            openTrack(incoming);
                        }).show();
            }
        } catch (IllegalArgumentException error) {
            feedback.setText(error.getMessage());
        }
    }

    private void openTrack(ServerConnection.Handoff incoming) {
        handoff = incoming;
        int version = ++requestVersion;
        ++captionVersion;
        loginPanel.setVisibility(View.GONE);
        feedback.setText("正在连接电脑上的媒体库");
        network.execute(() -> {
            try {
                JSONObject state = incoming.server().session();
                if (state.isNull("username")) {
                    main.post(() -> {
                        if (requestVersion == version && !isDestroyed()) {
                            loginPanel.setVisibility(View.VISIBLE);
                            feedback.setText(state.optBoolean("configured") ? "请用现有 VenusStream 账户登录"
                                    : "请先在电脑上创建账户");
                        }
                    });
                    return;
                }
                var info = incoming.server().object("/api/media/" + incoming.id());
                if (!"audio".equals(info.optString("kind"))) throw new IOException("此入口用于播放音频。");
                var context = incoming.server().object("/api/media/" + incoming.id() + "/audio");
                var available = context.getJSONArray("captions");
                List<Track> options = new ArrayList<>();
                for (int index = 0; index < available.length(); index++) {
                    var row = available.getJSONObject(index);
                    String id = row.getString("id");
                    if (id.matches("[a-zA-Z0-9_-]{1,128}")) options.add(new Track(id, row.getString("name")));
                }
                var opened = new Program(incoming, info.getString("title"), options);
                main.post(() -> {
                    if (requestVersion != version || isDestroyed()) return;
                    lastProgram = opened;
                    showTrack(opened);
                    controller.setMediaItem(new MediaItem.Builder().setMediaId(incoming.id())
                            .setUri(incoming.server().mediaUrl(incoming.id()))
                            .setMediaMetadata(new MediaMetadata.Builder().setTitle(opened.title()).build()).build(),
                            incoming.position());
                    openPipWhenReady = true;
                    controller.prepare();
                    controller.play();
                });
            } catch (Exception error) {
                report(version, "无法读取音频。请确认电脑和平板位于同一网络，且 VenusStream 正在运行。");
            }
        });
    }

    private void submitLogin() {
        var requested = handoff;
        if (requested == null) return;
        String name = username.getText().toString().trim();
        String secret = password.getText().toString();
        if (name.isEmpty() || secret.isEmpty()) {
            feedback.setText("请输入用户名和密码");
            return;
        }
        int version = ++requestVersion;
        login.setEnabled(false);
        feedback.setText("正在登录");
        network.execute(() -> {
            try {
                requested.server().login(name, secret);
                main.post(() -> {
                    if (version != requestVersion || isDestroyed()) return;
                    login.setEnabled(true);
                    password.setText("");
                    openTrack(requested);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (version != requestVersion || isDestroyed()) return;
                    login.setEnabled(true);
                    feedback.setText(error instanceof IOException && error.getMessage() != null
                            && error.getMessage().startsWith("用户名") ? error.getMessage() : "登录失败，请检查账户和服务器连接。");
                });
            }
        });
    }

    private void report(int version, String reason) {
        main.post(() -> {
            if (requestVersion == version && !isDestroyed()) feedback.setText(reason);
        });
    }

    private void showTrack(Program opened) {
        program = opened;
        heading.setText(opened.title());
        details.setText(opened.handoff().server().base.host());
        sessionControls.setVisibility(View.VISIBLE);
        captionPanel.setVisibility(View.VISIBLE);
        feedback.setText("");
        cues = Collections.emptyList();
        selectedCaption = null;
        List<String> labels = new ArrayList<>();
        labels.add("关闭字幕");
        int initial = opened.tracks().isEmpty() ? 0 : 1;
        for (int index = 0; index < opened.tracks().size(); index++) {
            var row = opened.tracks().get(index);
            labels.add(row.name());
            if (row.id().equals(opened.handoff().caption())) initial = index + 1;
        }
        tracks.setOnItemSelectedListener(null);
        var adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        tracks.setAdapter(adapter);
        tracks.setSelection(initial);
        tracks.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectCaption(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        selectCaption(initial);
    }

    private void selectCaption(int selection) {
        var current = program;
        if (current == null || selection > current.tracks().size()) return;
        String id = selection == 0 ? "" : current.tracks().get(selection - 1).id();
        if (id.equals(selectedCaption)) return;
        selectedCaption = id;
        int version = ++captionVersion;
        cues = Collections.emptyList();
        renderPlayback();
        if (id.isEmpty()) return;
        network.execute(() -> {
            var rows = new ArrayList<Cue>();
            try {
                var data = current.handoff().server().array("/api/media/" + current.handoff().id() + "/captions/" + id);
                long latest = 0;
                for (int index = 0; index < data.length(); index++) {
                    var row = data.getJSONObject(index);
                    long end = row.isNull("endMs") ? Long.MAX_VALUE : row.getLong("endMs");
                    latest = Math.max(latest, end);
                    rows.add(new Cue(row.getLong("startMs"), end, latest, row.getString("text")));
                }
                main.post(() -> {
                    if (captionVersion == version && !isDestroyed()) {
                        cues = rows;
                        renderPlayback();
                    }
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (captionVersion == version && !isDestroyed()) feedback.setText("字幕读取失败。");
                });
            }
        });
    }

    private String captionAt(long milliseconds) {
        int low = 0;
        int high = cues.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (cues.get(middle).start() <= milliseconds) low = middle + 1;
            else high = middle;
        }
        int first = low - 1;
        while (first >= 0 && cues.get(first).latestEnd() > milliseconds) first--;
        StringBuilder text = new StringBuilder();
        for (int index = first + 1; index < low; index++) {
            Cue cue = cues.get(index);
            if (cue.end() <= milliseconds) continue;
            if (text.length() > 0) text.append('\n');
            text.append(cue.text());
        }
        return text.length() == 0 ? "" : text.toString();
    }

    private void renderPlayback() {
        if (controller == null || controller.getCurrentMediaItem() == null) return;
        long duration = controller.getDuration();
        long position = controller.getCurrentPosition();
        play.setText(controller.isPlaying() ? "暂停" : "播放");
        seek.setEnabled(duration > 0 && duration != C.TIME_UNSET);
        if (!scrubbing) {
            if (duration > 0) seek.setProgress((int) Math.min(1000, position * 1000 / duration));
            time.setText(timestamp(position) + " / " + timestamp(duration));
        }
        String active = captionAt(position);
        if (active.isEmpty() && !isInPictureInPictureMode()) {
            active = selectedCaption == null || selectedCaption.isEmpty() ? "字幕已关闭" : "等待下一句";
        }
        if (!active.contentEquals(caption.getText())) caption.setText(active);
    }

    private String timestamp(long duration) {
        if (duration < 0) return "—";
        long seconds = duration / 1000;
        return seconds >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    private void enterSubtitlePip() {
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
                || controller == null || controller.getCurrentMediaItem() == null) {
            feedback.setText("此设备未提供系统画中画。");
            return;
        }
        try {
            if (!enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(2, 1)).build())) {
                feedback.setText("请在系统设置中允许 VenusStream 使用画中画。");
            }
        } catch (IllegalStateException | IllegalArgumentException error) {
            feedback.setText("请在应用可见时打开画中画，并检查系统权限。");
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean pipMode, Configuration configuration) {
        super.onPictureInPictureModeChanged(pipMode, configuration);
        closeForPip(heading, pipMode);
        closeForPip(details, pipMode);
        closeForPip(feedback, pipMode);
        if (pipMode) {
            sessionControls.setVisibility(View.GONE);
            loginPanel.setVisibility(View.GONE);
            root.setPadding(0, 0, 0, 0);
        } else {
            if (program != null) sessionControls.setVisibility(View.VISIBLE);
            root.requestApplyInsets();
        }
        caption.setGravity(Gravity.CENTER);
        renderPlayback();
    }

    private void closeForPip(View view, boolean pipMode) {
        view.setVisibility(pipMode ? View.GONE : View.VISIBLE);
    }

    @Override protected void onStart() {
        super.onStart();
        main.removeCallbacks(refresh);
        main.post(refresh);
    }

    @Override protected void onStop() {
        super.onStop();
        main.removeCallbacks(refresh);
    }

    @Override protected void onDestroy() {
        requestVersion++;
        captionVersion++;
        network.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if (controller != null) controller.removeListener(listener);
        if (connection != null) MediaController.releaseFuture(connection);
        super.onDestroy();
    }

    private void buildView() {
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(GROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (!isInPictureInPictureMode()) {
                root.setPadding(dp(16) + insets.getSystemWindowInsetLeft(), dp(14) + insets.getSystemWindowInsetTop(),
                        dp(16) + insets.getSystemWindowInsetRight(), dp(12) + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        heading = text("VenusStream 字幕伴侣", 24, FOREGROUND);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(heading);
        details = text("从网页打开有字幕的音频", 14, MUTED);
        root.addView(details);

        captionPanel = new FrameLayout(this);
        captionPanel.setBackgroundColor(SURFACE);
        caption = text("", 25, FOREGROUND);
        caption.setGravity(Gravity.CENTER);
        caption.setPadding(dp(12), dp(6), dp(12), dp(6));
        caption.setMaxLines(4);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setAutoSizeTextTypeUniformWithConfiguration(12, 29, 1, TypedValue.COMPLEX_UNIT_SP);
        captionPanel.addView(caption, new FrameLayout.LayoutParams(-1, -1));
        var area = new LinearLayout.LayoutParams(-1, 0, 1);
        area.topMargin = dp(10);
        area.bottomMargin = dp(8);
        root.addView(captionPanel, area);
        captionPanel.setVisibility(View.GONE);
        feedback = text("", 14, MUTED);
        feedback.setPadding(0, dp(16), 0, dp(4));
        root.addView(feedback);

        loginPanel = new LinearLayout(this);
        loginPanel.setOrientation(LinearLayout.VERTICAL);
        username = new EditText(this);
        username.setSingleLine(true);
        username.setHint("用户名");
        username.setContentDescription("用户名");
        username.setId(View.generateViewId());
        username.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        password = new EditText(this);
        password.setSingleLine(true);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setHint("密码");
        password.setContentDescription("密码");
        password.setId(View.generateViewId());
        password.setImeOptions(EditorInfo.IME_ACTION_DONE);
        password.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            submitLogin();
            return true;
        });
        username.setNextFocusForwardId(password.getId());
        loginPanel.addView(username);
        loginPanel.addView(password);
        login = button("登录", this::submitLogin);
        loginPanel.addView(login);
        loginPanel.setVisibility(View.GONE);
        root.addView(loginPanel);

        sessionControls = new LinearLayout(this);
        sessionControls.setOrientation(LinearLayout.VERTICAL);
        tracks = new Spinner(this);
        tracks.setContentDescription("字幕轨道");
        tracks.setMinimumHeight(dp(44));
        sessionControls.addView(tracks, new LinearLayout.LayoutParams(-1, -2));
        seek = new SeekBar(this);
        seek.setContentDescription("播放进度");
        seek.setMax(1000);
        seek.setMinimumHeight(dp(44));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || controller == null || controller.getDuration() <= 0) return;
                long millis = controller.getDuration() * progress / 1000;
                time.setText(timestamp(millis) + " / " + timestamp(controller.getDuration()));
                if (!scrubbing) controller.seekTo(millis);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { scrubbing = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                scrubbing = false;
                if (controller != null && controller.getDuration() > 0) {
                    controller.seekTo(controller.getDuration() * bar.getProgress() / 1000);
                }
            }
        });
        sessionControls.addView(seek);
        time = text("— / —", 14, MUTED);
        sessionControls.addView(time);

        var actions = new LinearLayout(this);
        play = button("播放", () -> {
            if (controller == null) return;
            if (controller.isPlaying()) controller.pause();
            else {
                if (controller.getPlaybackState() == Player.STATE_ENDED) controller.seekTo(0);
                if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
                controller.play();
            }
        });
        pip = button("字幕画中画", this::enterSubtitlePip);
        actions.addView(play, new LinearLayout.LayoutParams(0, -2, 1));
        actions.addView(pip, new LinearLayout.LayoutParams(0, -2, 1));
        sessionControls.addView(actions);
        sessionControls.setVisibility(View.GONE);
        root.addView(sessionControls);
        setContentView(root);
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label, Runnable onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextColor(SIGNAL);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setOnClickListener(view -> onClick.run());
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private record Track(String id, String name) {}
    private record Cue(long start, long end, long latestEnd, String text) {}
    private record Program(ServerConnection.Handoff handoff, String title, List<Track> tracks) {}
}
