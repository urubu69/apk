package com.spotylink.app;

import android.content.Context;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public class WebAppInterface {
    public static final Object LIBRARY_LOCK = new Object();
    private static final Object ENGINE_LOCK = new Object();
    private static volatile boolean engineInitialized = false;

    private final MainActivity activity;
    private final Handler mainHandler;
    private final OkHttpClient httpClient;

    public WebAppInterface(MainActivity activity) {
        this.activity = activity;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .followRedirects(true)
                .build();
    }

    public static void ensureEngineInitialized(Context ctx) throws Exception {
        if (engineInitialized) return;
        synchronized (ENGINE_LOCK) {
            if (!engineInitialized) {
                com.yausername.youtubedl_android.YoutubeDL.getInstance().init(ctx.getApplicationContext());
                try {
                    com.yausername.ffmpeg.FFmpeg.getInstance().init(ctx.getApplicationContext());
                } catch (Exception ffmpegErr) {
                    ffmpegErr.printStackTrace();
                }
                engineInitialized = true;
            }
        }
    }

    private static boolean isAudioExtension(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".aac")
                || lower.endsWith(".ogg") || lower.endsWith(".opus") || lower.endsWith(".webm")
                || lower.endsWith(".wav") || lower.endsWith(".flac");
    }

    public static String formatDurationMs(long ms) {
        if (ms <= 0) return "";
        long totalSecs = ms / 1000;
        long mins = totalSecs / 60;
        long secs = totalSecs % 60;
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    public static String formatDurationSecs(double secsDouble) {
        int total = (int) Math.round(secsDouble);
        if (total <= 0) return "";
        int mins = total / 60;
        int secs = total % 60;
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    public static JSONObject readAndReconcileLibrary(Context ctx) {
        synchronized (LIBRARY_LOCK) {
            File libFile = new File(ctx.getFilesDir(), "library.json");
            File downloadsDir = new File(ctx.getFilesDir(), "downloads");
            if (!downloadsDir.exists()) downloadsDir.mkdirs();
            File coversDir = new File(ctx.getFilesDir(), "covers");
            if (!coversDir.exists()) coversDir.mkdirs();

            JSONObject root = null;
            if (libFile.exists()) {
                try {
                    FileInputStream fis = new FileInputStream(libFile);
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                    fis.close();
                    String content = baos.toString("UTF-8");
                    if (!content.trim().isEmpty()) {
                        root = new JSONObject(content);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }

            if (root == null) {
                root = new JSONObject();
            }

            JSONArray rawTracks = root.optJSONArray("tracks");
            if (rawTracks == null) rawTracks = new JSONArray();

            JSONArray rawPlaylists = root.optJSONArray("playlists");
            if (rawPlaylists == null) rawPlaylists = new JSONArray();

            // Valida todas as faixas existentes garantindo que o arquivo existe no disco
            Map<String, JSONObject> validTrackMap = new HashMap<>();
            JSONArray validTracks = new JSONArray();
            Set<String> trackedFiles = new HashSet<>();

            for (int i = 0; i < rawTracks.length(); i++) {
                JSONObject t = rawTracks.optJSONObject(i);
                if (t == null) continue;
                String id = t.optString("id", "").trim();
                String audioPath = t.optString("audioPath", "").trim();
                if (id.isEmpty() || audioPath.isEmpty()) continue;

                File af = new File(audioPath);
                if (!af.exists() || af.length() == 0) {
                    // Tenta localizar pelo ID dentro de downloads/
                    File[] found = downloadsDir.listFiles((d, name) -> name.startsWith(id + ".") && isAudioExtension(name));
                    if (found != null && found.length > 0 && found[0].length() > 0) {
                        af = found[0];
                        try {
                            t.put("audioPath", af.getAbsolutePath());
                        } catch (Exception ignored) {}
                    } else {
                        continue;
                    }
                }

                // Garante coverPath se houver imagem salva localmente
                String coverPath = t.optString("coverPath", "");
                if (coverPath.isEmpty() || !new File(coverPath).exists()) {
                    File cov = new File(coversDir, id + ".jpg");
                    if (cov.exists() && cov.length() > 0) {
                        try {
                            t.put("coverPath", cov.getAbsolutePath());
                        } catch (Exception ignored) {}
                    }
                }

                if (!validTrackMap.containsKey(id)) {
                    validTrackMap.put(id, t);
                    validTracks.put(t);
                    trackedFiles.add(af.getName());
                }
            }

            // Recupera arquivos de áudio baixados que por ventura ficaram órfãos na pasta downloads/
            File[] diskFiles = downloadsDir.listFiles();
            if (diskFiles != null) {
                for (File f : diskFiles) {
                    if (!f.isFile() || f.length() < 1024 || !isAudioExtension(f.getName())) continue;
                    String fname = f.getName();
                    if (trackedFiles.contains(fname)) continue;

                    int dotIdx = fname.lastIndexOf('.');
                    String baseId = dotIdx > 0 ? fname.substring(0, dotIdx) : fname;
                    if (validTrackMap.containsKey(baseId)) continue;

                    String title = "Música Baixada";
                    String artist = "SpotyLink";
                    String duration = "";
                    try {
                        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                        mmr.setDataSource(f.getAbsolutePath());
                        String mt = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                        String ma = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                        String md = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (mt != null && !mt.trim().isEmpty()) title = mt.trim();
                        if (ma != null && !ma.trim().isEmpty()) artist = ma.trim();
                        if (md != null && !md.trim().isEmpty()) {
                            duration = formatDurationMs(Long.parseLong(md.trim()));
                        }
                        mmr.release();
                    } catch (Exception ignored) {}

                    try {
                        JSONObject recovered = new JSONObject();
                        recovered.put("id", baseId);
                        recovered.put("title", title);
                        recovered.put("artist", artist);
                        recovered.put("duration", duration);
                        recovered.put("audioPath", f.getAbsolutePath());
                        File cov = new File(coversDir, baseId + ".jpg");
                        recovered.put("coverPath", (cov.exists() && cov.length() > 0) ? cov.getAbsolutePath() : "");
                        recovered.put("addedAt", f.lastModified());

                        validTrackMap.put(baseId, recovered);
                        validTracks.put(recovered);
                    } catch (Exception ignored) {}
                }
            }

            // Normaliza playlists e garante que "Download" exista primeiro
            JSONObject downloadPl = null;
            JSONArray otherPlaylists = new JSONArray();

            for (int i = 0; i < rawPlaylists.length(); i++) {
                JSONObject pl = rawPlaylists.optJSONObject(i);
                if (pl == null) continue;
                String pid = pl.optString("id", "");
                if ("downloads".equals(pid)) {
                    downloadPl = pl;
                } else {
                    // Limpa track_ids inválidos
                    JSONArray oldIds = pl.optJSONArray("track_ids");
                    JSONArray cleanIds = new JSONArray();
                    Set<String> seen = new HashSet<>();
                    if (oldIds != null) {
                        for (int j = 0; j < oldIds.length(); j++) {
                            String tid = oldIds.optString(j, "");
                            if (validTrackMap.containsKey(tid) && !seen.contains(tid)) {
                                seen.add(tid);
                                cleanIds.put(tid);
                            }
                        }
                    }
                    try {
                        pl.put("track_ids", cleanIds);
                        pl.put("is_system", false);
                    } catch (Exception ignored) {}
                    otherPlaylists.put(pl);
                }
            }

            if (downloadPl == null) {
                downloadPl = new JSONObject();
            }

            JSONArray dlTrackIds = downloadPl.optJSONArray("track_ids");
            JSONArray normalizedDlIds = new JSONArray();
            Set<String> dlSeen = new HashSet<>();
            if (dlTrackIds != null) {
                for (int j = 0; j < dlTrackIds.length(); j++) {
                    String tid = dlTrackIds.optString(j, "");
                    if (validTrackMap.containsKey(tid) && !dlSeen.contains(tid)) {
                        dlSeen.add(tid);
                        normalizedDlIds.put(tid);
                    }
                }
            }
            // Garante que TODA faixa válida apareça na playlist padrão Download
            for (int i = 0; i < validTracks.length(); i++) {
                JSONObject t = validTracks.optJSONObject(i);
                if (t == null) continue;
                String tid = t.optString("id", "");
                if (!tid.isEmpty() && !dlSeen.contains(tid)) {
                    dlSeen.add(tid);
                    normalizedDlIds.put(tid);
                }
            }

            try {
                downloadPl.put("id", "downloads");
                downloadPl.put("name", "Download");
                downloadPl.put("is_system", true);
                downloadPl.put("track_ids", normalizedDlIds);
            } catch (Exception ignored) {}

            JSONArray finalPlaylists = new JSONArray();
            finalPlaylists.put(downloadPl);
            for (int i = 0; i < otherPlaylists.length(); i++) {
                finalPlaylists.put(otherPlaylists.optJSONObject(i));
            }

            JSONObject result = new JSONObject();
            try {
                result.put("tracks", validTracks);
                result.put("playlists", finalPlaylists);
            } catch (Exception ignored) {}

            writeLibraryLocked(ctx, result.toString());
            return result;
        }
    }

    private static void writeLibraryLocked(Context ctx, String jsonStr) {
        try {
            File file = new File(ctx.getFilesDir(), "library.json");
            FileOutputStream fos = new FileOutputStream(file);
            fos.write(jsonStr.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.close();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static JSONObject addTrackToLibrary(Context ctx, JSONObject newTrack, String targetPlaylistId) {
        synchronized (LIBRARY_LOCK) {
            JSONObject root = readAndReconcileLibrary(ctx);
            String newId = newTrack.optString("id", "");

            JSONArray oldTracks = root.optJSONArray("tracks");
            JSONArray newTracks = new JSONArray();
            newTracks.put(newTrack);
            if (oldTracks != null) {
                for (int i = 0; i < oldTracks.length(); i++) {
                    JSONObject t = oldTracks.optJSONObject(i);
                    if (t != null && !newId.equals(t.optString("id"))) {
                        newTracks.put(t);
                    }
                }
            }

            JSONArray playlists = root.optJSONArray("playlists");
            if (playlists != null) {
                for (int i = 0; i < playlists.length(); i++) {
                    JSONObject pl = playlists.optJSONObject(i);
                    if (pl == null) continue;
                    String pid = pl.optString("id", "");
                    boolean shouldAdd = "downloads".equals(pid)
                            || (targetPlaylistId != null && !targetPlaylistId.isEmpty() && targetPlaylistId.equals(pid));
                    if (shouldAdd) {
                        JSONArray oldIds = pl.optJSONArray("track_ids");
                        JSONArray updatedIds = new JSONArray();
                        updatedIds.put(newId);
                        if (oldIds != null) {
                            for (int j = 0; j < oldIds.length(); j++) {
                                String tid = oldIds.optString(j, "");
                                if (!newId.equals(tid) && !tid.isEmpty()) {
                                    updatedIds.put(tid);
                                }
                            }
                        }
                        try {
                            pl.put("track_ids", updatedIds);
                        } catch (Exception ignored) {}
                    }
                }
            }

            try {
                root.put("tracks", newTracks);
            } catch (Exception ignored) {}

            writeLibraryLocked(ctx, root.toString());
            return root;
        }
    }

    @JavascriptInterface
    public String getLibrary() {
        return readAndReconcileLibrary(activity).toString();
    }

    @JavascriptInterface
    public void saveLibrary(String jsonStr) {
        synchronized (LIBRARY_LOCK) {
            writeLibraryLocked(activity, jsonStr);
        }
    }

    @JavascriptInterface
    public void playTrack(String audioPath, String title, String artist) {
        playTrack(audioPath, title, artist, "");
    }

    @JavascriptInterface
    public void playTrack(String audioPath, String title, String artist, String coverPath) {
        mainHandler.post(() -> {
            MusicService service = activity.getMusicService();
            if (service != null) {
                service.play(audioPath, title, artist, coverPath);
            } else {
                showToast("Serviço de áudio inicializando, tente novamente.");
            }
        });
    }

    @JavascriptInterface
    public void pauseTrack() {
        mainHandler.post(() -> {
            MusicService service = activity.getMusicService();
            if (service != null) {
                service.pause();
            }
        });
    }

    @JavascriptInterface
    public void resumeTrack() {
        mainHandler.post(() -> {
            MusicService service = activity.getMusicService();
            if (service != null) {
                service.resume();
            }
        });
    }

    @JavascriptInterface
    public void seekTrack(int posMs) {
        mainHandler.post(() -> {
            MusicService service = activity.getMusicService();
            if (service != null) {
                service.seekTo(posMs);
            }
        });
    }

    @JavascriptInterface
    public void pickLocalAudio() {
        pickLocalAudio("downloads");
    }

    @JavascriptInterface
    public void pickLocalAudio(String targetPlaylistId) {
        mainHandler.post(() -> activity.openAudioPicker(targetPlaylistId));
    }

    @JavascriptInterface
    public void showToast(String message) {
        mainHandler.post(() -> Toast.makeText(activity, message, Toast.LENGTH_SHORT).show());
    }

    @JavascriptInterface
    public void deleteTrackFile(String trackId) {
        try {
            File dir = new File(activity.getFilesDir(), "downloads");
            if (dir.exists()) {
                File[] files = dir.listFiles((d, name) -> name.startsWith(trackId + "."));
                if (files != null) {
                    for (File f : files) f.delete();
                }
            }
            File coverDir = new File(activity.getFilesDir(), "covers");
            if (coverDir.exists()) {
                File[] covers = coverDir.listFiles((d, name) -> name.startsWith(trackId + "."));
                if (covers != null) {
                    for (File c : covers) c.delete();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @JavascriptInterface
    public void downloadAudioLink(String rawUrl) {
        downloadAudioLink(rawUrl, "downloads");
    }

    @JavascriptInterface
    public void downloadAudioLink(String rawUrl, String targetPlaylistId) {
        showToast("Baixando música para Download...");

        new Thread(() -> {
            String errorDetail = null;
            try {
                ensureEngineInitialized(activity);

                String cleanUrl = resolveAndCleanUrl(rawUrl);
                if (cleanUrl.isEmpty()) {
                    throw new Exception("Link ou termo inválido.");
                }

                File dir = new File(activity.getFilesDir(), "downloads");
                if (!dir.exists()) dir.mkdirs();

                File coversDir = new File(activity.getFilesDir(), "covers");
                if (!coversDir.exists()) coversDir.mkdirs();

                String trackId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                String outTemplate = new File(dir, trackId + ".%(ext)s").getAbsolutePath();

                // Tentativa 1: baixar e converter para MP3 em chamada única com info JSON
                try {
                    com.yausername.youtubedl_android.YoutubeDLRequest request =
                            new com.yausername.youtubedl_android.YoutubeDLRequest(cleanUrl);
                    request.addOption("-x");
                    request.addOption("--audio-format", "mp3");
                    request.addOption("--audio-quality", "0");
                    request.addOption("--no-playlist");
                    request.addOption("--write-info-json");
                    request.addOption("-o", outTemplate);
                    com.yausername.youtubedl_android.YoutubeDL.getInstance().execute(request);
                } catch (Exception execErr) {
                    execErr.printStackTrace();
                    errorDetail = execErr.getMessage();
                }

                File finalFile = findDownloadedAudioFile(dir, trackId);

                // Tentativa 2 (Fallback resiliente): baixa o melhor áudio nativo sem exigir transcodificação ffmpeg
                if (finalFile == null) {
                    try {
                        com.yausername.youtubedl_android.YoutubeDLRequest fallback =
                                new com.yausername.youtubedl_android.YoutubeDLRequest(cleanUrl);
                        fallback.addOption("-f", "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio/best");
                        fallback.addOption("--no-playlist");
                        fallback.addOption("--write-info-json");
                        fallback.addOption("-o", outTemplate);
                        com.yausername.youtubedl_android.YoutubeDL.getInstance().execute(fallback);
                        finalFile = findDownloadedAudioFile(dir, trackId);
                    } catch (Exception fbErr) {
                        fbErr.printStackTrace();
                        if (errorDetail == null) errorDetail = fbErr.getMessage();
                    }
                }

                // Extrai metadados do .info.json gerado (sem precisar de segunda chamada de rede!)
                String title = "Música Baixada";
                String artist = "SpotyLink";
                String duration = "";
                String thumbUrl = "";

                File infoJsonFile = findInfoJsonFile(dir, trackId);
                if (infoJsonFile != null && infoJsonFile.exists()) {
                    try {
                        FileInputStream fis = new FileInputStream(infoJsonFile);
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
                        fis.close();

                        JSONObject info = new JSONObject(baos.toString("UTF-8"));
                        String t = info.optString("title", "").trim();
                        if (!t.isEmpty()) title = t;

                        String up = info.optString("artist", "").trim();
                        if (up.isEmpty()) up = info.optString("uploader", "").trim();
                        if (up.isEmpty()) up = info.optString("channel", "").trim();
                        if (!up.isEmpty()) artist = up;

                        double durSecs = info.optDouble("duration", 0);
                        if (durSecs > 0) duration = formatDurationSecs(durSecs);

                        thumbUrl = info.optString("thumbnail", "").trim();
                        if (thumbUrl.isEmpty() && info.has("thumbnails")) {
                            JSONArray thumbs = info.optJSONArray("thumbnails");
                            if (thumbs != null && thumbs.length() > 0) {
                                thumbUrl = thumbs.getJSONObject(thumbs.length() - 1).optString("url", "").trim();
                            }
                        }
                    } catch (Exception ignored) {}
                    infoJsonFile.delete();
                }

                if (finalFile == null || !finalFile.exists() || finalFile.length() == 0) {
                    throw new Exception(errorDetail != null ? errorDetail : "Não foi possível salvar o arquivo de áudio.");
                }

                // Complementa título/artista/duração via MediaMetadataRetriever nativo
                try {
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    mmr.setDataSource(finalFile.getAbsolutePath());
                    if ("Música Baixada".equals(title)) {
                        String mt = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                        if (mt != null && !mt.trim().isEmpty()) title = mt.trim();
                    }
                    if ("SpotyLink".equals(artist)) {
                        String ma = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                        if (ma != null && !ma.trim().isEmpty()) artist = ma.trim();
                    }
                    if (duration.isEmpty()) {
                        String md = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (md != null && !md.trim().isEmpty()) {
                            duration = formatDurationMs(Long.parseLong(md.trim()));
                        }
                    }
                    mmr.release();
                } catch (Exception ignored) {}

                // Baixa capa offline se disponível
                String savedCoverPath = "";
                if (!thumbUrl.isEmpty()) {
                    savedCoverPath = downloadCoverImage(thumbUrl, new File(coversDir, trackId + ".jpg"));
                }

                JSONObject trackObj = new JSONObject();
                trackObj.put("id", trackId);
                trackObj.put("title", title);
                trackObj.put("artist", artist);
                trackObj.put("duration", duration);
                trackObj.put("audioPath", finalFile.getAbsolutePath());
                trackObj.put("coverPath", savedCoverPath);
                trackObj.put("addedAt", System.currentTimeMillis());

                // Salva IMEDIATAMENTE no library.json no lado Java para nunca perder a música
                JSONObject updatedLib = addTrackToLibrary(activity, trackObj, targetPlaylistId);

                showToast("✓ Salva em Download: " + title);
                notifyDownloadFinished(true, trackObj, updatedLib, "");

            } catch (Exception e) {
                e.printStackTrace();
                String msg = (e.getMessage() != null && !e.getMessage().isEmpty())
                        ? e.getMessage()
                        : "Não foi possível baixar este link.";
                if (msg.length() > 160) msg = msg.substring(0, 160) + "...";
                showToast("Erro no download: " + msg);
                notifyDownloadFinished(false, null, null, msg);
            }
        }).start();
    }

    private File findDownloadedAudioFile(File dir, String trackId) {
        File mp3 = new File(dir, trackId + ".mp3");
        if (mp3.exists() && mp3.length() > 0) return mp3;

        File[] matching = dir.listFiles((d, name) -> name.startsWith(trackId + "."));
        if (matching != null) {
            for (File f : matching) {
                if (f.isFile() && f.length() > 0 && isAudioExtension(f.getName())) {
                    return f;
                }
            }
        }
        return null;
    }

    private File findInfoJsonFile(File dir, String trackId) {
        File direct = new File(dir, trackId + ".info.json");
        if (direct.exists()) return direct;
        File[] matching = dir.listFiles((d, name) -> name.startsWith(trackId) && name.endsWith(".info.json"));
        return (matching != null && matching.length > 0) ? matching[0] : null;
    }

    private String downloadCoverImage(String thumbUrl, File dest) {
        try {
            Request req = new Request.Builder()
                    .url(thumbUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    byte[] bytes = resp.body().bytes();
                    if (bytes.length > 100) {
                        FileOutputStream fos = new FileOutputStream(dest);
                        fos.write(bytes);
                        fos.flush();
                        fos.close();
                        return dest.getAbsolutePath();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    public void notifyDownloadFinished(boolean success, JSONObject trackObj, JSONObject updatedLib, String errorMsg) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("success", success);
            if (trackObj != null) payload.put("track", trackObj);
            if (updatedLib != null) payload.put("library", updatedLib);
            if (errorMsg != null) payload.put("error", errorMsg);

            String b64 = Base64.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            mainHandler.post(() -> {
                if (activity.getWebView() != null) {
                    activity.getWebView().evaluateJavascript(
                            "javascript:if(window.onNativeDownloadCompleteBase64){window.onNativeDownloadCompleteBase64('" + b64 + "');}",
                            null);
                }
            });
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @JavascriptInterface
    public void searchOnline(String query) {
        searchOnline(query, "youtube");
    }

    @JavascriptInterface
    public void searchOnline(String query, String source) {
        new Thread(() -> {
            try {
                ensureEngineInitialized(activity);

                String cleanQuery = (query != null) ? query.trim() : "";
                if (cleanQuery.isEmpty()) {
                    sendSearchResults(new JSONArray());
                    return;
                }

                String prefix = "soundcloud".equalsIgnoreCase(source) ? "scsearch8:" : "ytsearch8:";
                if (cleanQuery.toLowerCase(Locale.ROOT).startsWith("sc:")
                        || cleanQuery.toLowerCase(Locale.ROOT).startsWith("soundcloud:")) {
                    prefix = "scsearch8:";
                    cleanQuery = cleanQuery.replaceFirst("^(?i)(sc:|soundcloud:)", "").trim();
                } else if (cleanQuery.toLowerCase(Locale.ROOT).startsWith("yt:")
                        || cleanQuery.toLowerCase(Locale.ROOT).startsWith("youtube:")) {
                    prefix = "ytsearch8:";
                    cleanQuery = cleanQuery.replaceFirst("^(?i)(yt:|youtube:)", "").trim();
                }

                com.yausername.youtubedl_android.YoutubeDLRequest request =
                        new com.yausername.youtubedl_android.YoutubeDLRequest(prefix + cleanQuery);
                request.addOption("--dump-json");
                request.addOption("--flat-playlist");

                com.yausername.youtubedl_android.YoutubeDLResponse response =
                        com.yausername.youtubedl_android.YoutubeDL.getInstance().execute(request);

                String out = response.getOut();
                JSONArray results = new JSONArray();
                if (out != null && !out.isEmpty()) {
                    String[] lines = out.split("\n");
                    for (String line : lines) {
                        line = line.trim();
                        if (line.isEmpty()) continue;
                        try {
                            JSONObject obj = new JSONObject(line);
                            JSONObject item = new JSONObject();

                            item.put("title", obj.optString("title", "Música"));

                            String uploader = obj.optString("uploader", "").trim();
                            if (uploader.isEmpty()) uploader = obj.optString("channel", "").trim();
                            if (uploader.isEmpty()) uploader = "Artista";
                            item.put("uploader", uploader);

                            String durationStr = obj.optString("duration_string", "").trim();
                            if (durationStr.isEmpty() && obj.has("duration")) {
                                durationStr = formatDurationSecs(obj.optDouble("duration", 0));
                            }
                            item.put("duration", durationStr);

                            // Prioriza webpage_url (essencial para SoundCloud scsearch que coloca api.soundcloud em "url")
                            String webUrl = obj.optString("webpage_url", "").trim();
                            if (webUrl.isEmpty() || !webUrl.startsWith("http")) {
                                webUrl = obj.optString("url", "").trim();
                            }
                            if (webUrl.isEmpty() && obj.has("id")) {
                                webUrl = "https://www.youtube.com/watch?v=" + obj.optString("id");
                            }
                            item.put("url", webUrl);

                            String thumb = obj.optString("thumbnail", "").trim();
                            if (thumb.isEmpty() && obj.has("thumbnails")) {
                                JSONArray thumbs = obj.optJSONArray("thumbnails");
                                if (thumbs != null && thumbs.length() > 0) {
                                    thumb = thumbs.getJSONObject(thumbs.length() - 1).optString("url", "").trim();
                                }
                            }
                            item.put("thumbnail", thumb);
                            item.put("source", prefix.startsWith("sc") ? "SoundCloud" : "YouTube");

                            results.put(item);
                        } catch (Exception ignored) {}
                    }
                }

                sendSearchResults(results);
            } catch (Exception e) {
                e.printStackTrace();
                showToast("Erro na pesquisa: " + (e.getMessage() != null ? e.getMessage() : "tente novamente"));
                sendSearchResults(new JSONArray());
            }
        }).start();
    }

    private void sendSearchResults(JSONArray results) {
        String b64 = Base64.encodeToString(results.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        mainHandler.post(() -> {
            if (activity.getWebView() != null) {
                activity.getWebView().evaluateJavascript(
                        "javascript:if(window.onSearchResultsBase64){window.onSearchResultsBase64('" + b64 + "');}",
                        null);
            }
        });
    }

    @JavascriptInterface
    public void streamTrack(String rawUrl, String title, String artist, String coverUrl) {
        showToast("Carregando áudio online...");
        new Thread(() -> {
            try {
                ensureEngineInitialized(activity);

                String cleanUrl = resolveAndCleanUrl(rawUrl);
                com.yausername.youtubedl_android.YoutubeDLRequest request =
                        new com.yausername.youtubedl_android.YoutubeDLRequest(cleanUrl);
                request.addOption("-g");
                request.addOption("-f", "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio/best");
                request.addOption("--no-playlist");

                com.yausername.youtubedl_android.YoutubeDLResponse response =
                        com.yausername.youtubedl_android.YoutubeDL.getInstance().execute(request);

                String streamUrl = response.getOut();
                if (streamUrl != null) {
                    streamUrl = streamUrl.trim();
                    if (streamUrl.contains("\n")) {
                        streamUrl = streamUrl.split("\n")[0].trim();
                    }
                }

                if (streamUrl != null && !streamUrl.isEmpty()) {
                    final String finalStreamUrl = streamUrl;
                    JSONObject payload = new JSONObject();
                    payload.put("title", title != null ? title : "Música Online");
                    payload.put("artist", artist != null ? artist : "Streaming");
                    payload.put("cover", coverUrl != null ? coverUrl : "");
                    String b64 = Base64.encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);

                    mainHandler.post(() -> {
                        MusicService service = activity.getMusicService();
                        if (service != null) {
                            service.play(finalStreamUrl, title, artist, "");
                        }
                        if (activity.getWebView() != null) {
                            activity.getWebView().evaluateJavascript(
                                    "javascript:if(window.onNativeStreamStartedBase64){window.onNativeStreamStartedBase64('" + b64 + "');}",
                                    null);
                        }
                    });
                } else {
                    showToast("Não foi possível carregar áudio para streaming.");
                }
            } catch (Exception e) {
                e.printStackTrace();
                showToast("Erro ao iniciar áudio online: " + (e.getMessage() != null ? e.getMessage() : "indisponível"));
            }
        }).start();
    }

    @JavascriptInterface
    public String getClipboard() {
        try {
            android.content.ClipboardManager clipboard = (android.content.ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (clipboard != null && clipboard.hasPrimaryClip() && clipboard.getPrimaryClip().getItemCount() > 0) {
                CharSequence text = clipboard.getPrimaryClip().getItemAt(0).getText();
                if (text != null) return text.toString();
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String resolveAndCleanUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        Matcher m = Pattern.compile("https?://\\S+").matcher(s);
        if (m.find()) {
            s = m.group(0).replaceAll("[.,;!?)\\]}\"']+$", "");
        } else {
            return "ytsearch1:" + s;
        }

        // Resolve links do Spotify para busca automática
        if (s.contains("open.spotify.com/track/")) {
            String resolved = resolveSpotifyTrackTitle(s);
            if (!resolved.isEmpty()) {
                return "ytsearch1:" + resolved;
            }
        }

        // Limpeza de URLs do YouTube
        if (s.contains("youtube.com") || s.contains("youtu.be")) {
            s = s.replaceAll("m\\.youtube\\.com", "youtube.com");
            s = s.replaceAll("youtube\\.com/shorts/", "youtube.com/watch?v=");
            s = s.replaceAll("[?&]si=[^&]+", "");
            s = s.replaceAll("[?&]list=[^&]+", "");
            s = s.replaceAll("[?&]index=[^&]+", "");
            s = s.replaceAll("[?&]feature=[^&]+", "");
        }

        // Limpeza de URLs do SoundCloud (preserva apenas token secreto se houver)
        if (s.contains("soundcloud.com")) {
            s = s.replaceAll("m\\.soundcloud\\.com", "soundcloud.com");
            if (s.contains("?")) {
                Matcher sec = Pattern.compile("secret_token=[^&]+").matcher(s);
                String base = s.substring(0, s.indexOf('?'));
                if (sec.find()) {
                    s = base + "?" + sec.group(0);
                } else {
                    s = base;
                }
            }
        }

        return s;
    }

    private String resolveSpotifyTrackTitle(String spotifyUrl) {
        try {
            Request req = new Request.Builder()
                    .url(spotifyUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .build();
            try (Response resp = httpClient.newCall(req).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    String html = resp.body().string();
                    Matcher m = Pattern.compile("<title>(.*?)</title>", Pattern.DOTALL).matcher(html);
                    if (m.find()) {
                        String pageTitle = m.group(1)
                                .replace(" | Spotify", "")
                                .replace(" - song and lyrics by ", " ")
                                .replace(" - song by ", " ")
                                .trim();
                        if (!pageTitle.isEmpty() && !pageTitle.equalsIgnoreCase("Spotify")) {
                            return pageTitle;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}

        try {
            Request oreq = new Request.Builder()
                    .url("https://open.spotify.com/oembed?url=" + spotifyUrl)
                    .header("User-Agent", "Mozilla/5.0")
                    .build();
            try (Response resp = httpClient.newCall(oreq).execute()) {
                if (resp.isSuccessful() && resp.body() != null) {
                    JSONObject obj = new JSONObject(resp.body().string());
                    return obj.optString("title", "").trim();
                }
            }
        } catch (Exception ignored) {}
        return "";
    }
}
