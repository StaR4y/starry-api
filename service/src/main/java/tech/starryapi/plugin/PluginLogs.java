package tech.starryapi.plugin;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tech.starryapi.plugin.sdk.PluginContext;

/**
 * The runtime log of the plugins. Every entry has the same parts, whoever wrote it: a level, a source ({@link Source}), an event
 * code, a text for people, fields, and at most one error with its stack frames. An entry is kept in memory for the console and
 * written to the server log as one line of {@code name=value} pairs.
 *
 * <p>The memory holds {@value #CAPACITY} entries in all, in one queue per plugin and source. When it is full the oldest entry of
 * the longest queue goes, so a plugin that writes without end pushes out its own lines and not those of the others, nor the
 * host's about it.
 */
@Component
public class PluginLogs {
    /** Who an entry is from: the host about the plugin, the host API about a call of the plugin, or the plugin itself. */
    public enum Source { HOST, API, PLUGIN }

    static final int CAPACITY = 2000;
    static final int MAX_RESULTS = 500;
    /** The event of a line of plain text. */
    static final String MESSAGE = "MESSAGE";
    private static final int MAX_FIELDS = 16;
    private static final int MAX_FRAMES = 12;
    private static final int MAX_ROOT_FRAMES = 6;
    private static final int MAX_CAUSES = 4;
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,39}");
    private static final Pattern PLAIN_VALUE = Pattern.compile("[^\\s\"=]+");
    private static final Logger LOG = LoggerFactory.getLogger("tech.starryapi.plugins");

    private record Stream(String plugin, Source source) {}

    /**
     * What to list; empty text and null mean any.
     *
     * @param after the sequence of the last entry the reader has: what follows it is listed, from there on when it is more than
     *     {@code limit}. A reader who asks again and again misses nothing that way. 0 for the newest entries
     * @param before only what was written before the entry with this sequence, the newest of it; 0 for no such bound
     * @param level the least level
     * @param text part of the message, the event, a field or the plugin's id, in any case
     * @param events entries with one of these are listed, too, when {@code text} is not in them. The console names the events in the
     *     reader's language, and so finds what they are called there.
     * @param outcomes the same for calls of a plugin that ended like this
     */
    record Query(String plugin, long after, long before, PluginContext.Level level, Source source, String text, Set<String> events,
                 Set<String> outcomes, int limit) {
        static Query of(String plugin, long after) {
            return new Query(plugin, after, 0, null, null, "", Set.of(), Set.of(), MAX_RESULTS);
        }

        private boolean matches(PluginDtos.Log entry, String wanted) {
            if (level != null && PluginContext.Level.valueOf(entry.level()).compareTo(level) < 0) return false;
            if (wanted.isEmpty() && events.isEmpty() && outcomes.isEmpty()) return true;
            return events.contains(entry.event())
                || entry.source().equals(Source.API.name()) && outcomes.contains(entry.fields().getOrDefault("outcome", ""))
                || !wanted.isEmpty() && contains(entry, wanted);
        }
    }

    private final Map<Stream, ArrayDeque<PluginDtos.Log>> streams = new HashMap<>();
    private int size;
    /**
     * Starts at the time and not at zero, so it grows across a restart too: a console that is open meanwhile asks for what came
     * after the last entry it has, and would otherwise see nothing until the new numbers had passed the old ones.
     */
    private long sequence = System.currentTimeMillis() * 1000;

    /**
     * A line the plugin wrote as plain text. When it begins with an event code ({@code "SYNC_FAILED upstream is down"}) the code
     * becomes the event of the entry.
     */
    public void add(String plugin, PluginContext.Level level, String message) {
        String text = message == null ? "" : message.strip();
        int end = 0;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) end++;
        String first = text.substring(0, end);
        // One capitalised word ("WARNING ...") is prose; a code has at least two parts.
        boolean coded = first.indexOf('_') > 0 && PluginLogText.isEvent(first);
        write(plugin, level, Source.PLUGIN, coded ? first : MESSAGE, coded ? text.substring(end).strip() : text, Map.of(), null);
    }

    /** An entry the plugin wrote with an event and fields. */
    void plugin(String plugin, PluginContext.Level level, String event, String message, Map<String, ?> fields, Throwable failure) {
        write(plugin, level, Source.PLUGIN, event, message, fields, failure);
    }

    /** Something the host did with the plugin, or that happened to it. */
    void host(String plugin, PluginContext.Level level, String event, String message, Map<String, ?> fields) {
        write(plugin, level, Source.HOST, event, message, fields, null);
    }

    /** A call of the plugin to the host API: all there is to say of it is in the fields. */
    void api(String plugin, PluginContext.Level level, String event, Map<String, ?> fields, Throwable failure) {
        write(plugin, level, Source.API, event, "", fields, failure);
    }

    void failure(String plugin, String event, Throwable failure) {
        failure(plugin, event, Map.of(), failure);
    }

    /** A failure the host caught. The exception's class and frames are kept, never its message: a plugin can put anything there. */
    void failure(String plugin, String event, Map<String, ?> fields, Throwable failure) {
        write(plugin, PluginContext.Level.ERROR, Source.HOST, event, "", fields, failure);
    }

    /** A plugin's entries after {@code after}, or everybody's, and with 0 the newest ones: at most {@value #MAX_RESULTS}, in order. */
    public List<PluginDtos.Log> list(String plugin, long after) {
        return list(Query.of(plugin, after));
    }

    List<PluginDtos.Log> list(Query query) {
        List<PluginDtos.Log> found = new ArrayList<>();
        String text = query.text() == null ? "" : query.text().strip().toLowerCase(Locale.ROOT);
        synchronized (this) {
            streams.forEach((stream, entries) -> {
                if (!query.plugin().isEmpty() && !query.plugin().equals(stream.plugin())) return;
                if (query.source() != null && query.source() != stream.source()) return;
                for (var newest = entries.descendingIterator(); newest.hasNext();) {
                    var entry = newest.next();
                    if (entry.sequence() <= query.after()) break;
                    if (query.before() > 0 && entry.sequence() >= query.before()) continue;
                    if (query.matches(entry, text)) found.add(entry);
                }
            });
        }
        found.sort(Comparator.comparingLong(PluginDtos.Log::sequence));
        int limit = Math.min(Math.clamp(query.limit(), 1, MAX_RESULTS), found.size());
        return List.copyOf(query.after() > 0 ? found.subList(0, limit) : found.subList(found.size() - limit, found.size()));
    }

    private static boolean contains(PluginDtos.Log entry, String text) {
        if (has(entry.message(), text) || has(entry.event(), text) || has(entry.pluginId(), text)) return true;
        for (var field : entry.fields().entrySet()) if (has(field.getKey() + "=" + field.getValue(), text)) return true;
        return entry.error() != null && (has(entry.error().type(), text)
            || entry.error().causes().stream().anyMatch(cause -> has(cause, text))
            || entry.error().frames().stream().anyMatch(frame -> has(frame, text)));
    }

    private static boolean has(String value, String text) { return value.toLowerCase(Locale.ROOT).contains(text); }

    private void write(String plugin, PluginContext.Level level, Source source, String event, String message, Map<String, ?> fields,
                       Throwable failure) {
        // Cleaned outside the lock: a plugin's own objects are asked for their text here.
        String owner = plugin == null ? "" : plugin;
        PluginContext.Level at = level == null ? PluginContext.Level.INFO : level;
        String code = PluginLogText.event(event, MESSAGE);
        String text = PluginLogText.clean(message);
        Map<String, String> values = fields(fields);
        PluginDtos.LogError error = failure == null ? null : error(PluginThrown.unwrap(failure));
        synchronized (this) {
            var entry = new PluginDtos.Log(++sequence, Instant.now(), owner, at.name(), text, source.name(), code, values, error);
            streams.computeIfAbsent(new Stream(owner, source), key -> new ArrayDeque<>()).addLast(entry);
            size++;
            while (size > CAPACITY) dropOldest();
        }
        String line = line(owner, source, code, text, values, error);
        switch (at) {
            case ERROR -> LOG.error("{}", line);
            case WARN -> LOG.warn("{}", line);
            case DEBUG -> LOG.debug("{}", line);
            default -> LOG.info("{}", line);
        }
    }

    private void dropOldest() {
        Stream longest = null;
        int length = 0;
        for (var stream : streams.entrySet()) {
            if (stream.getValue().size() > length) {
                longest = stream.getKey();
                length = stream.getValue().size();
            }
        }
        var entries = streams.get(longest);
        entries.removeFirst();
        if (entries.isEmpty()) streams.remove(longest);
        size--;
    }

    private static Map<String, String> fields(Map<String, ?> source) {
        if (source == null || source.isEmpty()) return Map.of();
        Map<String, String> fields = new LinkedHashMap<>();
        try {
            for (var field : ordered(source).entrySet()) {
                if (fields.size() >= MAX_FIELDS) break;
                String name = PluginLogText.fieldName(String.valueOf(field.getKey()));
                if (field.getValue() == null || !FIELD_NAME.matcher(name).matches()) continue;
                fields.put(name, PluginLogText.field(name, text(field.getValue())));
            }
        } catch (RuntimeException broken) {
            // A map of the plugin's own that can not be walked: what was read of it is kept.
            fields.put("fields_error", broken.getClass().getSimpleName());
        }
        return fields;
    }

    /**
     * A map without an order ({@code Map.of}, a hash map) gives its fields by name, so that equal entries read equally. A very large
     * one, or one that can not be walked to its end, is taken as it comes.
     */
    private static Map<?, ?> ordered(Map<?, ?> source) {
        if (source instanceof SequencedMap<?, ?>) return source;
        Map<String, Object> sorted = new TreeMap<>();
        int seen = 0;
        try {
            for (var field : source.entrySet()) {
                if (++seen > 4 * MAX_FIELDS) return source;
                sorted.put(String.valueOf(field.getKey()), field.getValue());
            }
        } catch (RuntimeException broken) {
            return source;
        }
        return sorted;
    }

    private static String text(Object value) {
        try {
            return String.valueOf(value);
        } catch (RuntimeException | StackOverflowError broken) {
            // Such as two collections that contain each other.
            return "(" + broken.getClass().getSimpleName() + ")";
        }
    }

    static PluginDtos.LogError error(Throwable failure) {
        List<String> causes = new ArrayList<>();
        List<String> frames = new ArrayList<>();
        try {
            for (var frame : failure.getStackTrace()) {
                if (frames.size() >= MAX_FRAMES) break;
                frames.add("at " + frame);
            }
            Throwable root = null;
            for (Throwable cause = failure.getCause(); cause != null && cause != root && causes.size() < MAX_CAUSES; cause = cause.getCause()) {
                causes.add(cause.getClass().getName());
                root = cause;
            }
            // An exception that wraps another says where it was wrapped; the innermost one says where it happened.
            if (root != null) {
                frames.add("caused by " + root.getClass().getName());
                Arrays.stream(root.getStackTrace()).limit(MAX_ROOT_FRAMES).forEach(frame -> frames.add("at " + frame));
            }
        } catch (RuntimeException broken) {
            // An exception class of the plugin's own that fails when it is asked: its type is still known.
            frames.add("(" + broken.getClass().getSimpleName() + ")");
        }
        return new PluginDtos.LogError(failure.getClass().getName(), causes, frames);
    }

    /** The entry as one line of the server log: {@code plugin=… source=… event=… msg="…" name=value error=… at="… < …"}. */
    static String line(String plugin, Source source, String event, String message, Map<String, String> fields, PluginDtos.LogError error) {
        StringJoiner line = new StringJoiner(" ");
        if (!plugin.isEmpty()) line.add("plugin=" + quoted(plugin));
        line.add("source=" + source).add("event=" + event);
        if (!message.isEmpty()) line.add("msg=" + quoted(message));
        fields.forEach((name, value) -> line.add(name + "=" + quoted(value)));
        if (error != null) {
            line.add("error=" + quoted(error.type()));
            if (!error.causes().isEmpty()) line.add("causes=" + quoted(String.join(" < ", error.causes())));
            if (!error.frames().isEmpty()) line.add("at=" + quoted(String.join(" < ", error.frames())));
        }
        return line.toString();
    }

    /** {@code name=value name="a value with spaces"}: how the details of a call are written in the audit. */
    static String pairs(Map<String, ?> values) {
        StringJoiner pairs = new StringJoiner(" ");
        values.forEach((name, value) -> pairs.add(name + "=" + quoted(PluginLogText.clean(String.valueOf(value), 300))));
        return pairs.toString();
    }

    static String quoted(String value) {
        return PLAIN_VALUE.matcher(value).matches() ? value : '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }
}
