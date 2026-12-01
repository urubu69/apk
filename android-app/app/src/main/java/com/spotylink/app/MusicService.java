package com.spotylink.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.io.File;

public class MusicService extends Service {
    public static final String CHANNEL_ID = "spotylink_playback_channel";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_PLAY = "com.spotylink.app.ACTION_PLAY";
    public static final String ACTION_PAUSE = "com.spotylink.app.ACTION_PAUSE";
    public static final String ACTION_PREV = "com.spotylink.app.ACTION_PREV";
    public static final String ACTION_NEXT = "com.spotylink.app.ACTION_NEXT";
    public static final String ACTION_STOP = "com.spotylink.app.ACTION_STOP";

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ExoPlayer exoPlayer;
    private MediaSessionCompat mediaSession;
    private String currentTitle = "SpotyLink";
    private String currentArtist = "SpotyLink";
    private String currentPath = "";
    private String currentCoverPath = "";
    private PlaybackListener listener;
    private boolean hasStartedForeground = false;

    public interface PlaybackListener {
        void onPlaybackChanged(boolean isPlaying, int currentPosMs, int durationMs);
        void onTrackEnded();
        void onNextRequested();
        void onPrevRequested();
        void onPlaybackError(String message);
    }

    public class LocalBinder extends Binder {
        public MusicService getService() {
            return MusicService.this;
        }
    }

    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            if (exoPlayer != null) {
                boolean playing = exoPlayer.isPlaying();
                long pos = Math.max(0, exoPlayer.getCurrentPosition());
                long dur = exoPlayer.getDuration();
                if (dur == C.TIME_UNSET || dur < 0) dur = 0;

                if (listener != null) {
                    listener.onPlaybackChanged(playing, (int) pos, (int) dur);
                }

                if (playing) {
                    mainHandler.postDelayed(this, 500);
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        initExoPlayer();
        initMediaSession();
    }

    private void initExoPlayer() {
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
                .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36")
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(15000);

        DefaultDataSource.Factory dataSourceFactory = new DefaultDataSource.Factory(this, httpFactory);

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build();

        exoPlayer = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(dataSourceFactory))
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build();

        exoPlayer.addListener(new Player.Listener() {
            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                updateMediaSession(isPlaying);
                updateNotification(isPlaying);
                notifyProgressNow();
                mainHandler.removeCallbacks(progressRunnable);
                if (isPlaying) {
                    mainHandler.postDelayed(progressRunnable, 500);
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_READY) {
                    updateMediaSession(exoPlayer.isPlaying());
                    notifyProgressNow();
                } else if (playbackState == Player.STATE_ENDED) {
                    mainHandler.removeCallbacks(progressRunnable);
                    updateMediaSession(false);
                    updateNotification(false);
                    if (listener != null) {
                        listener.onTrackEnded();
                    }
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                mainHandler.removeCallbacks(progressRunnable);
                updateMediaSession(false);
                updateNotification(false);
                if (listener != null) {
                    listener.onPlaybackChanged(false, 0, 0);
                    listener.onPlaybackError(error.getMessage() != null ? error.getMessage() : "Falha ao reproduzir áudio");
                }
            }
        });
    }

    private void initMediaSession() {
        mediaSession = new MediaSessionCompat(this, "SpotyLinkSession");
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                resume();
            }

            @Override
            public void onPause() {
                pause();
            }

            @Override
            public void onSkipToNext() {
                if (listener != null) listener.onNextRequested();
            }

            @Override
            public void onSkipToPrevious() {
                if (listener != null) listener.onPrevRequested();
            }

            @Override
            public void onStop() {
                stopPlayback();
            }

            @Override
            public void onSeekTo(long pos) {
                seekTo((int) pos);
            }
        });
        mediaSession.setActive(true);
    }

    public void setPlaybackListener(PlaybackListener l) {
        this.listener = l;
    }

    public void play(String path, String title, String artist, String coverPath) {
        mainHandler.post(() -> {
            if (path == null || path.trim().isEmpty()) {
                if (listener != null) listener.onPlaybackError("Arquivo de áudio não encontrado");
                return;
            }

            this.currentPath = path.trim();
            this.currentTitle = (title != null && !title.trim().isEmpty()) ? title.trim() : "Música";
            this.currentArtist = (artist != null && !artist.trim().isEmpty()) ? artist.trim() : "SpotyLink";
            this.currentCoverPath = (coverPath != null) ? coverPath.trim() : "";

            try {
                if (exoPlayer == null) {
                    initExoPlayer();
                }

                Uri uri;
                if (currentPath.startsWith("http://") || currentPath.startsWith("https://")
                        || currentPath.startsWith("file://") || currentPath.startsWith("content://")) {
                    uri = Uri.parse(currentPath);
                } else {
                    File f = new File(currentPath);
                    if (!f.exists() || f.length() == 0) {
                        if (listener != null) listener.onPlaybackError("Arquivo não encontrado no aparelho");
                        return;
                    }
                    uri = Uri.fromFile(f);
                }

                exoPlayer.setMediaItem(MediaItem.fromUri(uri));
                exoPlayer.prepare();
                exoPlayer.play();

                updateMediaSession(true);
                updateNotification(true);
            } catch (Exception e) {
                e.printStackTrace();
                if (listener != null) {
                    listener.onPlaybackError("Erro ao reproduzir: " + e.getMessage());
                }
            }
        });
    }

    public void play(String path, String title, String artist) {
        play(path, title, artist, "");
    }

    public void pause() {
        mainHandler.post(() -> {
            if (exoPlayer != null && exoPlayer.isPlaying()) {
                exoPlayer.pause();
            }
        });
    }

    public void resume() {
        mainHandler.post(() -> {
            if (exoPlayer != null) {
                if (exoPlayer.getPlaybackState() == Player.STATE_ENDED) {
                    exoPlayer.seekTo(0);
                }
                exoPlayer.play();
            }
        });
    }

    public void seekTo(int posMs) {
        mainHandler.post(() -> {
            if (exoPlayer != null) {
                exoPlayer.seekTo(Math.max(0, posMs));
                updateMediaSession(exoPlayer.isPlaying());
                notifyProgressNow();
            }
        });
    }

    public void stopPlayback() {
        mainHandler.post(() -> {
            mainHandler.removeCallbacks(progressRunnable);
            if (exoPlayer != null) {
                exoPlayer.stop();
                exoPlayer.clearMediaItems();
            }
            if (hasStartedForeground) {
                stopForeground(true);
                hasStartedForeground = false;
            }
            if (listener != null) {
                listener.onPlaybackChanged(false, 0, 0);
            }
        });
    }

    private void notifyProgressNow() {
        if (exoPlayer != null && listener != null) {
            long pos = Math.max(0, exoPlayer.getCurrentPosition());
            long dur = exoPlayer.getDuration();
            if (dur == C.TIME_UNSET || dur < 0) dur = 0;
            listener.onPlaybackChanged(exoPlayer.isPlaying(), (int) pos, (int) dur);
        }
    }

    private Bitmap loadCoverBitmap() {
        try {
            if (currentCoverPath != null && !currentCoverPath.isEmpty()) {
                String clean = currentCoverPath.startsWith("file://") ? currentCoverPath.substring(7) : currentCoverPath;
                File f = new File(clean);
                if (f.exists() && f.length() > 0) {
                    Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
                    if (bmp != null) return bmp;
                }
            }
        } catch (Exception ignored) {}
        try {
            return BitmapFactory.decodeResource(getResources(), R.drawable.ic_launcher);
        } catch (Exception ignored) {}
        return null;
    }

    private void updateMediaSession(boolean isPlaying) {
        if (mediaSession == null) return;

        long pos = 0;
        long dur = 0;
        if (exoPlayer != null) {
            pos = Math.max(0, exoPlayer.getCurrentPosition());
            long d = exoPlayer.getDuration();
            if (d != C.TIME_UNSET && d > 0) dur = d;
        }

        PlaybackStateCompat.Builder stateBuilder = new PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY |
                        PlaybackStateCompat.ACTION_PAUSE |
                        PlaybackStateCompat.ACTION_PLAY_PAUSE |
                        PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS |
                        PlaybackStateCompat.ACTION_SEEK_TO)
                .setState(isPlaying ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED, pos, 1.0f);

        mediaSession.setPlaybackState(stateBuilder.build());

        MediaMetadataCompat.Builder metaBuilder = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, currentArtist)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, dur);

        Bitmap art = loadCoverBitmap();
        if (art != null) {
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
        }

        mediaSession.setMetadata(metaBuilder.build());
    }

    private void updateNotification(boolean isPlaying) {
        Notification notification = buildNotification(isPlaying);
        if (!hasStartedForeground) {
            try {
                startForeground(NOTIFICATION_ID, notification);
                hasStartedForeground = true;
            } catch (Exception e) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIFICATION_ID, notification);
            }
        } else {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification(boolean isPlaying) {
        Intent openAppIntent = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        PendingIntent prevIntent = PendingIntent.getService(this, 1,
                new Intent(this, MusicService.class).setAction(ACTION_PREV),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        PendingIntent playPauseIntent = PendingIntent.getService(this, 2,
                new Intent(this, MusicService.class).setAction(isPlaying ? ACTION_PAUSE : ACTION_PLAY),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        PendingIntent nextIntent = PendingIntent.getService(this, 3,
                new Intent(this, MusicService.class).setAction(ACTION_NEXT),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int playIcon = isPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(currentTitle)
                .setContentText(currentArtist)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(contentIntent)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .addAction(android.R.drawable.ic_media_previous, "Anterior", prevIntent)
                .addAction(playIcon, isPlaying ? "Pausar" : "Tocar", playPauseIntent)
                .addAction(android.R.drawable.ic_media_next, "Próxima", nextIntent)
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        Bitmap art = loadCoverBitmap();
        if (art != null) {
            builder.setLargeIcon(art);
        }

        return builder.build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "SpotyLink Reprodução",
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Controles de reprodução de música do SpotyLink");
            channel.setShowBadge(false);
            channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (ACTION_PLAY.equals(act)) {
                resume();
            } else if (ACTION_PAUSE.equals(act)) {
                pause();
            } else if (ACTION_PREV.equals(act)) {
                if (listener != null) listener.onPrevRequested();
            } else if (ACTION_NEXT.equals(act)) {
                if (listener != null) listener.onNextRequested();
            } else if (ACTION_STOP.equals(act)) {
                stopPlayback();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(progressRunnable);
        if (exoPlayer != null) {
            exoPlayer.release();
            exoPlayer = null;
        }
        if (mediaSession != null) {
            mediaSession.release();
        }
        super.onDestroy();
    }
}
