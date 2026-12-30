package tech.starryapi.plugin.sdk;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** A context that implements only the methods of SDK 1.0 (a test double of a plugin's own, for example) still takes structured entries, as text. */
class PluginLogDefaultsTest {
    private final List<String> lines = new ArrayList<>();
    private final PluginContext legacy = new PluginContext() {
        public String pluginId() { return "legacy"; }
        public String configJson() { return "{}"; }
        public Path dataDirectory() { return Path.of("."); }
        public <T> T service(Class<T> type) { return null; }
        public Mono<ApiResult> request(String method, String path, Map<String, String> headers, byte[] body) { return Mono.empty(); }
        public void log(Level level, String message) { lines.add(level + " " + message); }
    };

    @Test void aStructuredEntryBecomesOneLineOfText() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("accounts", 3);
        fields.put("skipped", null);
        legacy.log(PluginContext.Level.INFO, "SYNC_FINISHED", "accounts synced", fields);
        legacy.log(PluginContext.Level.INFO, null, "only text", Map.of());
        legacy.log(PluginContext.Level.INFO, "ONLY_EVENT", null, (Map<String, ?>) null);
        assertEquals(List.of("INFO SYNC_FINISHED accounts synced accounts=3 skipped=null", "INFO only text", "INFO ONLY_EVENT"), lines);
    }

    @Test void aFailureIsNamedByItsClassAndItsMessageIsLeftOut() {
        legacy.log(PluginContext.Level.WARN, "SYNC_FAILED", "will retry", new IllegalStateException("private-value"));
        assertEquals(List.of("WARN SYNC_FAILED will retry exception=java.lang.IllegalStateException"), lines);
        legacy.log(PluginContext.Level.WARN, "SYNC_FAILED", "will retry", (Throwable) null);
        assertEquals("WARN SYNC_FAILED will retry", lines.getLast());
    }
}
