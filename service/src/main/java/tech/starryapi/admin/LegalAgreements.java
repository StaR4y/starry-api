package tech.starryapi.admin;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * The Deployment and Operation Agreement and the Plugin License and Use Agreement, in Chinese and English. Their text is
 * docs/legal/*.md, which the build copies into the jar under {@code legal/}; the console shows it from here, and consent
 * is recorded with the version, the language and the SHA-256 of the exact text that was shown, so a record always says
 * what was agreed to. The first line of each file names the agreement and its version
 * ({@code <!-- starry-agreement: deployment 1.0 -->}); both languages of an agreement must carry the same version.
 */
@Component
public class LegalAgreements {
    public static final String CHINESE = "zh-CN";
    public static final String ENGLISH = "en-US";

    private static final Pattern MARKER = Pattern.compile("\\A<!-- starry-agreement: ([a-z]+) (\\d+\\.\\d+) -->\\R");
    private static final Pattern TITLE = Pattern.compile("(?m)^# (.+)$");

    /** The agreements, by the name the API and the markers use. */
    public enum Kind {
        DEPLOYMENT("deployment", "DEPLOYMENT_AGREEMENT"),
        PLUGIN("plugin", "PLUGIN_AGREEMENT");

        private final String id;
        private final String file;

        Kind(String id, String file) {
            this.id = id;
            this.file = file;
        }

        public String id() {
            return id;
        }

        /** The kind with this API name, or null. */
        public static Kind of(String id) {
            for (Kind kind : values()) {
                if (kind.id.equals(id)) return kind;
            }
            return null;
        }
    }

    /** One language of one agreement. */
    public record Agreement(Kind kind, String version, String locale, String title, String markdown, String sha256) {
        /** How a consent record names the text: "deployment 1.0 zh-CN sha256:…". */
        public String reference() {
            return kind.id + " " + version + " " + locale + " sha256:" + sha256;
        }
    }

    private final Map<Kind, Agreement> chinese = new EnumMap<>(Kind.class);
    private final Map<Kind, Agreement> english = new EnumMap<>(Kind.class);

    public LegalAgreements() {
        for (Kind kind : Kind.values()) {
            Agreement zh = load(kind, CHINESE, "legal/" + kind.file + ".md");
            Agreement en = load(kind, ENGLISH, "legal/" + kind.file + ".en.md");
            if (!zh.version().equals(en.version())) {
                throw new IllegalStateException("The Chinese and English " + kind.id + " agreements carry different versions: "
                    + zh.version() + " and " + en.version());
            }
            chinese.put(kind, zh);
            english.put(kind, en);
        }
    }

    /** The agreement in the console's language: English for any English locale, Chinese otherwise. */
    public Agreement get(Kind kind, String locale) {
        return isEnglish(locale) ? english.get(kind) : chinese.get(kind);
    }

    /** Whether a consent names exactly the text this release ships for that agreement and language. */
    public boolean matches(Kind kind, String version, String locale, String sha256) {
        if (version == null || locale == null || sha256 == null) return false;
        Agreement shown = get(kind, locale);
        return shown.locale().equals(normalize(locale)) && shown.version().equals(version)
            && shown.sha256().equalsIgnoreCase(sha256);
    }

    private static boolean isEnglish(String locale) {
        return locale != null && locale.toLowerCase(Locale.ROOT).startsWith("en");
    }

    private static String normalize(String locale) {
        return isEnglish(locale) ? ENGLISH : CHINESE;
    }

    private static Agreement load(Kind kind, String locale, String path) {
        String text;
        try (InputStream in = LegalAgreements.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("The agreement " + path + " is missing from the classpath");
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not read the agreement " + path, failure);
        }
        Matcher marker = MARKER.matcher(text);
        if (!marker.find() || !marker.group(1).equals(kind.id)) {
            throw new IllegalStateException(path + " must start with <!-- starry-agreement: " + kind.id + " <version> -->");
        }
        Matcher title = TITLE.matcher(text);
        if (!title.find()) throw new IllegalStateException(path + " has no title");
        return new Agreement(kind, marker.group(2), locale, title.group(1).trim(), text, sha256(text));
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
