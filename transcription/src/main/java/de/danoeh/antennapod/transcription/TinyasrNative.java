package de.danoeh.antennapod.transcription;

import java.io.IOException;

/**
 * Native bindings to the tinyasr speech recognition library
 * (https://github.com/dkaraush/tinyasr, GPL-3.0-or-later).
 */
public final class TinyasrNative {
    public static final int SAMPLE_RATE = 16000;

    static {
        System.loadLibrary("tinyasr_jni");
    }

    /**
     * Loads recognizer and VAD models. Both byte arrays are copied by the native library.
     *
     * @return Pointer to the loaded models, or 0 on error (throws IOException with the reason).
     */
    public static native long loadModels(byte[] asr, byte[] vad) throws IOException;

    public static native void setThreads(long models, int threads);

    public static native void modelsFree(long models);

    /**
     * Creates a live streaming session.
     *
     * @param langs Comma-separated language codes to recognize, or null for all model languages.
     * @return Pointer to the session, or 0 if the models are invalid.
     */
    public static native long newSession(long models, String langs);

    /**
     * Feeds 16 kHz mono float PCM into the session.
     *
     * @return A JSON array of events (commit/partial/language/eou), or null.
     */
    public static native String sessionPush(long session, float[] audio, int length);

    /** Finishes the session and returns remaining events. */
    public static native String sessionFinish(long session);

    /** The current language's code. */
    public static native String sessionLang(long session);

    public static native void sessionFree(long session);

    /**
     * Starts a full-context transcription of a recorded file, fed in chunks.
     *
     * @return Pointer to the file transcription, or 0 if the models are invalid.
     */
    public static native long fileNew(long models, String langs);

    /**
     * Feeds 16 kHz mono float PCM into the file transcription.
     */
    public static native void filePush(long file, float[] audio, int length);

    /**
     * Signals the end of the audio and flushes the last pieces.
     */
    public static native void fileFinish(long file);

    /**
     * Returns the next finished piece as a JSON array of {"text","start","end"}
     * (seconds), or null when more audio is needed first.
     */
    public static native String fileNext(long file);

    /** Progress of the file transcription, between 0 and 1. */
    public static native float fileProgress(long file);

    public static native void fileFree(long file);

    /** Loads the tinylid spoken language identification model. */
    public static native long lidLoad(byte[] model) throws IOException;

    /**
     * Predicts the spoken language of the given audio.
     *
     * @return The best-matching language code, or null on error.
     */
    public static native String lidPredict(long lid, float[] audio, int length, int sampleRate);

    public static native void lidFree(long lid);

    private TinyasrNative() {
    }
}
