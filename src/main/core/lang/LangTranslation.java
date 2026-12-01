package core.lang;

import core.util.Config;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static core.Global.assets;
import static core.Global.gameSettings;

public final class LangTranslation {
    private static final Logger log = LogManager.getLogger("Lang");

    private static final String REFERENCE_LOCALE = "en";

    private String language;

    private LangSource source;
    private LanguageSettings settings;

    public Path langsDir() { return assets.assetsDir().resolve("langs"); }

    public void load() throws IOException {
        var langsDir = langsDir();
        try (var is = Files.newInputStream(langsDir.resolve("langs.json"))) {
            settings = Config.json.readValue(is, LanguageSettings.class);
        }

        // if (Config.getBoolean("DetectLanguage")) {
        //     String detected = null;
        //     for (String candidate : new String[]{Locale.getDefault().getLanguage(), Config.getString("Language", "en")}) {
        //         if (settings.supports(candidate)) {
        //             detected = candidate;
        //             break;
        //         }
        //     }
        //     if (detected == null) {
        //         detected = REFERENCE_LOCALE;
        //     }
        //
        //     language = detected;
        //     gameSettings.language = language;
        //     gameSettings.save();
        // } else {
        // }
        language = gameSettings.language;

        reloadSource();
        log.info("Loaded language: {}", language);
    }

    private void reloadSource() throws IOException {
        Path refFile = langsDir().resolve(settings.fileName(settings.reference()));
        Context ctx = new Context(settings, Config.json, false);
        Map<String, String> refMap = Files.exists(refFile) ? settings.format().readTable(refFile, ctx) : Map.of();
        if (settings.reference().equals(language)) {
            source = new RegularLangSource(refMap);
            return;
        }
        Path langFile = langsDir().resolve(settings.fileName(language));
        Map<String, String> langMap = Files.exists(langFile) ? settings.format().readTable(langFile, ctx) : Map.of();
        source = new FallbackLangSource(langMap, refMap);
    }

    public String get(@Translation String key) {
        String value = source.getOrNull(key);
        return value != null ? value : key;
    }

    public @Nullable String getOrNull(@Translation String key) {
        return source.getOrNull(key);
    }

    public Stream<String> supportedLanguages() {
        return Stream.concat(Stream.of(settings.reference()), settings.supported().stream());
    }

    public void setLanguage(String newLanguage) {
        if (language.equals(newLanguage)) {
            return;
        }

        language = newLanguage;
        try {
            reloadSource();
        } catch (IOException e) {
            log.error("Failed to load source for '{}'", language, e);
        }
    }

    public String currentLanguage() {
        return language;
    }

    @Retention(RetentionPolicy.CLASS)
    @Target({ElementType.PARAMETER})
    public @interface Translation { }

    sealed interface LangSource {
        @Nullable String getOrNull(String key);
    }

    record RegularLangSource(Map<String, String> trMap) implements LangSource {
        public @Nullable String getOrNull(String key) {
            return trMap.get(key);
        }
    }

    record FallbackLangSource(Map<String, String> trMap, Map<String, String> refMap) implements LangSource {
        public @Nullable String getOrNull(String key) {
            String value = trMap.get(key);
            return value != null ? value : refMap.get(key);
        }
    }
}
