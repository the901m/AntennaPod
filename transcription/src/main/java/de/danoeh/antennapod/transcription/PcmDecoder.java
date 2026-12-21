package de.danoeh.antennapod.transcription;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import androidx.annotation.Nullable;

import de.danoeh.antennapod.net.common.UserAgentInterceptor;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Decodes any audio file the Android media framework supports into
 * mono float PCM at 16 kHz, suitable for tinyasr.
 */
public class PcmDecoder implements AutoCloseable {
    public static final int TARGET_SAMPLE_RATE = TinyasrNative.SAMPLE_RATE;
    private static final int TIMEOUT_US = 10000;
    private static final int MAX_STALL_ITERATIONS = 50;

    private final MediaExtractor extractor = new MediaExtractor();
    private final MediaCodec codec;
    private final Resampler resampler = new Resampler();
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private final float[] chunk = new float[8 * TARGET_SAMPLE_RATE]; // up to 8 s per codec buffer

    private int channels = 1;
    private int sourceSampleRate = TARGET_SAMPLE_RATE;
    private boolean floatEncoding = false;
    private boolean inputEos = false;
    private boolean outputEos = false;
    private long outputSamples = 0;

    /**
     * Opens the given audio file and positions the decoder at startMs.
     */
    public PcmDecoder(File file, long startMs) throws IOException {
        this(null, file.getAbsolutePath(), startMs);
    }

    /**
     * Opens the given local file or http(s) stream URL and positions the decoder
     * at startMs. Streaming sources require the server to support range requests
     * for seeking to work; MediaExtractor throws an IOException otherwise.
     */
    public PcmDecoder(@Nullable Context context, String pathOrUrl, long startMs) throws IOException {
        if (pathOrUrl.startsWith("http:") || pathOrUrl.startsWith("https:")) {
            if (context == null) {
                throw new IOException("No context available for streaming source");
            }
            // Send the same user agent as the player and the downloaders,
            // so that podcast CDNs treat us like the rest of the app.
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", UserAgentInterceptor.USER_AGENT);
            extractor.setDataSource(context, Uri.parse(pathOrUrl), headers);
        } else {
            extractor.setDataSource(pathOrUrl);
        }
        int trackIndex = -1;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                trackIndex = i;
                break;
            }
        }
        if (trackIndex < 0) {
            extractor.release();
            String name = pathOrUrl.substring(pathOrUrl.lastIndexOf('/') + 1);
            throw new IOException("No audio track found in " + name);
        }
        extractor.selectTrack(trackIndex);
        extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        MediaFormat trackFormat = extractor.getTrackFormat(trackIndex);
        channels = trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
        sourceSampleRate = trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : TARGET_SAMPLE_RATE;

        String mime = trackFormat.getString(MediaFormat.KEY_MIME);
        codec = MediaCodec.createDecoderByType(mime);
        codec.configure(trackFormat, null, null, 0);
        codec.start();
    }

    /**
     * Reads resampled mono float samples into the given buffer.
     *
     * @return The number of samples read; 0 once the end of the stream is reached.
     */
    public int readChunk(float[] out, int outOffset, int outLength) throws IOException {
        int produced = 0;
        int stall = 0;
        while (produced < outLength && !outputEos) {
            if (produced > 0 && stall < 2) {
                break; // Return what we have instead of blocking on more input
            }
            fillInput();
            int index = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US);
            if (index >= 0) {
                if (bufferInfo.size > 0) {
                    ByteBuffer buffer = codec.getOutputBuffer(index);
                    if (buffer != null) {
                        int samples = decodeToMono(buffer, chunk);
                        produced += resampler.process(chunk, samples, out, outOffset + produced,
                                outLength - produced);
                    }
                }
                codec.releaseOutputBuffer(index, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputEos = true;
                }
                stall = 0;
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                        ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : channels;
                sourceSampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                        ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sourceSampleRate;
                int encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ? format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        : AudioFormat.ENCODING_PCM_16BIT;
                floatEncoding = encoding == AudioFormat.ENCODING_PCM_FLOAT;
            } else {
                stall++;
                if (inputEos && stall > MAX_STALL_ITERATIONS) {
                    outputEos = true;
                }
            }
        }
        outputSamples += produced;
        return produced;
    }

    /**
     * Reads resampled mono float samples into the whole given buffer.
     *
     * @return The number of samples read; 0 once the end of the stream is reached.
     */
    public int readChunk(float[] out) throws IOException {
        return readChunk(out, 0, out.length);
    }

    private void fillInput() {
        if (inputEos) {
            return;
        }
        int index = codec.dequeueInputBuffer(TIMEOUT_US);
        if (index < 0) {
            return;
        }
        ByteBuffer buffer = codec.getInputBuffer(index);
        if (buffer == null) {
            return;
        }
        int size = extractor.readSampleData(buffer, 0);
        if (size < 0) {
            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEos = true;
        } else {
            codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
            extractor.advance();
        }
    }

    private int decodeToMono(ByteBuffer buffer, float[] out) {
        int bytesPerSample = floatEncoding ? 4 : 2;
        int position = bufferInfo.offset;
        int limit = position + Math.min(bufferInfo.size, out.length * channels * bytesPerSample);
        int frameCount = 0;
        if (floatEncoding) {
            ByteBuffer ordered = buffer.duplicate().order(ByteOrder.nativeOrder());
            float[] frame = new float[channels];
            int f = 0;
            for (int i = position; i + 4 <= limit; i += 4) {
                frame[f] = ordered.getFloat(i);
                f++;
                if (f == channels) {
                    float sum = 0;
                    for (float v : frame) {
                        sum += v;
                    }
                    out[frameCount] = sum / channels;
                    frameCount++;
                    f = 0;
                }
            }
        } else {
            ByteBuffer ordered = buffer.duplicate().order(ByteOrder.nativeOrder());
            short[] frame = new short[channels];
            int f = 0;
            for (int i = position; i + 2 <= limit; i += 2) {
                frame[f] = ordered.getShort(i);
                f++;
                if (f == channels) {
                    float sum = 0;
                    for (short v : frame) {
                        sum += v;
                    }
                    out[frameCount] = (sum / channels) / 32768f;
                    frameCount++;
                    f = 0;
                }
            }
        }
        return frameCount;
    }

    /**
     * Absolute position (in milliseconds) of the decoder inside the file.
     */
    public long getOutputPositionMs() {
        return outputSamples * 1000 / TARGET_SAMPLE_RATE;
    }

    public long getOutputSamples() {
        return outputSamples;
    }

    @Override
    public void close() {
        try {
            codec.stop();
        } catch (Exception ignored) {
            // The stream might already be stopped
        }
        try {
            codec.release();
        } catch (Exception ignored) {
            // Release is best-effort
        }
        try {
            extractor.release();
        } catch (Exception ignored) {
            // Release is best-effort
        }
    }

    /**
     * Continuous linear resampler from the source sample rate to 16 kHz.
     */
    private class Resampler {
        private double step = 1;
        private double position = 0;
        private float lastSample = 0;
        private boolean initialized = false;

        /**
         * Resamples the given mono chunk of source-rate samples. Returns the number of
         * produced 16 kHz samples, which are written into out at outOffset.
         */
        int process(float[] in, int inLength, float[] out, int outOffset, int outLength) {
            if (!initialized || step != sourceSampleRate / (double) TARGET_SAMPLE_RATE) {
                step = Math.max(1e-9, sourceSampleRate / (double) TARGET_SAMPLE_RATE);
                position = 0;
                lastSample = 0;
                initialized = true;
            }
            if (sourceSampleRate == TARGET_SAMPLE_RATE) {
                int count = Math.min(inLength, outLength);
                System.arraycopy(in, 0, out, outOffset, count);
                if (count > 0) {
                    lastSample = in[count - 1];
                    position = 0;
                }
                return count;
            }
            int produced = 0;
            while (produced < outLength) {
                int index = (int) position;
                if (index >= inLength) {
                    break;
                }
                float s0 = index == 0 ? lastSample : in[index - 1];
                float s1 = in[index];
                float frac = (float) (position - index);
                out[outOffset + produced] = s0 + (s1 - s0) * frac;
                produced++;
                position += step;
            }
            position -= inLength;
            if (inLength > 0) {
                lastSample = in[inLength - 1];
            }
            return produced;
        }
    }
}
