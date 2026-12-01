package com.spotylink.app;

import android.Manifest;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.OpenableColumns;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends AppCompatActivity implements MusicService.PlaybackListener {

    private static final int PICK_AUDIO_REQUEST = 2001;
    private static final int PERMISSION_REQUEST_CODE = 3001;

    private WebView webView;
    private WebAppInterface webAppInterface;
    private MusicService musicService;
    private boolean isBound = false;
    private String pendingImportPlaylistId = "downloads";

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            MusicService.LocalBinder b = (MusicService.LocalBinder) binder;
            musicService = b.getService();
            musicService.setPlaybackListener(MainActivity.this);
            isBound = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            musicService = null;
            isBound = false;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent serviceIntent = new Intent(this, MusicService.class);
        startService(serviceIntent);
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE);

        webView = new WebView(this);
        setContentView(webView);

        webAppInterface = new WebAppInterface(this);
        setupWebView();
        checkPermissions();

        new Thread(() -> {
            try {
                WebAppInterface.ensureEngineInitialized(getApplicationContext());
            } catch (Exception e) {
                e.printStackTrace();
            }
        }).start();

        webView.loadUrl("file:///android_asset/index.html");
    }

    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(webAppInterface, "Android");
        webView.setBackgroundColor(0xFF121212);
    }

    private void checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{
                        Manifest.permission.POST_NOTIFICATIONS,
                        Manifest.permission.READ_MEDIA_AUDIO
                }, PERMISSION_REQUEST_CODE);
            }
        }
    }

    public void openAudioPicker(String targetPlaylistId) {
        this.pendingImportPlaylistId = (targetPlaylistId != null && !targetPlaylistId.isEmpty())
                ? targetPlaylistId : "downloads";
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("audio/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(Intent.createChooser(intent, "Selecione uma ou mais músicas"), PICK_AUDIO_REQUEST);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_AUDIO_REQUEST && resultCode == RESULT_OK && data != null) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }

            if (!uris.isEmpty()) {
                final String targetPl = pendingImportPlaylistId;
                Toast.makeText(this, "Importando " + uris.size() + " música(s)...", Toast.LENGTH_SHORT).show();
                new Thread(() -> {
                    for (Uri uri : uris) {
                        importLocalAudioFile(uri, targetPl);
                    }
                }).start();
            }
        }
    }

    private void importLocalAudioFile(Uri uri, String targetPlaylistId) {
        try {
            String originalName = "Música Importada";
            String ext = ".mp3";
            String artist = "SpotyLink";
            String duration = "";

            Cursor cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null) {
                int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (cursor.moveToFirst() && nameIndex != -1) {
                    originalName = cursor.getString(nameIndex);
                }
                cursor.close();
            }

            String fileName = originalName;
            int dotIdx = originalName.lastIndexOf('.');
            if (dotIdx > 0) {
                String candidateExt = originalName.substring(dotIdx).toLowerCase(Locale.ROOT);
                if (candidateExt.matches("\\.(mp3|m4a|aac|ogg|opus|webm|wav|flac)")) {
                    ext = candidateExt;
                }
                fileName = originalName.substring(0, dotIdx);
            } else {
                String mime = getContentResolver().getType(uri);
                if (mime != null) {
                    if (mime.contains("mp4") || mime.contains("m4a") || mime.contains("aac")) ext = ".m4a";
                    else if (mime.contains("ogg") || mime.contains("opus")) ext = ".ogg";
                    else if (mime.contains("wav")) ext = ".wav";
                    else if (mime.contains("flac")) ext = ".flac";
                }
            }

            String trackId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            File dir = new File(getFilesDir(), "downloads");
            if (!dir.exists()) dir.mkdirs();
            File coversDir = new File(getFilesDir(), "covers");
            if (!coversDir.exists()) coversDir.mkdirs();

            String savedCoverPath = "";
            try {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                mmr.setDataSource(this, uri);
                String metaTitle = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                String metaArtist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                String metaDur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (metaTitle != null && !metaTitle.trim().isEmpty()) fileName = metaTitle.trim();
                if (metaArtist != null && !metaArtist.trim().isEmpty()) artist = metaArtist.trim();
                if (metaDur != null && !metaDur.trim().isEmpty()) {
                    duration = WebAppInterface.formatDurationMs(Long.parseLong(metaDur.trim()));
                }
                byte[] embeddedArt = mmr.getEmbeddedPicture();
                if (embeddedArt != null && embeddedArt.length > 0) {
                    File covFile = new File(coversDir, trackId + ".jpg");
                    FileOutputStream cfos = new FileOutputStream(covFile);
                    cfos.write(embeddedArt);
                    cfos.close();
                    savedCoverPath = covFile.getAbsolutePath();
                }
                mmr.release();
            } catch (Exception ignored) {}

            File dest = new File(dir, trackId + ext);
            InputStream is = getContentResolver().openInputStream(uri);
            FileOutputStream fos = new FileOutputStream(dest);
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) != -1) {
                fos.write(buf, 0, len);
            }
            fos.flush();
            fos.close();
            is.close();

            JSONObject trackObj = new JSONObject();
            trackObj.put("id", trackId);
            trackObj.put("title", fileName);
            trackObj.put("artist", artist);
            trackObj.put("duration", duration);
            trackObj.put("audioPath", dest.getAbsolutePath());
            trackObj.put("coverPath", savedCoverPath);
            trackObj.put("addedAt", System.currentTimeMillis());

            JSONObject updatedLib = WebAppInterface.addTrackToLibrary(this, trackObj, targetPlaylistId);

            runOnUiThread(() -> Toast.makeText(this, "✓ Importada: " + trackObj.optString("title"), Toast.LENGTH_SHORT).show());
            webAppInterface.notifyDownloadFinished(true, trackObj, updatedLib, "");

        } catch (Exception e) {
            e.printStackTrace();
            runOnUiThread(() -> Toast.makeText(this, "Erro ao importar: " + e.getMessage(), Toast.LENGTH_SHORT).show());
        }
    }

    public MusicService getMusicService() {
        return musicService;
    }

    public WebView getWebView() {
        return webView;
    }

    @Override
    public void onPlaybackChanged(boolean isPlaying, int currentPosMs, int durationMs) {
        runOnUiThread(() -> {
            if (webView != null) {
                String js = String.format("javascript:if(window.onNativePlaybackState){window.onNativePlaybackState(%b, %d, %d);}",
                        isPlaying, currentPosMs, durationMs);
                webView.evaluateJavascript(js, null);
            }
        });
    }

    @Override
    public void onTrackEnded() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("javascript:if(window.onNativeTrackEnded){window.onNativeTrackEnded();}", null);
            }
        });
    }

    @Override
    public void onNextRequested() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("javascript:if(window.playNext){window.playNext();}", null);
            }
        });
    }

    @Override
    public void onPrevRequested() {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript("javascript:if(window.playPrev){window.playPrev();}", null);
            }
        });
    }

    @Override
    public void onPlaybackError(String message) {
        runOnUiThread(() -> Toast.makeText(this, "Erro no player: " + message, Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript(
                    "javascript:(function(){ return window.handleAndroidBack ? window.handleAndroidBack() : false; })()",
                    value -> {
                        if (!"true".equals(value)) {
                            moveTaskToBack(true);
                        }
                    });
        } else {
            moveTaskToBack(true);
        }
    }

    @Override
    protected void onDestroy() {
        if (isBound) {
            unbindService(serviceConnection);
            isBound = false;
        }
        super.onDestroy();
    }
}
