package de.danoeh.antennapod.transcription;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.model.feed.Transcript;
import de.danoeh.antennapod.model.feed.TranscriptSegment;

/**
 * Runs local speech recognition with tinyasr for the currently played or a selected episode.
 * Live mode streams from the current playback position (like Telegram's live captions);
 * full mode transcribes the whole episode at maximum speed with the
 * higher-accuracy second pass.
 */
public final class TranscriptionEngine {
    public static final int MODE_LIVE = 0;
    public static final int MODE_FULL = 1;

    private static final long LOOKAHEAD_MS = 3000;
    private static final long FREE_RUN_AFTER_IDLE_MS = 4000;
    private static final int CHUNK_SAMPLES = 8000; // 0.5 s
    private static final int LIVE_EVENT_THROTTLE_MS = 250;
    private static final long DETECTION_MS = 8000;
    private static final int MAX_PIECES_PER_TICK = 4096;

    private static volatile TranscriptionEngine instance;

    private final Context applicationContext;
    private final HandlerThread workerThread;
    private final Handler worker;
    private final Object runLock = new Object();
    private final float[] feedBuffer = new float[CHUNK_SAMPLES * 4];

    @Nullable
    private Run run = null;

    private static class Run {
        final FeedMedia media;
        int mode;
        volatile boolean cancelled = false;
        boolean done = false;
        long startMs;                 // File position where decoding started
        String source;                // Local file path or stream URL
        volatile long positionMs = 0; // Last reported playback position
        volatile long lastPositionUpdate = 0;
        long fedUntilMs;
        boolean decoderEos = false;
        PcmDecoder decoder = null;
        long sessionPtr = 0;
        String packId;
        String langs;
        final List<TranscriptSegment> segments = new ArrayList<>();
        String partial = "";
        long lastProgressPost = 0;
        long filePtr = 0;
        boolean fileFinished = false;
        long lastPersistAt = 0;

        Run(FeedMedia media, int mode, long startMs) {
            this.media = media;
            this.mode = mode;
            this.startMs = startMs;
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Run current;
            synchronized (runLock) {
                current = run;
            }
            if (current == null || current.cancelled) {
                return;
            }
            try {
                if (current.mode == MODE_LIVE) {
                    tickLive(current);
                } else {
                    tickFull(current);
                }
            } catch (Exception e) {
                cleanup(current);
                synchronized (runLock) {
                    if (run == current) {
                        run = null;
                    }
                }
                post(current, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                        e.getMessage() == null ? "Transcription failed" : e.getMessage(), null, null);
            }
        }
    };

    public static TranscriptionEngine getInstance(Context context) {
        if (instance == null) {
            synchronized (TranscriptionEngine.class) {
                if (instance == null) {
                    instance = new TranscriptionEngine(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private TranscriptionEngine(Context context) {
        this.applicationContext = context;
        workerThread = new HandlerThread("TranscriptionEngine");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    public boolean isActiveFor(long mediaId) {
        synchronized (runLock) {
            return run != null && !run.cancelled && !run.done && run.media.getId() == mediaId;
        }
    }

    /**
     * Whether any transcription is currently running.
     */
    public boolean isBusy() {
        synchronized (runLock) {
            return run != null && !run.cancelled && !run.done;
        }
    }

    /**
     * Starts live transcription of the given media from the given position.
     */
    public void startLive(FeedMedia media, long positionMs) {
        startRun(media, MODE_LIVE, positionMs);
    }

    /**
     * Starts a full transcription of the given media from the beginning.
     */
    public void startFull(FeedMedia media) {
        startRun(media, MODE_FULL, 0);
    }

    private void startRun(FeedMedia media, int mode, long positionMs) {
        worker.removeCallbacks(tick);
        worker.post(() -> {
            synchronized (runLock) {
                if (run != null) {
                    cleanupLocked(run);
                    run = null;
                }
            }
            Run newRun = new Run(media, mode, positionMs);
            newRun.positionMs = positionMs;
            newRun.lastPositionUpdate = SystemClock.elapsedRealtime();
            if (preflight(newRun)) {
                synchronized (runLock) {
                    run = newRun;
                }
                worker.removeCallbacks(tick);
                worker.post(tick);
            }
        });
    }

    /**
     * Stops the live session and switches to transcribing the rest of the episode
     * at full speed with the more accurate second pass.
     */
    public void transcribeRest(long mediaId) {
        worker.post(() -> {
            Run current;
            synchronized (runLock) {
                current = run;
            }
            if (current == null || current.media.getId() != mediaId || current.cancelled) {
                return;
            }
            if (current.mode == MODE_FULL) {
                return;
            }
            if (current.sessionPtr != 0) {
                TinyasrNative.sessionFree(current.sessionPtr);
                current.sessionPtr = 0;
            }
            long modelsPtr;
            try {
                modelsPtr = ModelManager.getModels(applicationContext, current.packId);
            } catch (IOException e) {
                post(current, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                        "Language model was deleted while transcribing", null, null);
                return;
            }
            current.filePtr = TinyasrNative.fileNew(modelsPtr, current.langs);
            current.mode = MODE_FULL;
            current.partial = "";
            post(current, TranscriptUpdateEvent.STATUS_FULL, fullProgress(current), null, null, null, null);
        });
    }

    public void stop(long mediaId) {
        worker.post(() -> {
            Run current;
            synchronized (runLock) {
                current = run;
                if (current != null && current.media.getId() == mediaId) {
                    cleanupLocked(current);
                    run = null;
                }
            }
            if (current != null && current.media.getId() == mediaId) {
                post(current, TranscriptUpdateEvent.STATUS_DONE, 1, null, null, null,
                        buildTranscript(current));
            }
        });
    }

    /**
     * Reports the current playback position so that live transcription can follow it.
     */
    public void onPlaybackPosition(long mediaId, long positionMs) {
        Run current;
        synchronized (runLock) {
            current = run;
        }
        if (current != null && current.media.getId() == mediaId) {
            current.positionMs = positionMs;
            current.lastPositionUpdate = SystemClock.elapsedRealtime();
        }
    }

    private boolean preflight(Run newRun) {
        String localPath = newRun.media.getLocalFileUrl();
        if (localPath != null && new File(localPath).exists()) {
            newRun.source = localPath;
        } else {
            String streamUrl = newRun.media.getStreamUrl();
            if (streamUrl == null || streamUrl.isEmpty()) {
                post(newRun, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                        "The episode is not downloaded and has no stream URL", null, null);
                return false;
            }
            newRun.source = streamUrl;
        }

        if (!ModelManager.isVadDownloaded(applicationContext)) {
            post(newRun, TranscriptUpdateEvent.STATUS_DOWNLOADING, -1, null,
                    "Downloading voice activity model", null, null);
            ModelManager.downloadVad(applicationContext, null);
        }
        if (!ModelManager.isVadDownloaded(applicationContext)) {
            post(newRun, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                    "Could not download voice activity model", null, null);
            return false;
        }

        // Spoken language detection
        String language = null;
        if (TranscriptionPreferences.isAutoDetect()) {
            if (!ModelManager.isLidDownloaded(applicationContext)) {
                post(newRun, TranscriptUpdateEvent.STATUS_DOWNLOADING, -1, null,
                        "Downloading language identification model", null, null);
                ModelManager.downloadLid(applicationContext, null);
            }
            if (ModelManager.isLidDownloaded(applicationContext)) {
                language = detectSpokenLanguage(newRun.source, newRun.startMs);
            }
        }

        String packId = language != null
                ? ModelManager.findDownloadedPackForLanguage(applicationContext, language) : null;
        if (packId == null && language == null) {
            String feedLanguage = getFeedLanguage(newRun.media);
            packId = ModelManager.findDownloadedPackForLanguage(applicationContext, feedLanguage);
            if (packId == null) {
                String defaultPackId = TranscriptionPreferences.getDefaultPackId();
                if (defaultPackId != null && ModelManager.isPackDownloaded(applicationContext, defaultPackId)) {
                    packId = defaultPackId;
                } else {
                    List<String> downloaded = ModelManager.getDownloadedPackIds(applicationContext);
                    if (!downloaded.isEmpty()) {
                        packId = downloaded.get(0);
                    }
                }
            }
        }

        if (packId == null) {
            String suggested = language != null
                    ? bestPackId(language) : bestPackId(getFeedLanguage(newRun.media));
            post(newRun, TranscriptUpdateEvent.STATUS_NEEDS_MODEL, -1, null, null, suggested, null);
            return false;
        }

        post(newRun, TranscriptUpdateEvent.STATUS_LOADING_MODEL, -1, null,
                ModelCatalog.getPack(packId) != null ? ModelCatalog.getPack(packId).getDisplayName()
                        : packId, null, null);
        long modelsPtr;
        try {
            modelsPtr = ModelManager.getModels(applicationContext, packId);
        } catch (IOException e) {
            post(newRun, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                    "Could not load language model: " + e.getMessage(), null, null);
            return false;
        }
        newRun.packId = packId;
        newRun.langs = language;

        try {
            newRun.decoder = new PcmDecoder(applicationContext, newRun.source, newRun.startMs);
        } catch (IOException e) {
            post(newRun, TranscriptUpdateEvent.STATUS_ERROR, -1, null,
                    "Could not read the audio file: " + e.getMessage(), null, null);
            return false;
        }
        newRun.fedUntilMs = newRun.startMs;

        if (newRun.mode == MODE_LIVE) {
            newRun.sessionPtr = TinyasrNative.newSession(modelsPtr, language);
            post(newRun, TranscriptUpdateEvent.STATUS_LIVE, 0, null, null, null, null);
        } else {
            newRun.filePtr = TinyasrNative.fileNew(modelsPtr, language);
            post(newRun, TranscriptUpdateEvent.STATUS_FULL, 0, null, null, null, null);
        }
        return true;
    }

    @Nullable
    private String detectSpokenLanguage(String source, long startMs) {
        float[] audio = new float[(int) (DETECTION_MS / 1000 * PcmDecoder.TARGET_SAMPLE_RATE)];
        int length = 0;
        try (PcmDecoder decoder = new PcmDecoder(applicationContext, source, startMs)) {
            while (length < audio.length) {
                int n = decoder.readChunk(audio, length, audio.length - length);
                if (n <= 0) {
                    break;
                }
                length += n;
            }
        } catch (IOException e) {
            return null;
        }
        if (length < PcmDecoder.TARGET_SAMPLE_RATE) {
            return null; // Less than a second of audio is not enough
        }
        return ModelManager.detectLanguage(applicationContext, audio, length);
    }

    private void tickLive(Run current) throws IOException {
        long now = SystemClock.elapsedRealtime();
        long targetMs = current.positionMs + LOOKAHEAD_MS;
        boolean freeRun = now - current.lastPositionUpdate > FREE_RUN_AFTER_IDLE_MS;
        if (freeRun) {
            targetMs = Long.MAX_VALUE;
        }

        long lastEventPost = 0;
        while (!current.cancelled && !current.decoderEos && current.fedUntilMs < targetMs) {
            int n = current.decoder.readChunk(feedBuffer, 0, CHUNK_SAMPLES);
            if (n <= 0) {
                current.decoderEos = true;
                break;
            }
            String events = TinyasrNative.sessionPush(current.sessionPtr, feedBuffer, n);
            current.fedUntilMs = current.startMs + current.decoder.getOutputPositionMs();
            handleSessionEvents(current, events, current.startMs);
            long now2 = SystemClock.elapsedRealtime();
            if (now2 - lastEventPost > LIVE_EVENT_THROTTLE_MS) {
                lastEventPost = now2;
                post(current, TranscriptUpdateEvent.STATUS_LIVE, -1, current.partial,
                        null, null, buildTranscript(current));
            }
        }

        if (current.cancelled) {
            cleanup(current);
            synchronized (runLock) {
                if (run == current) {
                    run = null;
                }
            }
            return;
        }

        if (current.decoderEos) {
            String events = TinyasrNative.sessionFinish(current.sessionPtr);
            handleSessionEvents(current, events, current.startMs);
            current.partial = "";
            finishRun(current);
            return;
        }
        worker.postDelayed(tick, 250);
    }

    private void tickFull(Run current) throws IOException {
        if (current.cancelled) {
            cleanup(current);
            synchronized (runLock) {
                if (run == current) {
                    run = null;
                }
            }
            return;
        }
        int n = current.decoder.readChunk(feedBuffer, 0, feedBuffer.length);
        if (n > 0) {
            TinyasrNative.filePush(current.filePtr, feedBuffer, n);
            current.fedUntilMs = current.startMs + current.decoder.getOutputPositionMs();
        }
        drainFilePieces(current);
        if (n <= 0) {
            if (!current.fileFinished) {
                current.fileFinished = true;
                TinyasrNative.fileFinish(current.filePtr);
                drainFilePieces(current);
            }
            finishRun(current);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - current.lastProgressPost > 500) {
            current.lastProgressPost = now;
            post(current, TranscriptUpdateEvent.STATUS_FULL, fullProgress(current), null,
                    null, null, buildTranscript(current));
            if (now - current.lastPersistAt > 15000 && !current.segments.isEmpty()) {
                current.lastPersistAt = now;
                ModelManager.saveTranscript(applicationContext, current.media.getId(),
                        buildTranscript(current));
            }
        }
        worker.postDelayed(tick, 30);
    }

    /**
     * Reads the finished pieces of the full-context pass and turns them into segments.
     */
    private void drainFilePieces(Run current) {
        int pieces = 0;
        while (!current.cancelled && pieces++ < MAX_PIECES_PER_TICK) {
            String json = TinyasrNative.fileNext(current.filePtr);
            if (json == null) {
                break;
            }
            try {
                addWords(current, new JSONArray(json), current.startMs);
            } catch (JSONException e) {
                // Malformed piece from the engine: stop draining instead of crashing the run.
                break;
            }
        }
    }

    private void finishRun(Run current) {
        if (current.sessionPtr != 0) {
            TinyasrNative.sessionFree(current.sessionPtr);
            current.sessionPtr = 0;
        }
        if (current.filePtr != 0) {
            TinyasrNative.fileFree(current.filePtr);
            current.filePtr = 0;
        }
        if (!current.segments.isEmpty()) {
            ModelManager.saveTranscript(applicationContext, current.media.getId(),
                    buildTranscript(current));
        }
        post(current, TranscriptUpdateEvent.STATUS_DONE, 1, null, null, null,
                buildTranscript(current));
        cleanup(current);
        synchronized (runLock) {
            if (run == current) {
                run = null;
            }
        }
    }

    private float fullProgress(Run current) {
        int duration = current.media.getDuration();
        if (duration <= 0 || current.fedUntilMs <= 0) {
            return -1;
        }
        return Math.min(1.0f, current.fedUntilMs / (float) duration);
    }

    private void handleSessionEvents(Run current, String json, long offsetMs) {
        if (json == null || json.isEmpty()) {
            return;
        }
        try {
            JSONArray events = new JSONArray(json);
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.getJSONObject(i);
                String type = event.optString("type");
                if ("commit".equals(type)) {
                    addWords(current, event.getJSONArray("words"), offsetMs);
                    current.partial = "";
                } else if ("partial".equals(type)) {
                    current.partial = readPartial(event);
                }
            }
        } catch (Exception ignored) {
            // The events are already committed; ignore malformed trailing data
        }
    }

    private String readPartial(JSONObject event) {
        StringBuilder text = new StringBuilder();
        try {
            JSONArray open = event.optJSONArray("open");
            JSONArray tail = event.optJSONArray("tail");
            if (open != null) {
                for (int i = 0; i < open.length(); i++) {
                    JSONObject word = open.getJSONObject(i);
                    if (text.length() > 0) {
                        text.append(' ');
                    }
                    text.append(word.optString("text"));
                }
            }
            if (tail != null) {
                for (int i = 0; i < tail.length(); i++) {
                    JSONObject word = tail.getJSONObject(i);
                    if (text.length() > 0) {
                        text.append(' ');
                    }
                    text.append(word.optString("text"));
                }
            }
        } catch (Exception ignored) {
            // Partials are transient; ignore malformed data
        }
        if (text.length() > 0) {
            text.append(" …");
        }
        return text.toString();
    }

    private void addWords(Run current, JSONArray words, long offsetMs) {
        for (int i = 0; i < words.length(); i++) {
            JSONObject word;
            try {
                word = words.getJSONObject(i);
            } catch (Exception e) {
                continue;
            }
            String text = word.optString("text");
            if (text == null || text.isEmpty()) {
                continue;
            }
            long start = offsetMs + (long) (word.optDouble("start") * 1000);
            long end = offsetMs + (long) (word.optDouble("end") * 1000);
            if (!current.segments.isEmpty()) {
                TranscriptSegment last = current.segments.get(current.segments.size() - 1);
                long lastEnd = Math.max(last.getEndTime(), last.getStartTime());
                if (start - last.getStartTime() > 8000 || start - lastEnd > 2500) {
                    current.segments.add(new TranscriptSegment(start, end, text, null));
                    continue;
                }
                if (start < lastEnd) {
                    start = lastEnd;
                }
                if (end < start) {
                    end = start;
                }
                last.append(end, text);
            } else {
                current.segments.add(new TranscriptSegment(start, end, text, null));
            }
        }
    }

    private Transcript buildTranscript(Run current) {
        Transcript transcript = new Transcript();
        HashSet<String> speakers = new HashSet<>();
        for (TranscriptSegment segment : current.segments) {
            try {
                transcript.addSegment(segment);
            } catch (IllegalArgumentException ignored) {
                // Skip segments that are not in sorted order
            }
            if (segment.getSpeaker() != null) {
                speakers.add(segment.getSpeaker());
            }
        }
        // The transcript adapter calls getSpeakers() on every bound row and
        // crashes with a NullPointerException if it was never initialized.
        transcript.setSpeakers(speakers);
        return transcript;
    }

    private void post(Run current, int status, float progress, String partial, String message,
                     String suggestedPackId, Transcript transcript) {
        EventBus.getDefault().post(new TranscriptUpdateEvent(current.media.getId(), status,
                progress, partial, message, suggestedPackId,
                current.langs, transcript));
    }

    @Nullable
    private String getFeedLanguage(FeedMedia media) {
        try {
            String language = media.getItem().getFeed().getLanguage();
            if (language == null || language.isEmpty()) {
                return null;
            }
            String base = language.toLowerCase(Locale.ROOT).split("[-_]")[0];
            return base.isEmpty() ? null : base;
        } catch (Exception e) {
            return null;
        }
    }

    private String bestPackId(String language) {
        ModelCatalog.LanguagePack pack = ModelCatalog.bestPackForLanguage(language);
        return pack != null ? pack.id : null;
    }

    private void cleanup(Run current) {
        synchronized (runLock) {
            cleanupLocked(current);
        }
    }

    private void cleanupLocked(Run current) {
        if (current.decoder != null) {
            current.decoder.close();
            current.decoder = null;
        }
        if (current.sessionPtr != 0) {
            TinyasrNative.sessionFree(current.sessionPtr);
            current.sessionPtr = 0;
        }
        if (current.filePtr != 0) {
            TinyasrNative.fileFree(current.filePtr);
            current.filePtr = 0;
        }
        current.cancelled = true;
    }
}
