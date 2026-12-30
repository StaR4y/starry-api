package tech.starryapi.plugin;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.node.ObjectNode;

/** A plugin's configuration as JSON: read so that what nobody changes is written as it was, and compared by what it says. */
final class PluginConfig {
    /** 1, 1.0 and 1.00 are the same setting. */
    private static final Comparator<JsonNode> BY_VALUE = (one, other) -> one.equals(other) ? 0
        : one.isNumber() && other.isNumber() ? one.decimalValue().compareTo(other.decimalValue()) : 1;

    private PluginConfig() {}

    /** The configuration that is stored, or an empty one when it can not be read. */
    static ObjectNode read(ObjectMapper json, String stored) {
        try {
            // With every digit: a number read as a double comes back rounded.
            var exact = json.reader().with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);
            if (stored != null && !stored.isBlank() && exact.readTree(stored) instanceof ObjectNode config) return config;
        } catch (RuntimeException unreadable) {
            // Falls through: what is not an object holds no values.
        }
        return json.createObjectNode();
    }

    /** Whether two values say the same. One that is null, or not there, is not set. */
    static boolean same(JsonNode one, JsonNode other) {
        boolean set = one != null && !one.isNull();
        if (set != (other != null && !other.isNull())) return false;
        return !set || one.equals(BY_VALUE, other);
    }

    /** The names of the settings that differ. What they are set to is for nobody who reads the audit. */
    static List<String> changed(ObjectNode before, ObjectNode after) {
        Set<String> names = new LinkedHashSet<>(after.propertyNames());
        names.addAll(before.propertyNames());
        return names.stream().filter(name -> !same(before.get(name), after.get(name))).toList();
    }

    /** {@link #changed} as the audit has it. */
    static String names(List<String> changed) { return changed.isEmpty() ? "nothing" : String.join(",", changed); }
}
