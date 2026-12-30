package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static tech.starryapi.plugin.PluginTestSupport.call;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.JacksonConfig;
import tech.starryapi.model.ModelCatalogProvider;
import tools.jackson.databind.ObjectMapper;

/** The panel side of a plugin's settings page: the {@code view} it names and the commands it lets the console send. */
class PluginModuleSettingsServiceTest {
    private final ObjectMapper json = JacksonConfig.newMapper();
    private final PluginRuntime runtime = mock(PluginRuntime.class);
    private final ModelCatalogProvider catalog = mock(ModelCatalogProvider.class);
    private final PluginModuleSettingsService service = new PluginModuleSettingsService(runtime, json, catalog);

    private PluginDtos.SettingSpec spec(String text) {
        return json.readValue(text, PluginDtos.SettingSpec.class);
    }

    private void running(PluginDtos.SettingSpec spec) {
        when(runtime.moduleSettingsAvailable("p-1")).thenReturn(true);
        when(runtime.settingSpec("p-1")).thenReturn(spec);
    }

    @Test
    void aSettingsFileCanNameAPanelAndTheCommandsItAccepts() {
        PluginDtos.SettingSpec spec = spec("""
            {"title":"提示词注入","group":"内容与界面","view":" prompt-injection ","hint":"h","assistant":false,
             "rpc":{"read":["panel.state"],"write":["rule.save"]},"fields":[]}""");

        assertThat(spec.view()).isEqualTo("prompt-injection");
        assertThat(spec.rpc().reads("panel.state")).isTrue();
        assertThat(spec.rpc().writes("rule.save")).isTrue();
        assertThat(spec.rpc().reads("rule.save")).isFalse();
        assertThat(spec.fields()).isEmpty();
    }

    @Test
    void anOlderSettingsFileStillReadsAndAcceptsNoCommands() {
        PluginDtos.SettingSpec spec = spec("""
            {"title":"T","group":"G","assistant":true,
             "fields":[{"key":"k","type":"select","label":"L","options":["a","b"]}]}""");

        assertThat(spec.view()).isEmpty();
        assertThat(spec.rpc().read()).isEmpty();
        assertThat(spec.rpc().write()).isEmpty();
        assertThat(spec.fields().getFirst().options()).containsExactly("a", "b");
    }

    @Test
    void theViewReachesTheConsoleOnlyWhenThePluginNamedOne() {
        var plain = new PluginDtos.ModuleSettings("p-1", "T", "", List.of(), Map.of(), List.of());
        var panel = new PluginDtos.ModuleSettings("p-1", "T", "", List.of(), Map.of(), List.of(), "prompt-injection");

        assertThat(json.writeValueAsString(plain)).doesNotContain("view");
        assertThat(json.writeValueAsString(panel)).contains("\"view\":\"prompt-injection\"");
    }

    @Test
    void aPanelGetsTheModelCatalogEvenThoughItHasNoModelFields() {
        ModelDtos.ModelSpec model = mock(ModelDtos.ModelSpec.class);
        when(model.id()).thenReturn("gpt-4o");
        when(model.name()).thenReturn("GPT-4o");
        when(model.provider()).thenReturn("OPENAI");
        when(catalog.models()).thenReturn(List.of(model));
        when(runtime.configuration("p-1")).thenReturn(Mono.just("{}"));

        running(spec("{\"title\":\"T\",\"view\":\"prompt-injection\",\"fields\":[]}"));
        PluginDtos.ModuleSettings panel = service.view("p-1").block();
        assertThat(panel.view()).isEqualTo("prompt-injection");
        assertThat(panel.models()).extracting(PluginDtos.ModelChoice::id).containsExactly("gpt-4o");

        running(spec("{\"title\":\"T\",\"fields\":[{\"key\":\"k\",\"type\":\"text\",\"label\":\"L\"}]}"));
        assertThat(service.view("p-1").block().models()).as("a plain form without model fields gets none").isEmpty();
    }

    @Test
    void aCommandTheSettingsFileDidNotListIsRefusedBeforeThePluginIsReached() {
        running(spec("{\"title\":\"T\",\"rpc\":{\"read\":[\"panel.state\"],\"write\":[\"rule.save\"]}}"));

        assertThatThrownBy(() -> service.rpc("p-1", new PluginDtos.ModuleRpc("health", "{}"), call()))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RPC_FORBIDDEN");
        assertThatThrownBy(() -> service.rpc("p-1", new PluginDtos.ModuleRpc("rule.delete", "{}"), call()))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RPC_FORBIDDEN");
        verify(runtime, never()).moduleCall(anyString(), anyString(), anyString());
    }

    @Test
    void aListedCommandIsPassedOnAndTheWriteOnesAreKnown() {
        running(spec("{\"title\":\"T\",\"rpc\":{\"read\":[\"panel.state\"],\"write\":[\"rule.save\"]}}"));
        when(runtime.moduleCall(anyString(), anyString(), anyString()))
            .thenReturn(Mono.just(new PluginDtos.DebugResult("{\"ok\":true}", 1)));

        assertThat(service.rpc("p-1", new PluginDtos.ModuleRpc("panel.state", "{}"), call()).block().json())
            .isEqualTo("{\"ok\":true}");
        service.rpc("p-1", new PluginDtos.ModuleRpc("rule.save", "{\"rule\":{}}"), call()).block();

        verify(runtime).moduleCall("p-1", "panel.state", "{}");
        verify(runtime).moduleCall("p-1", "rule.save", "{\"rule\":{}}");
        assertThat(service.writes("p-1", "rule.save")).isTrue();
        assertThat(service.writes("p-1", "panel.state")).isFalse();
        assertThat(service.writes("p-1", "rule.delete")).as("one it did not declare").isFalse();
        assertThat(service.writes("p-2", "rule.save")).as("a plugin that is not there").isFalse();
    }

    @Test
    void aRefusalInThePluginsAnswerIsToldToTheCall() {
        running(spec("{\"title\":\"T\",\"rpc\":{\"read\":[],\"write\":[\"rule.save\"]}}"));
        for (var answer : Map.of("{\"ok\":false,\"message\":\"private-answer\"}", "answer=\"ok=false\"", "{\"ok\":true}", "", "[1]", "",
            "{\"ok\":\"false\"}", "").entrySet()) {
            when(runtime.moduleCall(anyString(), anyString(), anyString())).thenReturn(Mono.just(new PluginDtos.DebugResult(answer.getKey(), 1)));
            var call = call();
            service.rpc("p-1", new PluginDtos.ModuleRpc("rule.save", "{}"), call).block();
            assertThat(call.succeeded().detail()).as(answer.getKey()).isEqualTo(answer.getValue());
        }
    }

    // ---- the values of the declared fields, and nothing else ----

    private static final String FIELDS = """
        {"title":"T","fields":[
          {"key":"enabled","type":"switch","label":"启用"},
          {"key":"interval","type":"number","label":"间隔","min":15,"max":3600,"default":60},
          {"key":"rate","type":"slider","label":"阈值","min":0,"max":2},
          {"key":"free","type":"number","label":"数量"},
          {"key":"url","type":"text","label":"地址","max":10},
          {"key":"prompt","type":"textarea","label":"提示词"},
          {"key":"kind","type":"select","label":"类型","options":["a","b"]},
          {"key":"model","type":"model","label":"模型"},
          {"key":"models","type":"models","label":"模型们"}]}""";

    /** What the page was answered when it saved. */
    private PluginDtos.ModuleSettings answered;

    /** The configuration as it would be stored after {@code body} is saved over {@code stored}. */
    private String saved(String stored, String body, PluginApiCall call) {
        running(spec(FIELDS));
        var config = new java.util.concurrent.atomic.AtomicReference<>(stored);
        when(runtime.saveModuleConfig(eq("p-1"), any())).thenAnswer(invocation -> Mono.fromSupplier(() -> {
            config.set(invocation.<java.util.function.UnaryOperator<String>>getArgument(1).apply(config.get()));
            // The plugin can be stopped as soon as this is stored.
            when(runtime.moduleSettingsAvailable("p-1")).thenReturn(false);
            return config.get();
        }));
        answered = service.save("p-1", json.readTree(body), call).block();
        return config.get();
    }

    @Test
    void thePageGetsTheDeclaredFieldsAndNotTheRestOfTheConfiguration() {
        running(spec(FIELDS));
        when(runtime.configuration("p-1")).thenReturn(Mono.just(
            "{\"enabled\":true,\"interval\":null,\"models\":[\"m\"],\"apiKey\":\"root-only-secret\",\"nested\":{\"token\":\"root-only-secret\"}}"));

        var page = service.view("p-1").block();

        assertThat(page.config()).isEqualTo(Map.of("enabled", true, "models", List.of("m")));
        assertThat(json.writeValueAsString(page)).doesNotContain("root-only-secret", "apiKey", "nested");
        for (String broken : new String[] {"", "[]", "{", "null"}) {
            when(runtime.configuration("p-1")).thenReturn(Mono.just(broken));
            assertThat(service.view("p-1").block().config()).as(broken).isEmpty();
        }
    }

    @Test
    void savingChangesTheDeclaredFieldsAndKeepsWhatIsOnNoPage() {
        var call = call();
        String config = saved("{\"enabled\":true,\"interval\":60,\"url\":\"old\",\"apiKey\":\"root-only-secret\"}",
            "{\"enabled\":true,\"interval\":120,\"url\":null,\"kind\":\"b\",\"models\":[\"x\",\"y\"]}", call);

        assertThat(json.readTree(config)).isEqualTo(json.readTree(
            "{\"enabled\":true,\"interval\":120,\"apiKey\":\"root-only-secret\",\"kind\":\"b\",\"models\":[\"x\",\"y\"]}"));
        assertThat(call.succeeded().detail()).as("which fields, and no value").isEqualTo("changed=interval,url,kind,models");
        assertThat(answered.config()).as("the page goes on with what is stored").isEqualTo(
            Map.of("enabled", true, "interval", 120, "kind", "b", "models", List.of("x", "y")));
        assertThat(json.writeValueAsString(answered)).doesNotContain("root-only-secret");
        var again = call();
        saved(config, "{\"interval\":120}", again);
        assertThat(again.succeeded().detail()).isEqualTo("changed=nothing");
    }

    /** Saving one switch used to round the numbers beside it. */
    @Test
    void theNumbersNobodyTouchedAreStoredAsTheyWere() {
        var call = call();
        String config = saved("{\"rate\":0.70,\"exact\":0.12345678901234567890123,\"big\":123456789012345678901234567890,\"enabled\":false}",
            "{\"enabled\":true,\"rate\":0.7}", call);
        assertThat(config).contains("\"exact\":0.12345678901234567890123", "\"big\":123456789012345678901234567890", "\"enabled\":true");
        assertThat(call.succeeded().detail()).as("0.7 is 0.70").isEqualTo("changed=enabled");
    }

    @Test
    void thereHasToBeAPageBeforeAnythingIsWrittenDown() {
        running(spec(FIELDS));
        service.requirePage("p-1").block();
        when(runtime.moduleSettingsAvailable("p-1")).thenReturn(false);
        assertThatThrownBy(() -> service.requirePage("p-1").block()).isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("PLUGIN_SETTINGS_UNAVAILABLE");
    }

    @Test
    void aFieldThePageDoesNotHaveIsRefusedAndNothingIsStored() {
        for (String body : new String[] {"{\"apiKey\":\"mine\"}", "{\"interval\":60,\"nested\":{}}", "{\"\":1}"}) {
            assertThatThrownBy(() -> saved("{}", body, call())).as(body).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PLUGIN_SETTINGS_INVALID");
        }
        for (String body : new String[] {"[]", "\"text\"", "1", "null"}) {
            assertThatThrownBy(() -> saved("{}", body, call())).as(body).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PLUGIN_SETTINGS_INVALID");
        }
        verify(runtime, never()).saveModuleConfig(anyString(), any());
    }

    @Test
    void aValueTheControlOfTheFieldCouldNotGiveIsRefused() {
        for (String body : new String[] {"{\"enabled\":\"yes\"}", "{\"enabled\":1}", "{\"interval\":14}", "{\"interval\":3601}",
            "{\"interval\":\"60\"}", "{\"rate\":2.1}", "{\"free\":1e999}", "{\"free\":-1e999}", "{\"url\":\"12345678901\"}", "{\"url\":{}}", "{\"kind\":\"c\"}", "{\"kind\":1}",
            "{\"model\":[]}", "{\"models\":\"x\"}", "{\"models\":[1]}", "{\"models\":[\"" + "x".repeat(257) + "\"]}",
            "{\"prompt\":\"" + "x".repeat(8001) + "\"}"}) {
            assertThatThrownBy(() -> saved("{}", body, call())).as(body).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PLUGIN_SETTINGS_INVALID");
        }
        verify(runtime, never()).saveModuleConfig(anyString(), any());
        assertThat(saved("{}", "{\"interval\":15,\"rate\":0.4,\"url\":\"1234567890\",\"model\":\"auto\",\"models\":[],\"prompt\":\"\"}", call()))
            .isEqualTo("{\"interval\":15,\"rate\":0.4,\"url\":\"1234567890\",\"model\":\"auto\",\"models\":[],\"prompt\":\"\"}");
    }

    @Test
    void aCallerThatGoesAwayDoesNotCancelTheCommandThatIsRunning() {
        running(spec("{\"title\":\"T\",\"rpc\":{\"read\":[\"panel.state\"],\"write\":[]}}"));
        java.util.concurrent.atomic.AtomicInteger subscribed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger cancelled = new java.util.concurrent.atomic.AtomicInteger();
        reactor.core.publisher.Sinks.One<PluginDtos.DebugResult> finish = reactor.core.publisher.Sinks.one();
        when(runtime.moduleCall(anyString(), anyString(), anyString()))
            .thenReturn(finish.asMono().doOnSubscribe(ignored -> subscribed.incrementAndGet())
                .doOnCancel(cancelled::incrementAndGet));

        reactor.core.Disposable browser = service.rpc("p-1", new PluginDtos.ModuleRpc("panel.state", "{}"), call())
            .subscribe();
        browser.dispose();

        assertThat(subscribed.get()).as("the command was started").isEqualTo(1);
        assertThat(cancelled.get()).as("the browser leaving does not cancel it").isZero();
        finish.tryEmitValue(new PluginDtos.DebugResult("{}", 1));
        assertThat(cancelled.get()).isZero();
    }

    @Test
    void thereIsNothingToCallWhenThePluginIsNotRunningOrHasNoSettingsPage() {
        when(runtime.moduleSettingsAvailable("p-1")).thenReturn(false);

        assertThatThrownBy(() -> service.rpc("p-1", new PluginDtos.ModuleRpc("panel.state", "{}"), call()))
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_SETTINGS_UNAVAILABLE");
    }
}
