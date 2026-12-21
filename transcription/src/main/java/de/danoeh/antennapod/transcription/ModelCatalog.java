package de.danoeh.antennapod.transcription;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Catalog of the tinyasr language packs published on
 * https://huggingface.co/TelegramMessenger/TinyASR (GPL-3.0-or-later).
 * Each pack is one int4 .tzf.gz file of roughly 30-40 MiB.
 */
public final class ModelCatalog {
    public static final String HUGGING_FACE_URL =
            "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/";

    public static final String VAD_FILE_NAME = "silero_vad.onnx.gz";
    public static final String LID_FILE_NAME = "tinylid.bin.gz";

    public static class LanguagePack {
        public final String id;
        public final String[] languages;

        private LanguagePack(String id, String... languages) {
            this.id = id;
            this.languages = languages;
        }

        public boolean covers(String language) {
            if (language == null) {
                return false;
            }
            for (String covered : languages) {
                if (covered.equalsIgnoreCase(language)) {
                    return true;
                }
            }
            return false;
        }

        public String getDisplayName() {
            StringBuilder name = new StringBuilder();
            for (String language : languages) {
                if (name.length() > 0) {
                    name.append(", ");
                }
                name.append(languageDisplayName(language));
            }
            return name.toString();
        }
    }

    private static final Map<String, LanguagePack> PACKS = new LinkedHashMap<>();

    static {
        add("am", "am");
        add("ar", "ar");
        add("be", "be");
        add("bg-sr-hr-bs-sl-mk", "bg", "sr", "hr", "bs", "sl", "mk");
        add("bn", "bn");
        add("el", "el");
        add("en-es-it-pt", "en", "es", "it", "pt");
        add("en-fa", "en", "fa");
        add("en-km", "en", "km");
        add("en-ru-uk", "en", "ru", "uk");
        add("fa", "fa");
        add("fr-de", "fr", "de");
        add("gu-bn-pa-si-or-as", "gu", "bn", "pa", "si", "or", "as");
        add("he", "he");
        add("hi-mr-ur", "hi", "mr", "ur");
        add("hu-fi-et", "hu", "fi", "et");
        add("id-ms", "id", "ms");
        add("ja", "ja");
        add("ka-hy", "ka", "hy");
        add("kk-ky", "kk", "ky");
        add("ko", "ko");
        add("ku", "ku");
        add("lt-lv", "lt", "lv");
        add("mn", "mn");
        add("my", "my");
        add("nl-sv-no-da-is-af", "nl", "sv", "no", "da", "is", "af");
        add("pl-cs-sk", "pl", "cs", "sk");
        add("ro-sq", "ro", "sq");
        add("ta-te-kn-ml", "ta", "te", "kn", "ml");
        add("tg", "tg");
        add("th-lo", "th", "lo");
        add("tk", "tk");
        add("tr-az", "tr", "az");
        add("tt-ba", "tt", "ba");
        add("uz", "uz");
        add("vi", "vi");
        add("yue", "yue");
        add("zh", "zh");
    }

    private ModelCatalog() {
    }

    private static void add(String id, String... languages) {
        PACKS.put(id, new LanguagePack(id, languages));
    }

    public static List<LanguagePack> getPacks() {
        return Collections.unmodifiableList(new ArrayList<>(PACKS.values()));
    }

    public static LanguagePack getPack(String id) {
        return PACKS.get(id);
    }

    /**
     * Returns the pack that is best suited for the given language code:
     * Packs that cover the language as their only language are preferred,
     * then packs with fewer languages.
     */
    public static LanguagePack bestPackForLanguage(String language) {
        if (language == null) {
            return null;
        }
        LanguagePack best = null;
        for (LanguagePack pack : PACKS.values()) {
            if (pack.covers(language)) {
                if (best == null || pack.languages.length < best.languages.length) {
                    best = pack;
                }
            }
        }
        return best;
    }

    public static String languageDisplayName(String code) {
        if (code == null || code.isEmpty()) {
            return code;
        }
        Locale locale = new Locale(code);
        String name = locale.getDisplayLanguage(Locale.getDefault());
        if (name.equalsIgnoreCase(code)) {
            // getDisplayLanguage did not know the code; make it presentable anyway
            return code.toUpperCase(Locale.ROOT);
        }
        return name;
    }

    public static String packUrl(String fileName) {
        return HUGGING_FACE_URL + fileName;
    }
}
