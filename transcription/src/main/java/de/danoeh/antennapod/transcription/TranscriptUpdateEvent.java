package de.danoeh.antennapod.transcription;

import de.danoeh.antennapod.model.feed.Transcript;

/**
 * Posted via EventBus whenever the state of a running AI transcription changes.
 */
public class TranscriptUpdateEvent {
    /** Preparing: detecting language, downloading components or loading the model. */
    public static final int STATUS_LOADING_MODEL = 0;
    /** Downloading a component or language pack; see progress and message. */
    public static final int STATUS_DOWNLOADING = 1;
    /** Live transcription is running, following the playback position. */
    public static final int STATUS_LIVE = 2;
    /** Transcribing a larger part of the episode at full speed; see progress. */
    public static final int STATUS_FULL = 3;
    /** No suitable language model is available; see suggestedPackId. */
    public static final int STATUS_NEEDS_MODEL = 4;
    /** Transcription finished; transcript contains the final result. */
    public static final int STATUS_DONE = 5;
    /** Transcription failed; see message. */
    public static final int STATUS_ERROR = 6;

    public final long mediaId;
    public final int status;
    /** Between 0 and 1, or a negative value if unknown. */
    public final float progress;
    public final String partialText;
    public final String message;
    public final String suggestedPackId;
    public final String languageCode;
    /** The transcript as far as it has been generated. May be null. */
    public final Transcript transcript;

    public TranscriptUpdateEvent(long mediaId, int status, float progress, String partialText,
                                 String message, String suggestedPackId, String languageCode,
                                 Transcript transcript) {
        this.mediaId = mediaId;
        this.status = status;
        this.progress = progress;
        this.partialText = partialText;
        this.message = message;
        this.suggestedPackId = suggestedPackId;
        this.languageCode = languageCode;
        this.transcript = transcript;
    }
}
