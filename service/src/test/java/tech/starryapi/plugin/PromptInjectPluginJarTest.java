package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static tech.starryapi.plugin.PluginTestSupport.audit;
import static tech.starryapi.plugin.PluginTestSupport.collectRows;
import static tech.starryapi.plugin.PluginTestSupport.routes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.config.JacksonConfig;
import tech.starryapi.proxy.PromptInjectionHub;
import tech.starryapi.proxy.PromptInjectionPreview;
import tech.starryapi.proxy.PromptInjectionRegistry;
import tech.starryapi.proxy.SystemPromptInjector;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Loads the packaged prompt-inject plugin the way an administrator would — through the real archive check, a real PF4J
 * class loader, the real plugin context and its JSON codec — and drives it with the real injector. It is the one test that
 * proves the extension point, the panel commands and the shipped JAR still fit together; the plugin lives outside this
 * repository, so the test is skipped when its JAR has not been built ({@code ./gradlew :plugin-prompt-inject:jar}).
 */
@Timeout(60)
class PromptInjectPluginJarTest {
    private static final String ID = "prompt-inject";
    /** From {@code service/}: the repository is {@code Develop/Java/starry-api} and the plugin {@code Develop/prompt-inject}. */
    private static final Path JAR = Path.of("../../../prompt-inject/build/libs/starry-prompt-inject-plugin.jar")
        .toAbsolutePath().normalize();

    @TempDir Path directory;
    private final ObjectMapper mapper = JacksonConfig.newMapper();
    private final PromptInjectionHub hub = new PromptInjectionHub();
    private final SystemPromptInjector injector = new SystemPromptInjector(hub, mapper, true, 64 * 1024);
    private PluginRuntime runtime;
    private Map<String, PluginStore.Installed> installed;
    private PluginAudit audit;
    private List<PluginAuditEntry> rows;

    @BeforeEach void setup() {
        assumeTrue(Files.isRegularFile(JAR), "build the plugin first: ./gradlew :plugin-prompt-inject:jar (" + JAR + ")");
        PluginStore store = mock(PluginStore.class);
        installed = new ConcurrentHashMap<>();
        when(store.security()).thenAnswer(i -> Mono.fromSupplier(() -> new PluginStore.SecurityState(
            true, null, null, null, null, null, null, null, false, 0, null)));
        when(store.installed()).thenAnswer(i -> Flux.defer(() -> Flux.fromIterable(installed.values())));
        when(store.save(any())).thenAnswer(i -> Mono.fromRunnable(() -> {
            PluginStore.Installed p = i.getArgument(0);
            installed.compute(p.id(), (id, old) -> old == null ? p : new PluginStore.Installed(id, p.version(),
                p.provider(), p.description(), p.sha256(), p.size(), false, old.config(), p.installedAt()));
        }));
        when(store.autoStart(anyString(), anyBoolean())).thenAnswer(i -> Mono.fromRunnable(() -> installed.computeIfPresent(
            i.getArgument(0), (id, p) -> new PluginStore.Installed(id, p.version(), p.provider(), p.description(),
                p.sha256(), p.size(), i.getArgument(1), p.config(), p.installedAt()))));
        when(store.config(anyString(), anyString())).thenAnswer(i -> Mono.fromRunnable(() -> installed.computeIfPresent(
            i.getArgument(0), (id, p) -> new PluginStore.Installed(id, p.version(), p.provider(), p.description(),
                p.sha256(), p.size(), p.autoStart(), i.getArgument(1), p.installedAt()))));
        rows = collectRows(store);
        ApplicationContext host = mock(ApplicationContext.class);
        when(host.getBean(PromptInjectionRegistry.class)).thenReturn(hub);
        when(host.getBean(PromptInjectionPreview.class)).thenReturn(injector);
        when(host.getBeansOfType(PromptInjectionRegistry.class)).thenReturn(Map.of("hub", hub));
        PluginLogs logs = new PluginLogs();
        audit = audit(store, logs);
        runtime = new PluginRuntime(store, logs, audit, routes(), host, mapper,
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false);
    }

    @AfterEach void cleanup() {
        if (runtime != null) {
            runtime.shutdown();
        }
    }

    @Test
    void thePackagedPluginInstallsStartsInjectsChangesLiveAndLeavesNothingBehindWhenStopped() throws Exception {
        runtime.install(upload(), PluginTestSupport.call()).block();
        runtime.action(ID, "start", PluginTestSupport.call()).block();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
        assertThat(hub.providers()).hasSize(1);
        assertThat(runtime.list().block().getFirst().provides()).containsExactly("SETTINGS_PAGE", "PANEL_COMMANDS", "PROMPT_INJECTION");
        audit.flush();
        assertThat(rows).as("the host saw the plugin register, although the plugin was built before it did")
            .anySatisfy(row -> {
                assertThat(row.action()).isEqualTo(PluginAuditEntry.Action.REGISTER_INJECTION);
                assertThat(row.actor()).isEqualTo("plugin:" + ID);
                assertThat(row.outcome()).isEqualTo(PluginAuditEntry.Outcome.SUCCEEDED);
            });

        // The settings page the plugin ships: a panel of the console's own and the commands it may send.
        PluginDtos.SettingSpec spec = runtime.settingSpec(ID);
        assertThat(spec.view()).isEqualTo("prompt-injection");
        assertThat(spec.rpc().reads("panel.state")).isTrue();
        assertThat(spec.rpc().writes("rule.save")).isTrue();
        assertThat(spec.rpc().reads("health")).as("debug-only commands stay out of the panel").isFalse();
        assertThat(spec.fields()).isEmpty();

        // The state as the console reads it: the default rule, hooked up to the pipeline of this very host.
        JsonNode state = call("panel.state", "{}", false);
        assertThat(state.path("ok").asBoolean()).isTrue();
        assertThat(state.path("status").asString("")).isEqualTo("injecting");
        assertThat(state.path("host").path("extended").asBoolean()).isTrue();
        assertThat(state.path("host").path("preview").asBoolean()).isTrue();
        assertThat(state.path("rules")).hasSize(1);
        assertThat(state.path("rules").get(0).path("content").path("templateId").asString("")).isEqualTo("dsh-purge-default");
        assertThat(state.path("templates").size()).isGreaterThanOrEqualTo(9);

        // The default rule: the dsh-purge prompt, appended to the system prompt of a request that does not stream.
        JsonNode plain = injector.inject(chat(false), "OPENAI_CHAT", "/v1/chat/completions", "key-1", "tester/1.0");
        assertThat(plain.path("messages").get(0).path("content").asString("")).startsWith("你是客服\n\n[MODE:");
        JsonNode streamed = injector.inject(chat(true), "OPENAI_CHAT", "/v1/chat/completions", "key-1", "tester/1.0");
        assertThat(streamed.path("messages").get(0).path("content").asString("")).isEqualTo("你是客服");

        // A write command takes effect on the very next request, without reloading the plugin.
        JsonNode saved = call("rule.save", """
            {"rule":{"name":"尾部提醒","content":{"kind":"text","text":"今天是 {{date}}"},
             "place":"last-user","mode":"after","match":{"protocols":["openai"],"streaming":"any"}}}""", true);
        assertThat(saved.path("ok").asBoolean()).as(saved.toString()).isTrue();
        JsonNode live = injector.inject(chat(true), "OPENAI_CHAT", "/v1/chat/completions", "key-1", "tester/1.0");
        assertThat(live.path("messages").get(1).path("content").asString("")).startsWith("你好\n\n今天是 20");

        // The host calls back what became of the sections, and the panel shows it.
        JsonNode after = call("panel.state", "{}", false);
        assertThat(after.path("totals").path("requests").asInt()).isEqualTo(3);
        assertThat(after.path("totals").path("applied").asInt()).as("the plain request and the live one").isEqualTo(2);
        JsonNode activity = call("activity", "{}", false);
        assertThat(activity.path("events")).as("a request no rule matched leaves no event").hasSize(2);
        assertThat(activity.path("events").get(0).path("agent").asString("")).isEqualTo("tester/1.0");

        // The simulator runs the host's real merge.
        JsonNode simulated = call("simulate", "{\"protocol\":\"openai\",\"model\":\"gpt-4o\",\"system\":\"S\",\"user\":\"U\"}", false);
        assertThat(simulated.path("hostMerge").asBoolean()).isTrue();
        assertThat(simulated.path("user").size()).isEqualTo(2);

        // Reloading gives one provider again, never two; stopping takes the injection off the request path.
        runtime.action(ID, "reload", PluginTestSupport.call()).block();
        assertThat(hub.providers()).hasSize(1);
        assertThat(call("panel.state", "{}", false).path("rules")).as("the rules survive a reload").hasSize(2);
        runtime.action(ID, "stop", PluginTestSupport.call()).block();
        assertThat(hub.providers()).isEmpty();
        ObjectNode untouched = chat(false);
        assertThat(injector.inject(untouched, "OPENAI_CHAT", "/v1/chat/completions", "key-1", "")).isSameAs(untouched);
        assertThat(Files.isRegularFile(directory.resolve("data").resolve(ID).resolve("rules.jsonl"))).isTrue();
    }

    @Test
    void theSettingsOfTheFirstVersionBecomeARuleOnTheFirstStartAndAreNotReadAgain() throws Exception {
        runtime.install(upload(), PluginTestSupport.call()).block();
        runtime.configure(ID, "{\"enabled\":true,\"preset\":\"custom\",\"text\":\"旧版正文 {{model}}\","
            + "\"mode\":\"before\",\"models\":[\"gpt-4o\",\"claude-*\"],\"includeStreaming\":true}").block();
        runtime.action(ID, "start", PluginTestSupport.call()).block();

        JsonNode state = call("panel.state", "{}", false);
        assertThat(state.path("rules")).hasSize(1);
        JsonNode rule = state.path("rules").get(0);
        assertThat(rule.path("content").path("kind").asString("")).isEqualTo("text");
        assertThat(rule.path("mode").asString("")).isEqualTo("before");
        assertThat(rule.path("match").path("models")).extracting(JsonNode::asString).containsExactly("gpt-4o", "claude-*");
        assertThat(rule.path("match").path("streaming").asString("")).isEqualTo("any");
        JsonNode injected = injector.inject(chat(true), "OPENAI_CHAT", "/v1/chat/completions", "", "");
        assertThat(injected.path("messages").get(0).path("content").asString("")).isEqualTo("旧版正文 gpt-4o\n\n你是客服");

        // From now on the plugin's own store is the truth: a changed old setting is ignored on the next start.
        runtime.configure(ID, "{\"preset\":\"custom\",\"text\":\"改过的旧设置\"}").block();
        runtime.action(ID, "reload", PluginTestSupport.call()).block();
        JsonNode again = call("rule.get", "{\"id\":\"" + rule.path("id").asString("") + "\"}", false);
        assertThat(again.path("rule").path("content").path("text").asString("")).isEqualTo("旧版正文 {{model}}");
    }

    private JsonNode call(String command, String json, boolean write) {
        return mapper.readTree(runtime.moduleCall(ID, command, json).block().json());
    }

    private ObjectNode chat(boolean stream) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", "gpt-4o");
        body.put("stream", stream);
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", "你是客服");
        messages.addObject().put("role", "user").put("content", "你好");
        return body;
    }

    private FilePart upload() throws Exception {
        FilePart file = mock(FilePart.class);
        when(file.filename()).thenReturn("starry-prompt-inject-plugin.jar");
        byte[] bytes = Files.readAllBytes(JAR);
        when(file.content()).thenAnswer(i -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));
        when(file.delete()).thenReturn(Mono.empty());
        return file;
    }
}
