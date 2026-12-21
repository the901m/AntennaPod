package de.danoeh.antennapod.transcription;

import android.content.Context;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

import de.danoeh.antennapod.model.feed.Transcript;
import de.danoeh.antennapod.model.feed.TranscriptSegment;
import de.danoeh.antennapod.net.common.AntennapodHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okio.BufferedSink;
import okio.BufferedSource;
import okio.Okio;

/**
 * Downloads and stores tinyasr model files, keeps a loaded tinyasr model in RAM
 * and stores finished AI transcripts.
 */
public final class ModelManager {
    public interface DownloadListener {
        void onProgress(int percent, String message);

        void onFinished(@Nullable Exception error);
    }

    private static final Object IO_LOCK = new Object();
    private static final Object NATIVE_LOCK = new Object();

    private static String loadedPackId = null;
    private static long loadedModelsPtr = 0;
    private static long loadedLidPtr = 0;

    private ModelManager() {
    }

    public static File getStorageDir(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) {
            base = context.getFilesDir();
        }
        return new File(base, "tinyasr");
    }

    public static File getTranscriptDir(Context context) {
        return new File(getStorageDir(context), "transcripts");
    }

    public static File getTranscriptFile(Context context, long mediaId) {
        return new File(getTranscriptDir(context), mediaId + ".json");
    }

    public static File getPackFile(Context context, String packId) {
        return new File(getStorageDir(context), packId + ".tzf");
    }

    public static File getVadFile(Context context) {
        return new File(getStorageDir(context), ModelCatalog.VAD_FILE_NAME.replace(".gz", ""));
    }

    public static File getLidFile(Context context) {
        return new File(getStorageDir(context), ModelCatalog.LID_FILE_NAME.replace(".gz", ""));
    }

    /**
     * Reads the whole file into memory. Unlike java.nio.file.Files.readAllBytes
     * (which needs API 26+), this works on every supported Android version.
     */
    private static byte[] readAllBytes(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            long size = file.length();
            if (size > 0 && size <= Integer.MAX_VALUE) {
                byte[] data = new byte[(int) size];
                int filled = 0;
                while (filled < data.length) {
                    int read = in.read(data, filled, data.length - filled);
                    if (read < 0) {
                        byte[] exact = new byte[filled];
                        System.arraycopy(data, 0, exact, 0, filled);
                        return exact;
                    }
                    filled += read;
                }
                return data;
            }
            // Unknown or oversized: fall back to buffered reading
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    public static List<String> getDownloadedPackIds(Context context) {
        List<String> ids = new ArrayList<>();
        for (ModelCatalog.LanguagePack pack : ModelCatalog.getPacks()) {
            if (isPackDownloaded(context, pack.id)) {
                ids.add(pack.id);
            }
        }
        return ids;
    }

    public static boolean isPackDownloaded(Context context, String packId) {
        return getPackFile(context, packId).exists();
    }

    public static boolean isVadDownloaded(Context context) {
        return getVadFile(context).exists();
    }

    public static boolean isLidDownloaded(Context context) {
        return getLidFile(context).exists();
    }

    public static long getUsedBytes(Context context) {
        File dir = getStorageDir(context);
        long size = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile()) {
                    size += file.length();
                }
            }
        }
        return size;
    }

    public static void deletePack(Context context, String packId) {
        synchronized (IO_LOCK) {
            //noinspection ResultOfMethodCallIgnored
            getPackFile(context, packId).delete();
        }
    }

    public static void deleteTranscript(Context context, long mediaId) {
        synchronized (IO_LOCK) {
            //noinspection ResultOfMethodCallIgnored
            getTranscriptFile(context, mediaId).delete();
        }
    }

    public static void deleteAllModels(Context context) {
        synchronized (IO_LOCK) {
            File[] files = getStorageDir(context).listFiles();
            if (files != null) {
                for (File file : files) {
                    String name = file.getName();
                    boolean isModel = file.isFile() && (name.endsWith(".tzf")
                            || name.equals("silero_vad.onnx") || name.equals("tinylid.bin"));
                    if (isModel) {
                        //noinspection ResultOfMethodCallIgnored
                        file.delete();
                    }
                }
            }
        }
    }

    /**
     * Downloads the given language pack (a .tzf.gz file) and unpacks it.
     * Blocks the calling thread.
     */
    public static void downloadPack(Context context, String packId, @Nullable DownloadListener listener) {
        ModelCatalog.LanguagePack pack = ModelCatalog.getPack(packId);
        if (pack == null) {
            notifyFinished(listener, new IOException("Unknown language pack " + packId));
            return;
        }
        downloadFile(context, ModelCatalog.packUrl(packId + ".tzf.gz"),
                getPackFile(context, packId), true,
                percent -> notifyProgress(listener, percent, pack.getDisplayName()), listener);
    }

    public static void downloadVad(Context context, @Nullable DownloadListener listener) {
        downloadFile(context, ModelCatalog.packUrl(ModelCatalog.VAD_FILE_NAME),
                getVadFile(context), true,
                percent -> notifyProgress(listener, percent, "Silero VAD"), listener);
    }

    public static void downloadLid(Context context, @Nullable DownloadListener listener) {
        downloadFile(context, ModelCatalog.packUrl(ModelCatalog.LID_FILE_NAME),
                getLidFile(context), true,
                percent -> notifyProgress(listener, percent, "tinylid"), listener);
    }

    /**
     * Downloads the small auxiliary models (voice activity detection and language
     * identification) that are needed in addition to a language pack, so that the
     * first transcription does not have to download anything anymore.
     * Best-effort: errors are ignored because preflight downloads missing
     * components again when they are actually needed.
     */
    public static void ensureAuxModels(Context context) {
        try {
            downloadVad(context, null);
        } catch (Exception ignored) {
            // Best-effort: preflight downloads missing components again when needed
        }
        try {
            downloadLid(context, null);
        } catch (Exception ignored) {
            // Best-effort: preflight downloads missing components again when needed
        }
    }

    private static void notifyProgress(DownloadListener listener, int percent, String name) {
        if (listener != null) {
            listener.onProgress(percent, name);
        }
    }

    private static void notifyFinished(DownloadListener listener, Exception error) {
        if (listener != null) {
            listener.onFinished(error);
        }
    }

    private interface ProgressCallback {
        void onProgress(int percent);
    }

    /**
     * Downloads a file (optionally gzipped) to the destination, via a temporary file.
     * Blocks the calling thread.
     */
    private static void downloadFile(Context context, String url, File destination, boolean gunzip,
                                     ProgressCallback progressCallback, @Nullable DownloadListener listener) {
        synchronized (IO_LOCK) {
            Response response = null;
            try {
                if (destination.exists()) {
                    progressCallback.onProgress(100);
                    notifyFinished(listener, null);
                    return;
                }
                Request request = new Request.Builder().url(url).build();
                response = AntennapodHttpClient.getHttpClient().newCall(request).execute();
                if (!response.isSuccessful() || response.body() == null) {
                    throw new IOException("Download failed: " + response.code() + " " + response.message());
                }
                //noinspection ConstantConditions
                BufferedSource source = Okio.buffer(response.body().source());
                long total = response.body().contentLength();
                AtomicLong counted = new AtomicLong();
                InputStream rawStream = new FilterInputStream(source.inputStream()) {
                    @Override
                    public int read(byte[] buffer, int off, int len) throws IOException {
                        int n = super.read(buffer, off, len);
                        if (n > 0) {
                            counted.addAndGet(n);
                        }
                        return n;
                    }
                };
                InputStream stream = gunzip ? new java.util.zip.GZIPInputStream(rawStream, 1 << 16)
                        : rawStream;
                File tempFile = new File(destination.getParentFile(), destination.getName() + ".part");
                //noinspection ResultOfMethodCallIgnored
                tempFile.getParentFile().mkdirs();
                try (BufferedSink sink = Okio.buffer(Okio.sink(tempFile));
                        BufferedSource body = Okio.buffer(Okio.source(stream))) {
                    byte[] buffer = new byte[1 << 16];
                    long written = 0;
                    int lastPercent = -1;
                    int read;
                    while ((read = body.read(buffer)) > 0) {
                        sink.write(buffer, 0, read);
                        written += read;
                        if (total > 0) {
                            int percent = (int) Math.min(99, counted.get() * 100 / total);
                            if (percent > lastPercent) {
                                lastPercent = percent;
                                progressCallback.onProgress(percent);
                            }
                        }
                    }
                }
                if (total > 0) {
                    progressCallback.onProgress(100);
                }
                if (!tempFile.renameTo(destination)) {
                    throw new IOException("Could not move downloaded model into place");
                }
                notifyFinished(listener, null);
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                new File(destination.getParentFile(), destination.getName() + ".part").delete();
                notifyFinished(listener, e);
            } finally {
                if (response != null) {
                    response.close();
                }
            }
        }
    }

    /**
     * Returns a loaded tinyasr models instance for the given pack. Blocks while loading.
     * The returned pointer is owned by this manager; do not free it.
     */
    public static long getModels(Context context, String packId) throws IOException {
        synchronized (NATIVE_LOCK) {
            if (loadedModelsPtr != 0 && packId.equals(loadedPackId)) {
                return loadedModelsPtr;
            }
            releaseModelsLocked();
            byte[] asr = readAllBytes(getPackFile(context, packId));
            byte[] vad = readAllBytes(getVadFile(context));
            long models = TinyasrNative.loadModels(asr, vad);
            TinyasrNative.setThreads(models,
                    Math.min(4, Runtime.getRuntime().availableProcessors()));
            loadedModelsPtr = models;
            loadedPackId = packId;
            return models;
        }
    }

    /**
     * Runs spoken language identification on the given audio.
     *
     * @return The detected language code, or null.
     */
    @Nullable
    public static String detectLanguage(Context context, float[] audio, int length) {
        synchronized (NATIVE_LOCK) {
            try {
                if (loadedLidPtr == 0) {
                    byte[] lid = readAllBytes(getLidFile(context));
                    loadedLidPtr = TinyasrNative.lidLoad(lid);
                }
                if (loadedLidPtr == 0) {
                    return null;
                }
                return TinyasrNative.lidPredict(loadedLidPtr, audio, length, TinyasrNative.SAMPLE_RATE);
            } catch (Exception e) {
                return null;
            }
        }
    }

    /**
     * Frees the currently loaded native models. Must not be called while a transcription runs.
     */
    public static void releaseModels() {
        synchronized (NATIVE_LOCK) {
            releaseModelsLocked();
        }
    }

    private static void releaseModelsLocked() {
        if (loadedModelsPtr != 0) {
            TinyasrNative.modelsFree(loadedModelsPtr);
            loadedModelsPtr = 0;
        }
        if (loadedLidPtr != 0) {
            TinyasrNative.lidFree(loadedLidPtr);
            loadedLidPtr = 0;
        }
        loadedPackId = null;
    }

    /**
     * Finds the downloaded pack that covers the given language, preferring smaller packs.
     */
    @Nullable
    public static String findDownloadedPackForLanguage(Context context, String language) {
        if (language == null) {
            return null;
        }
        String found = null;
        int foundSize = Integer.MAX_VALUE;
        for (String id : getDownloadedPackIds(context)) {
            ModelCatalog.LanguagePack pack = ModelCatalog.getPack(id);
            if (pack != null && pack.covers(language) && pack.languages.length < foundSize) {
                found = id;
                foundSize = pack.languages.length;
            }
        }
        return found;
    }

    public static void saveTranscript(Context context, long mediaId, Transcript transcript) {
        try {
            JSONArray segments = new JSONArray();
            for (int i = 0; i < transcript.getSegmentCount(); i++) {
                TranscriptSegment segment = transcript.getSegmentAt(i);
                JSONObject json = new JSONObject();
                json.put("s", segment.getStartTime());
                json.put("e", segment.getEndTime());
                json.put("w", segment.getWords());
                segments.put(json);
            }
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("segments", segments);
            File file = getTranscriptFile(context, mediaId);
            //noinspection ResultOfMethodCallIgnored
            file.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(root.toString().getBytes("UTF-8"));
            }
        } catch (Exception e) {
            // Transcripts are a cache; ignore persistence problems
        }
    }

    @Nullable
    public static Transcript loadTranscript(Context context, long mediaId) {
        File file = getTranscriptFile(context, mediaId);
        if (!file.exists()) {
            return null;
        }
        try {
            // InputStream.readAllBytes() would need API 33+, so use our own implementation
            String content = new String(readAllBytes(file), "UTF-8");
            JSONObject root = new JSONObject(content);
            JSONArray segments = root.getJSONArray("segments");
            Transcript transcript = new Transcript();
            for (int i = 0; i < segments.length(); i++) {
                JSONObject json = segments.getJSONObject(i);
                transcript.addSegment(new TranscriptSegment(json.getLong("s"), json.getLong("e"),
                        json.getString("w"), null));
            }
            // The transcript adapter crashes with a NullPointerException
            // if the speakers set is never initialized.
            transcript.setSpeakers(new HashSet<String>());
            return transcript;
        } catch (Exception e) {
            return null;
        }
    }

    public static String formatMegabytes(long bytes) {
        return String.format(Locale.getDefault(), "%.1f MB", bytes / 1024.0 / 1024.0);
    }
}
