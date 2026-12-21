package de.danoeh.antennapod.transcription;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Preferences for the local AI transcription feature.
 * Needs to be initialized once via {@link #init(Context)}.
 */
public final class TranscriptionPreferences {
    private static final String PREFS_NAME = "transcriptionPrefs";
    private static final String PREF_ENABLED = "prefTranscriptionEnabled";
    private static final String PREF_AUTO_DETECT = "prefTranscriptionAutoDetect";
    private static final String PREF_DEFAULT_PACK = "prefTranscriptionDefaultPack";

    private static SharedPreferences prefs;

    private TranscriptionPreferences() {
    }

    public static void init(Context context) {
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static SharedPreferences getPrefs() {
        return prefs;
    }

    public static boolean isEnabled() {
        return getPrefs().getBoolean(PREF_ENABLED, true);
    }

    public static void setEnabled(boolean enabled) {
        getPrefs().edit().putBoolean(PREF_ENABLED, enabled).apply();
    }

    /**
     * Whether the spoken language should be detected automatically with tinylid.
     */
    public static boolean isAutoDetect() {
        return getPrefs().getBoolean(PREF_AUTO_DETECT, true);
    }

    public static void setAutoDetect(boolean autoDetect) {
        getPrefs().edit().putBoolean(PREF_AUTO_DETECT, autoDetect).apply();
    }

    /**
     * The pack that should be used when automatic language detection is
     * disabled or fails to match a downloaded pack. May be null.
     */
    public static String getDefaultPackId() {
        return getPrefs().getString(PREF_DEFAULT_PACK, null);
    }

    public static void setDefaultPackId(String packId) {
        getPrefs().edit().putString(PREF_DEFAULT_PACK, packId).apply();
    }
}
