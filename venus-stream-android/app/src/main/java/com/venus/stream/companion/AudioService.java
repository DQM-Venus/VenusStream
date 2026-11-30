package com.venus.stream.companion;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.CommandButton;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionError;
import androidx.media3.session.SessionResult;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import java.util.Collections;

@OptIn(markerClass = UnstableApi.class)
public final class AudioService extends MediaSessionService {
    private static final SessionCommand STOP = new SessionCommand("com.venus.stream.companion.STOP", Bundle.EMPTY);
    static final SessionCommand SET_LISTENING_MODE = new SessionCommand(
            "com.venus.stream.companion.SET_LISTENING_MODE", Bundle.EMPTY);
    static final String LISTENING_MODE_KEY = "venus.listening-mode";
    private MediaSession session;
    private AudioHistory history;
    private AudioListeningMode listeningMode;

    @Override
    public void onCreate() {
        super.onCreate();
        var dataSource = new OkHttpDataSource.Factory(DeviceApi::audioCall).setUserAgent("VenusStream");
        var preferences = getSharedPreferences("venus-audio-listening", MODE_PRIVATE);
        listeningMode = AudioListeningMode.fromId(preferences.getString(LISTENING_MODE_KEY, null));
        if (listeningMode == null) listeningMode = AudioListeningMode.ORIGINAL;
        var listening = new AudioListeningProcessor();
        var renderers = new DefaultRenderersFactory(this) {
            @Override
            protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput,
                                               boolean enableAudioTrackPlaybackParams) {
                return new DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(new AudioProcessor[] {listening}).build();
            }
        };
        var player = new ExoPlayer.Builder(this, renderers).setMediaSourceFactory(new DefaultMediaSourceFactory(dataSource))
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
                .setHandleAudioBecomingNoisy(true).build();
        var launch = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        session = new MediaSession.Builder(this, player).setSessionActivity(launch).setSessionExtras(listeningModeExtras())
                .setCallback(new MediaSession.Callback() {
                    @Override
                    public MediaSession.ConnectionResult onConnect(@NonNull MediaSession current,
                                                                   @NonNull MediaSession.ControllerInfo controller) {
                        if (!controller.isTrusted() && !getPackageName().equals(controller.getPackageName())) {
                            return MediaSession.ConnectionResult.reject();
                        }
                        var commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(STOP);
                        if (getPackageName().equals(controller.getPackageName())) commands.add(SET_LISTENING_MODE);
                        return new MediaSession.ConnectionResult.AcceptedResultBuilder(current)
                                .setAvailableSessionCommands(commands.build()).build();
                    }

                    @Override
                    public ListenableFuture<SessionResult> onCustomCommand(@NonNull MediaSession current,
                           @NonNull MediaSession.ControllerInfo controller, @NonNull SessionCommand command,
                           @NonNull Bundle arguments) {
                        if (SET_LISTENING_MODE.equals(command)) {
                            if (!getPackageName().equals(controller.getPackageName())) {
                                return Futures.immediateFuture(new SessionResult(SessionError.ERROR_PERMISSION_DENIED));
                            }
                            var requested = AudioListeningMode.fromId(arguments.getString(LISTENING_MODE_KEY));
                            if (requested == null) {
                                return Futures.immediateFuture(new SessionResult(SessionError.ERROR_BAD_VALUE));
                            }
                            listeningMode = requested;
                            if (isNativeAudio(current.getPlayer().getCurrentMediaItem())) listening.setMode(requested);
                            preferences.edit().putString(LISTENING_MODE_KEY, requested.id).apply();
                            current.setSessionExtras(listeningModeExtras());
                            return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                        }
                        if (!STOP.equals(command)) return Futures.immediateFuture(new SessionResult(SessionError.ERROR_NOT_SUPPORTED));
                        current.getPlayer().stop();
                        current.getPlayer().clearMediaItems();
                        stopSelf();
                        return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                    }
                }).build();
        history = new AudioHistory(player);
        player.addListener(history);
        player.addListener(new Player.Listener() {
            @Override
            public void onMediaItemTransition(@Nullable MediaItem item, int reason) {
                if (session == null) return;
                boolean nativeAudio = isNativeAudio(item);
                listening.setMode(nativeAudio ? listeningMode : AudioListeningMode.ORIGINAL);
                if (item != null && nativeAudio) {
                    Intent open = new Intent(AudioService.this, NativeActivity.class)
                            .setAction("com.venus.stream.OPEN_AUDIO")
                            .putExtra("mediaId", item.mediaId.substring(7))
                            .putExtra("title", item.mediaMetadata.title);
                    session.setSessionActivity(PendingIntent.getActivity(AudioService.this, 1, open,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
                } else {
                    session.setSessionActivity(launch);
                }
            }
        });
        session.setCustomLayout(Collections.singletonList(new CommandButton.Builder()
                .setDisplayName("停止播放").setIconResId(android.R.drawable.ic_menu_close_clear_cancel)
                .setSessionCommand(STOP).build()));
    }

    private Bundle listeningModeExtras() {
        var extras = new Bundle();
        extras.putString(LISTENING_MODE_KEY, listeningMode.id);
        return extras;
    }

    private static boolean isNativeAudio(@Nullable MediaItem item) {
        return item != null && item.mediaId.startsWith("native:");
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return session;
    }

    @Override
    public void onTaskRemoved(@Nullable Intent intent) {
        if (session == null || !session.getPlayer().getPlayWhenReady()) stopSelf();
    }

    @Override
    public void onDestroy() {
        if (session != null) {
            if (history != null) history.close();
            session.getPlayer().release();
            session.release();
            session = null;
        }
        super.onDestroy();
    }
}
