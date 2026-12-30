package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static tech.starryapi.account.allocation.AccountFailureScope.CAPACITY_ACCOUNT;
import static tech.starryapi.account.allocation.AccountFailureScope.CAPACITY_MODEL;
import static tech.starryapi.account.allocation.AccountFailureScope.CREDENTIAL;
import static tech.starryapi.account.allocation.AccountFailureScope.PROVIDER_POOL;
import static tech.starryapi.account.allocation.AccountFailureScope.REQUEST;
import static tech.starryapi.account.allocation.AccountFailureScope.TRANSPORT;
import static tech.starryapi.account.allocation.AccountFailureScope.UNKNOWN;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.account.AccountPoolRequestContext;
import tech.starryapi.account.AccountPoolService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.account.allocation.AccountFailureScope;
import tech.starryapi.common.ApiException;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.egress.EgressException;
import tech.starryapi.egress.EgressFailure;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.model.ModelDtos;
import tech.starryapi.platform.core.PlatformCompletionResult;
import tech.starryapi.platform.core.PlatformUsage;
import tech.starryapi.platform.upstream.UpstreamException;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginVendorRouting;
import tech.starryapi.proxy.WorkBuddyClassifierProbe;
import tech.starryapi.proxy.WorkBuddyClassifierProbe.Verdict;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Loads the packaged WorkBuddy plugin the way an administrator would and runs it against the real classes of the host that consume
 * what it does: the plugin runtime and its PF4J class loader, the plugin context, the upstream table, the {@code plugin://}
 * transport, the plugin egress, the console's panel rpc, the OpenAI upstream client and the failure classifier. It is the one test
 * that proves the shipped JAR still fits those seams; everything below it is tested with fakes on either side. The plugin lives
 * outside this repository, so the test is skipped when its JAR has not been built ({@code ./gradlew :plugin-workbuddy:jar}).
 *
 * <p>The edges are fakes on loopback: the host's administration API ({@link FakeHostAdmin}, which keeps the real rules of the model
 * catalog and the account pool) and the Tencent service ({@link FakeTencent}), which the plugin reaches only through the operator's
 * {@code overrides.json}. Nothing leaves the machine and nothing touches {@code ~/.starry-api}. Each test has a runtime, a plugin
 * data directory and both fakes of its own ({@link WorkBuddyRig}).
 *
 * <p>The whole class takes about a minute; two tests wait on the plugin's real timers: the first automatic registration of the known
 * models (8 s after the start) and the 30 s keep-alive of a non-streaming answer that outlasts the host's silence limit (33 s).
 */
@Timeout(120)
class WorkBuddyPluginJarTest {

    private static final String ID = WorkBuddyRig.ID;
    private static final String VENDOR = WorkBuddyRig.VENDOR;
    private static final String CHAT = FakeTencent.CHAT_PATH;

    /** Words in a prompt and in an answer that must never turn up in a log, an exception or a panel reply. */
    private static final String PROMPT = "PROMPT-MARKER-7f3a tell me a story";
    private static final String OUTPUT = "OUTPUT-MARKER-91bc";
    /** A phrase of the upstream's own words: what the plugin says to the host is never a copy of it. */
    private static final String RAW = "UPSTREAM-RAW-4d2e";
    /** What the host's classifier takes for a credential that is gone for good. */
    private static final List<String> PERMANENT_WORDS = List.of("token_revoked", "token revoked", "token_invalidated", "organization disabled",
        "account disabled", "credential has been revoked", "access permanently revoked");

    /** The models the plugin registers before it has an account (contract section 7). */
    private static final List<String> KNOWN = List.of(
        "fast-model", "balanced-model", "deep-model", "primary-model", "default-model",
        "hy4-preview", "hy4-preview-x", "hy3", "hy3-x", "hy3-preview",
        "deepseek-v4-flash", "deepseek-v4.1-flash", "deepseek-v4.1-flash-sg", "deepseek-v4-pro",
        "glm-5.3", "glm-5.3-flash", "glm-5.2", "glm-5.1", "glm-5v-turbo",
        "kimi-k3", "kimi-k3.1-pro", "kimi-k3.1-pro-highspeed", "kimi-k2.8-preview", "kimi-k2.7", "kimi-k2.6", "kimi-k2.5",
        "minimax-m3", "minimax-m3.1-flash",
        "gpt-6-astra", "gpt-6-sol", "gpt-6-luna", "gpt-6.1-sol", "gpt-5.6-sol", "gpt-5.6-terra", "gpt-5.6-luna", "gpt-5.5",
        "gpt-5.4", "gpt-5.3-codex",
        "gemini-3.8-flash", "gemini-3.5-flash",
        "grok-4.7");

    /** The context windows the contract lists for them; the others have none. */
    private static final Map<String, Integer> WINDOWS = Map.ofEntries(
        Map.entry("hy4-preview", 1_000_000), Map.entry("hy4-preview-x", 1_000_000), Map.entry("hy3", 192_000),
        Map.entry("hy3-preview", 262_144), Map.entry("deepseek-v4-flash", 1_000_000), Map.entry("deepseek-v4.1-flash", 1_000_000),
        Map.entry("deepseek-v4-pro", 1_000_000), Map.entry("glm-5.3", 1_000_000), Map.entry("glm-5.3-flash", 1_000_000),
        Map.entry("glm-5.2", 1_000_000), Map.entry("glm-5.1", 200_000), Map.entry("glm-5v-turbo", 200_000),
        Map.entry("kimi-k3", 1_048_576), Map.entry("kimi-k2.8-preview", 1_048_576), Map.entry("kimi-k2.7", 256_000),
        Map.entry("kimi-k2.6", 256_000), Map.entry("kimi-k2.5", 164_000), Map.entry("minimax-m3", 512_000),
        Map.entry("gpt-6-astra", 1_050_000), Map.entry("gpt-5.6-sol", 1_050_000), Map.entry("gpt-5.6-terra", 1_050_000),
        Map.entry("gpt-5.6-luna", 1_050_000), Map.entry("gpt-5.5", 1_050_000), Map.entry("gpt-5.4", 1_050_000),
        Map.entry("gpt-5.3-codex", 400_000), Map.entry("gemini-3.5-flash", 1_048_576));

    @TempDir Path directory;
    private WorkBuddyRig rig;

    @BeforeEach
    void setup() throws Exception {
        assumeTrue(Files.isRegularFile(WorkBuddyRig.JAR), "build the plugin first: ./gradlew :plugin-workbuddy:jar (" + WorkBuddyRig.JAR + ")");
        rig = new WorkBuddyRig(directory);
    }

    @AfterEach
    void cleanup() {
        if (rig != null) {
            rig.close();
            // Whatever the test did, nothing of the plugin keeps a thread once the runtime has shut down.
            awaitNoThreadNamed("plugin-workbuddy");
        }
    }

    // ================================================================== 1. install, start, register

    @Test
    void thePackagedPluginInstallsStartsRegistersItsUpstreamAndShipsItsPanel() throws Exception {
        rig.install();
        assertThat(rig.runtime.list().block()).singleElement().satisfies(plugin -> {
            assertThat(plugin.id()).isEqualTo(ID);
            assertThat(plugin.version()).isEqualTo("1.0.0");
            assertThat(plugin.state()).isEqualTo("STOPPED");
        });
        assertThat(rig.hub.isEmpty()).as("an installed plugin that is not running serves nothing").isTrue();

        rig.pointAtTheFakeService();
        rig.start();

        assertThat(rig.state()).isEqualTo("STARTED");
        assertThat(rig.runtime.restartRequired()).isFalse();
        // The upstream table: one registration, by the plugin's id, for the vendor of its models, and its own class.
        assertThat(rig.registry.events).containsExactly("register " + ID + " " + VENDOR);
        PluginUpstreamHub.Entry entry = rig.hub.byOwner(ID).orElseThrow();
        assertThat(entry.owner()).isEqualTo(ID);
        assertThat(entry.vendor()).isEqualTo(VENDOR);
        assertThat(rig.hub.byVendor("workbuddy")).as("the vendor is found without regard to case").containsSame(entry);
        assertThat(rig.hub.isVendor(VENDOR)).isTrue();
        assertThat(rig.hub.hasEverRegistered(VENDOR)).isTrue();
        assertThat(entry.upstream().getClass().getName()).isEqualTo("dev.starry.workbuddy.ChatGateway");
        assertThat(entry.upstream().getClass().getClassLoader()).as("the plugin's class loader, not the host's")
            .isNotSameAs(PluginUpstreamHub.class.getClassLoader());

        // What the plugin ships in web/settings.json: no settings page of its own (the console puts WorkBuddy's login, import
        // and per-account actions in the account management and its sync and settings in the model management), only the
        // commands those pages may send it.
        PluginDtos.SettingSpec spec = rig.runtime.settingSpec(ID);
        assertThat(spec.title()).as("no title: nothing in the settings navigation").isNullOrEmpty();
        assertThat(spec.view()).as("and no panel of the console's that takes a whole settings page").isEmpty();
        assertThat(spec.fields()).isEmpty();
        assertThat(spec.rpc().reads("panel.state")).isTrue();
        for (String write : List.of("login.start", "login.check", "login.cancel", "account.import", "account.refresh", "account.check",
            "account.remove", "account.register", "models.sync", "settings.save")) {
            assertThat(spec.rpc().writes(write)).as(write).isTrue();
            assertThat(spec.rpc().reads(write)).as(write + " is a write").isFalse();
        }
        assertThat(spec.rpc().reads("health")).as("a debug command stays out of the panel").isFalse();
        assertThat(spec.rpc().writes("health")).isFalse();
        assertThat(rig.runtime.moduleSettingsAvailable(ID)).as("the commands work although there is no page").isTrue();
        assertThat(rig.runtime.settingPages()).as("the plugin is not listed under System settings").isEmpty();
        assertThatThrownBy(() -> rig.panel("health")).isInstanceOf(ApiException.class).extracting("code")
            .isEqualTo("PLUGIN_RPC_FORBIDDEN");

        // The state as the console reads it, through the console's own service.
        JsonNode state = rig.panelState();
        assertThat(state.path("ok").asBoolean()).as(state.toString()).isTrue();
        assertThat(state.path("plugin").path("hostSupport").asBoolean()).isTrue();
        assertThat(state.path("plugin").path("registered").asBoolean()).isTrue();
        assertThat(state.path("plugin").path("note").asString("")).isEmpty();
        assertThat(state.path("plugin").path("version").asString("")).isEqualTo("1.0.0");
        assertThat(state.path("vendor").path("name").asString("")).isEqualTo(VENDOR);
        assertThat(state.path("vendor").path("modelPrefix").asString("")).isEqualTo("workbuddy-");
        assertThat(state.path("accounts")).isEmpty();
        assertThat(state.path("settings").path("autoSync").asBoolean()).isTrue();
        assertThat(state.path("settings").path("syncIntervalMinutes").asInt()).isEqualTo(360);
        assertThat(state.path("settings").path("allowDataUse").asBoolean(true)).as("the privacy default").isFalse();
    }

    @Test
    void withoutAnAccountTheKnownModelsAreRegisteredByThePeriodicTaskAndTheAdministratorsEditsAreKept() throws Exception {
        rig.installAndStart();

        // Nobody asked for it: the plugin's own periodic task puts the vendor and the built-in known models in the catalog.
        WorkBuddyRig.await(Duration.ofSeconds(40), "the first automatic registration of the known models",
            () -> rig.admin.callsTo("PUT", "/admin/models").size() >= KNOWN.size());
        WorkBuddyRig.await(Duration.ofSeconds(20), "the sync to be recorded",
            () -> rig.panelState().path("models").path("lastSyncOk").asBoolean(false));
        // A sync that is asked for while another is finishing is answered with the result of that one: let the first one end.
        JsonNode settled = rig.panel("models.sync", "{\"force\":false}");
        assertThat(settled.path("ok").asBoolean()).as(settled.toString()).isTrue();

        Set<String> registered = new TreeSet<>();
        for (ObjectNode model : rig.admin.modelsOf(VENDOR)) {
            String id = model.path("id").asString("");
            assertThat(id).startsWith("workbuddy-");
            String upstream = id.substring("workbuddy-".length());
            registered.add(upstream);
            assertThat(model.path("id").asString("")).as("lower case").isEqualTo(id.toLowerCase());
            assertThat(model.path("name").asString("")).isEqualTo(upstream);
            assertThat(model.path("provider").asString("")).isEqualTo(VENDOR);
            assertThat(model.path("targetModelId").asString("")).as("without the prefix, for the price list").isEqualTo(upstream);
            assertThat(model.path("requestFormat").asString("")).isEqualTo("OPENAI_CHAT_COMPLETIONS");
            assertThat(model.path("endpoint").asString("")).isEqualTo("/v1/chat/completions");
            assertThat(model.path("enabled").asBoolean()).isTrue();
            assertThat(model.path("builtIn").asBoolean(true)).isFalse();
            assertThat(model.path("badgeColor").asString("")).isEqualTo("#2F6FED");
            assertThat(model.path("icon").asString("")).startsWith("data:image/svg+xml,");
            assertThat(model.path("icon").asString("").length()).isLessThanOrEqualTo(512);
        }
        assertThat(registered).containsExactlyInAnyOrderElementsOf(KNOWN);
        assertThat(rig.admin.model("workbuddy-glm-5.2").path("family").asString("")).isEqualTo("GLM");
        assertThat(rig.admin.model("workbuddy-gpt-5.5").path("family").asString("")).isEqualTo("GPT");
        assertThat(rig.admin.model("workbuddy-kimi-k3").path("family").asString("")).isEqualTo("Kimi");
        assertThat(rig.admin.model("workbuddy-deepseek-v4-pro").path("family").asString("")).isEqualTo("DeepSeek");
        assertThat(rig.admin.model("workbuddy-minimax-m3").path("family").asString("")).isEqualTo("MiniMax");
        assertThat(rig.admin.model("workbuddy-gemini-3.5-flash").path("family").asString("")).isEqualTo("Gemini");
        assertThat(rig.admin.model("workbuddy-grok-4.7").path("family").asString("")).isEqualTo("Other");

        List<FakeHostAdmin.Call> puts = rig.admin.callsTo("PUT", "/admin/models");
        assertThat(puts).hasSize(KNOWN.size()).allSatisfy(call -> {
            assertThat(call.authenticated()).as("the session the context made for Root").isTrue();
            assertThat(call.status()).isEqualTo(200);
        });
        for (FakeHostAdmin.Call put : puts) {
            String upstream = put.body().path("id").asString("").substring("workbuddy-".length());
            if (WINDOWS.containsKey(upstream)) {
                assertThat(put.body().path("contextWindow").asInt()).as(upstream).isEqualTo(WINDOWS.get(upstream));
            } else {
                assertThat(put.body().has("contextWindow")).as(upstream + " has no known window").isFalse();
            }
        }
        assertThat(puts.stream().filter(call -> call.body().has("badgeColor")).count())
            .as("the color goes with the first model only: after that the host has the vendor, and each upsert would repaint it").isEqualTo(1);

        JsonNode models = rig.panelState().path("models");
        assertThat(models.path("count").asInt()).isEqualTo(KNOWN.size());
        assertThat(models.path("enabled").asInt()).isEqualTo(KNOWN.size());
        assertThat(models.path("unpricedCount").asInt()).as("the fake price list knows none of them").isEqualTo(KNOWN.size());
        assertThat(models.path("hostCatalogRoom").asInt()).isEqualTo(FakeHostAdmin.LIMIT - KNOWN.size());

        // An administrator repaints the vendor, switches a model off, renames one and deletes one in the console; one model gets a price.
        rig.admin.recolor(VENDOR, "#112233");
        rig.admin.setEnabled("workbuddy-hy3", false);
        rig.admin.rename("workbuddy-glm-5.2", "My GLM");
        rig.admin.deleteModel("workbuddy-grok-4.7");
        rig.admin.price("workbuddy-kimi-k3");
        int before = rig.admin.callsTo("PUT", "/admin/models").size();

        JsonNode plain = rig.panel("models.sync", "{\"force\":false}");
        assertThat(plain.path("ok").asBoolean()).as(plain.toString()).isTrue();
        assertThat(plain.path("added").asInt()).as("what the administrator deleted does not come back").isZero();
        JsonNode afterwards = rig.panelState().path("models");
        assertThat(afterwards.path("count").asInt()).isEqualTo(KNOWN.size() - 1);
        assertThat(afterwards.path("enabled").asInt()).as("one of them is switched off").isEqualTo(KNOWN.size() - 2);
        assertThat(afterwards.path("unpriced")).extracting(id -> id.asString("")).doesNotContain("kimi-k3").contains("glm-5.2");
        assertThat(afterwards.path("hostCatalogRoom").asInt()).isEqualTo(FakeHostAdmin.LIMIT - (KNOWN.size() - 1));
        assertThat(rig.admin.callsTo("PUT", "/admin/models")).as("nothing is written again").hasSize(before);
        assertThat(rig.admin.model("workbuddy-grok-4.7")).isNull();
        assertThat(rig.admin.model("workbuddy-hy3").path("enabled").asBoolean()).isFalse();

        JsonNode forced = rig.panel("models.sync", "{\"force\":true}");
        assertThat(forced.path("ok").asBoolean()).as(forced.toString()).isTrue();
        assertThat(forced.path("added").asInt()).as("the one that was deleted").isEqualTo(1);
        assertThat(rig.admin.model("workbuddy-grok-4.7")).isNotNull();
        assertThat(rig.admin.model("workbuddy-hy3").path("enabled").asBoolean()).as("a switch-off survives a re-registration").isFalse();
        assertThat(rig.admin.model("workbuddy-glm-5.2").path("name").asString("")).as("registered again as a whole").isEqualTo("glm-5.2");
        assertThat(rig.admin.modelsOf(VENDOR)).as("the administrator's color survives: it is never sent again").allSatisfy(
            model -> assertThat(model.path("badgeColor").asString("")).isEqualTo("#112233"));
    }

    @Test
    void aCatalogThatIsAlmostFullTakesWhatFitsAndAnAnswerOfLimitExceededEndsTheSyncWithoutDamage() throws Exception {
        // 460 custom models of other vendors, and 30 built-in models an administrator has changed: the host counts 490 customizations
        // of 500, and the plugin can see only the 460 (a customized built-in model is listed as a built-in one).
        for (int index = 0; index < 460; index++) {
            rig.admin.addCustom("other-" + index, "Other", "#445566");
        }
        for (int index = 0; index < 30; index++) {
            rig.admin.addBuiltIn("builtin-" + index, "OpenAI");
            rig.admin.customizeBuiltIn("builtin-" + index);
        }
        assertThat(rig.admin.customizationCount()).isEqualTo(490);
        rig.installAndStart();

        JsonNode sync = rig.panel("models.sync", "{\"force\":false}");

        // It believed there was room for 40 and the host took 10: the 11th is MODEL_CATALOG_LIMIT_EXCEEDED, which ends the sync.
        assertThat(sync.path("ok").asBoolean()).as(sync.toString()).isFalse();
        assertThat(sync.path("code").asString("")).isEqualTo("host");
        assertThat(rig.admin.modelsOf(VENDOR)).hasSize(10);
        assertThat(rig.admin.customizationCount()).isEqualTo(FakeHostAdmin.LIMIT);
        List<FakeHostAdmin.Call> puts = rig.admin.callsTo("PUT", "/admin/models");
        assertThat(puts).hasSize(11);
        assertThat(puts.getLast().status()).isEqualTo(400);
        JsonNode state = rig.panelState();
        assertThat(state.path("models").path("lastSyncOk").asBoolean(true)).isFalse();
        assertThat(state.path("plugin").path("registered").asBoolean()).as("the plugin itself is fine").isTrue();
        assertThat(rig.state()).isEqualTo("STARTED");
        assertThat(rig.runtime.restartRequired()).isFalse();
        // The ten that went in stay in: a later sync does not write them again, and meets the limit again at the first new one.
        int written = rig.admin.callsTo("PUT", "/admin/models").size();
        Set<String> inBefore = new TreeSet<>();
        rig.admin.modelsOf(VENDOR).forEach(model -> inBefore.add(model.path("id").asString("")));
        rig.admin.deleteModel("other-0");
        JsonNode again = rig.panel("models.sync", "{\"force\":false}");
        assertThat(again.path("ok").asBoolean()).as(again.toString()).isFalse();
        List<String> tried = rig.admin.callsTo("PUT", "/admin/models").stream().skip(written)
            .map(call -> call.body().path("id").asString("")).toList();
        assertThat(tried).as("one more fits, and the next is refused").hasSize(2);
        assertThat(tried).as("only models that were not registered before are tried").doesNotContainAnyElementsOf(inBefore);
        assertThat(rig.admin.customizationCount()).isEqualTo(FakeHostAdmin.LIMIT);
    }

    // ================================================================== 2. login through the panel

    @Test
    void aLoginInThePanelBecomesAnAccountTheHostCanUseWhileTheRealTokensStayInThePluginsDataDirectory() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "测试用户", "glm-5.2", "hy3", "foo-bar-1");
        alice.hidden = List.of("hidden-model-9");

        JsonNode started = rig.panel("login.start", "{\"site\":\"cn\"}");
        assertThat(started.path("ok").asBoolean()).as(started.toString()).isTrue();
        JsonNode login = started.path("login");
        assertThat(login.path("status").asString("")).isEqualTo("pending");
        assertThat(login.path("authUrl").asString("")).as("the link the user opens in the browser")
            .isEqualTo(rig.tencent.base() + "/login?state=" + rig.tencent.stateSecrets.getFirst());
        FakeTencent.Call stateCall = rig.tencent.callsTo(FakeTencent.STATE_PATH).getFirst();
        assertThat(stateCall.method()).isEqualTo("POST");
        assertThat(stateCall.query()).isEqualTo("platform=workbuddy");
        assertThat(stateCall.header("user-agent")).startsWith("WorkBuddy/");
        assertThat(stateCall.header("x-domain")).isEqualTo("www.workbuddy.cn");
        assertThat(stateCall.header("x-product")).isEqualTo("SaaS");

        String loginId = login.path("loginId").asString("");
        JsonNode waiting = rig.panel("login.check", "{\"loginId\":\"" + loginId + "\"}");
        assertThat(waiting.path("login").path("status").asString("")).as("the user has not finished yet").isEqualTo("pending");
        assertThat(rig.panelState().path("accounts")).isEmpty();
        assertThat(rig.admin.callsTo("POST", "/admin/accounts")).isEmpty();

        rig.tencent.approve(alice);
        Instant before = Instant.now();
        JsonNode done = rig.panel("login.check", "{\"loginId\":\"" + loginId + "\"}");
        assertThat(done.path("login").path("status").asString("")).as(done.toString()).isEqualTo("done");
        assertThat(done.path("login").has("authUrl")).as("a finished login has no link").isFalse();
        String accountId = done.path("login").path("accountId").asString("");
        assertThat(accountId).isEqualTo("wb-10001");
        rig.awaitSynced(accountId, before);

        // The panel: the account, signed in.
        JsonNode account = rig.accountOnPanel(accountId);
        assertThat(account.path("uid").asString("")).isEqualTo("10001");
        assertThat(account.path("nickname").asString("")).isEqualTo("测试用户");
        assertThat(account.path("site").asString("")).isEqualTo("cn");
        assertThat(account.path("realm").asString("")).isEqualTo("cn");
        assertThat(account.path("status").asString("")).isEqualTo("ok");
        assertThat(account.path("hostRegistered").asBoolean()).isTrue();
        assertThat(account.path("models").asInt()).as("glm-5.2, hy3 and foo-bar-1: the menu, not the hidden model").isEqualTo(3);
        assertThat(Instant.parse(account.path("expiresAt").asString(""))).isAfter(Instant.now().plus(Duration.ofDays(59)));

        // The host: an ordinary custom-vendor account, with a placeholder where the token would be.
        ObjectNode hostAccount = rig.admin.account(accountId);
        assertThat(hostAccount.path("provider").asString("")).isEqualTo(VENDOR);
        assertThat(hostAccount.path("authMethod").asString("")).isEqualTo("api-key");
        assertThat(hostAccount.path("baseUrl").asString("")).isEqualTo("plugin://workbuddy/" + accountId + "/v1");
        assertThat(hostAccount.path("upstreamAccountId").asString("")).isEqualTo("10001");
        assertThat(hostAccount.path("region").asString("")).isEqualTo("cn");
        assertThat(hostAccount.path("badgeColor").asString("")).isEqualTo("#2F6FED");
        assertThat(hostAccount.path("enabled").asBoolean()).isTrue();
        List<FakeHostAdmin.Call> creations = rig.admin.callsTo("POST", "/admin/accounts");
        assertThat(creations).hasSize(1);
        JsonNode created = creations.getFirst().body();
        assertThat(creations.getFirst().authenticated()).isTrue();
        assertThat(created.path("accountId").asString("")).isEqualTo(accountId);
        String placeholder = created.path("accessToken").asString("");
        assertThat(placeholder).as("a random placeholder: the host wants a token, and the real one is not for it").matches("[0-9a-f]{32}");
        assertThat(alice.issued).doesNotContain(placeholder);
        assertThat(created.toString()).doesNotContain(alice.accessToken()).doesNotContain(alice.refreshToken());
        assertThat(created.has("refreshToken")).isFalse();
        assertThat(rig.admin.placeholderOf(accountId)).isEqualTo(placeholder);

        // The real credentials: in the data directory, readable by the plugin's user only.
        Path file = rig.dataDir.resolve("accounts").resolve(accountId + ".json");
        assertThat(file).isRegularFile();
        String stored = Files.readString(file);
        assertThat(stored).contains(alice.accessToken()).contains(alice.refreshToken()).doesNotContain(placeholder);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwx------");
        }

        // The model sync the login started: the catalog of the account was fetched with its own token, and what was new went in.
        FakeTencent.Call config = rig.tencent.callsTo(FakeTencent.CONFIG_PATH).getFirst();
        assertThat(config.header("authorization")).isEqualTo("Bearer " + alice.accessToken());
        assertThat(config.header("x-user-id")).isEqualTo("10001");
        assertThat(rig.tencent.callsTo(FakeTencent.PERSONAL_PATH)).isNotEmpty();
        ObjectNode added = rig.admin.model("workbuddy-foo-bar-1");
        assertThat(added).as("a model of the menu that the plugin did not know").isNotNull();
        assertThat(added.path("name").asString("")).isEqualTo("Foo Bar 1");
        assertThat(added.path("contextWindow").asInt()).isEqualTo(200_000);
        assertThat(added.path("targetModelId").asString("")).isEqualTo("foo-bar-1");
        assertThat(added.path("description").asString("")).contains("foo-bar-1");
        assertThat(rig.admin.model("workbuddy-hidden-model-9")).as("in the platform catalog but in no menu").isNull();
        assertThat(rig.admin.model("workbuddy-glm-5.2")).as("the known models went in with it").isNotNull();

        // The balance, and a refresh that rotates the tokens: the new pair is written before anything uses it.
        JsonNode checked = rig.panel("account.check", "{\"accountId\":\"" + accountId + "\"}");
        assertThat(checked.path("ok").asBoolean()).as(checked.toString()).isTrue();
        assertThat(checked.path("account").path("credits").path("remaining").asLong()).isEqualTo(80);
        assertThat(checked.path("account").path("credits").path("total").asLong()).isEqualTo(100);
        String oldAccess = alice.accessToken();
        String oldRefresh = alice.refreshToken();
        JsonNode refreshed = rig.panel("account.refresh", "{\"accountId\":\"" + accountId + "\"}");
        assertThat(refreshed.path("ok").asBoolean()).as(refreshed.toString()).isTrue();
        FakeTencent.Call refresh = rig.tencent.callsTo(FakeTencent.REFRESH_PATH).getFirst();
        assertThat(refresh.header("x-refresh-token")).isEqualTo(oldRefresh);
        assertThat(refresh.header("authorization")).isEqualTo("Bearer " + oldAccess);
        assertThat(alice.generation()).isEqualTo(2);
        String rotated = Files.readString(file);
        assertThat(rotated).contains(alice.accessToken()).contains(alice.refreshToken()).doesNotContain(oldAccess).doesNotContain(oldRefresh);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
    }

    /**
     * The way WorkBuddy Manager moves accounts: the files it writes (nested, with a device token and a route name of its own),
     * several of them in the {"accounts": [...]} wrapper, one of them written flat with snake case keys and the expiry as a string.
     */
    @Test
    void aWorkBuddyManagerExportIsImportedThroughThePanelAndNothingOfItsDeviceTokenIsKept() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity first = rig.tencent.identity("10101", "管理器一号", "glm-5.2", "hy3");
        FakeTencent.Identity second = rig.tencent.identity("10102", "管理器二号", "glm-5.2", "hy3");
        first.rotate();
        second.rotate();
        long expires = Instant.now().plus(Duration.ofDays(30)).getEpochSecond();
        String nestedFile = "{\"account\":{\"uid\":\"10101\",\"enterpriseId\":\"\",\"nickname\":\"管理器一号\"},"
            + "\"auth\":{\"accessToken\":\"" + first.accessToken() + "\",\"refreshToken\":\"" + first.refreshToken() + "\",\"expiresAt\":" + expires
            + ",\"domain\":\"copilot.tencent.com\",\"realm\":\"cn\"},\"device_token\":\"DEVICE-SECRET-ONE\",\"proxy\":\"route-a\",\"weight\":3}";
        String flatFile = "{\"uid\":\"10102\",\"nickname\":\"管理器二号\",\"access_token\":\"" + second.accessToken() + "\",\"refresh_token\":\""
            + second.refreshToken() + "\",\"expires_at\":\"" + expires + "\"}";
        String text = "{\"accounts\":[" + nestedFile + "," + flatFile + "]}";

        Instant before = Instant.now();
        JsonNode reply = rig.panel("account.import", rig.mapper.createObjectNode().put("text", text).toString());

        assertThat(reply.path("ok").asBoolean()).as(reply.toString()).isTrue();
        assertThat(reply.path("skipped")).isEmpty();
        assertThat(reply.path("imported")).extracting(item -> item.path("accountId").asString(""))
            .containsExactly("wb-10101", "wb-10102");
        rig.awaitSynced("wb-10101", before);
        rig.awaitSynced("wb-10102", before);
        for (String accountId : List.of("wb-10101", "wb-10102")) {
            JsonNode account = rig.accountOnPanel(accountId);
            assertThat(account.path("status").asString("")).as(account.toString()).isEqualTo("ok");
            assertThat(account.path("site").asString("")).isEqualTo("cn");
            assertThat(account.path("hostRegistered").asBoolean()).isTrue();
            assertThat(Instant.parse(account.path("expiresAt").asString(""))).isAfter(Instant.now().plus(Duration.ofDays(29)));
            assertThat(rig.admin.account(accountId).path("baseUrl").asString("")).isEqualTo("plugin://workbuddy/" + accountId + "/v1");
        }
        // The tokens of both went to the data directory; the device token, the route name and the weight went nowhere.
        String stored = Files.readString(rig.dataDir.resolve("accounts").resolve("wb-10101.json"));
        assertThat(stored).contains(first.accessToken()).contains(first.refreshToken())
            .doesNotContain("DEVICE-SECRET").doesNotContain("route-a");
        assertThat(Files.readString(rig.dataDir.resolve("accounts").resolve("wb-10102.json"))).contains(second.accessToken());
        // Neither the reply nor the panel nor the host ever saw a token or the device token.
        StringBuilder seen = new StringBuilder(reply.toString()).append(rig.panelState());
        rig.admin.callsTo("POST", "/admin/accounts").forEach(call -> seen.append(call.body()));
        assertThat(seen.toString()).doesNotContain("DEVICE-SECRET").doesNotContain(first.accessToken()).doesNotContain(first.refreshToken())
            .doesNotContain(second.accessToken()).doesNotContain(second.refreshToken());
        // Imported again, the same files change nothing (the credentials are not older than what is stored, and are the same).
        JsonNode again = rig.panel("account.import", rig.mapper.createObjectNode().put("text", text).toString());
        assertThat(again.path("imported")).hasSize(2);
        assertThat(again.path("skipped")).isEmpty();
        assertThat(rig.panelState().path("accounts")).hasSize(2);
    }

    // ================================================================== 3. chat round trip

    @Test
    void aChatTravelsFromTheHostsClientThroughTheTransportThePluginAndTheEgressToTheServiceAndBack() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        String placeholder = rig.admin.placeholderOf(accountId);

        // (a) The raw round trip: the host's web client, a plugin:// URL, a JSON chat body, the placeholder as bearer.
        rig.tencent.chat = FakeTencent.answeringInPieces(structuredAnswer());
        ObjectNode request = rig.mapper.createObjectNode();
        request.put("model", "workbuddy-glm-5.2");
        request.put("stream", false);
        request.put("max_completion_tokens", 256);
        var messages = request.putArray("messages");
        messages.addObject().put("role", "developer").put("content", "Be terse.");
        messages.addObject().put("role", "user").put("content", PROMPT);
        JsonNode answer = post(accountId, request, placeholder);

        assertThat(answer.path("object").asString("")).isEqualTo("chat.completion");
        assertThat(answer.path("model").asString("")).as("the model as the caller wrote it").isEqualTo("workbuddy-glm-5.2");
        JsonNode choice = answer.path("choices").get(0);
        assertThat(choice.path("finish_reason").asString("")).isEqualTo("tool_calls");
        assertThat(choice.path("message").path("role").asString("")).isEqualTo("assistant");
        assertThat(choice.path("message").path("content").asString("")).isEqualTo("Hello from " + OUTPUT + ".");
        assertThat(choice.path("message").path("reasoning_content").asString("")).isEqualTo("Let me think. The user wants a story.");
        JsonNode call = choice.path("message").path("tool_calls").get(0);
        assertThat(choice.path("message").path("tool_calls")).hasSize(1);
        assertThat(call.path("id").asString("")).isEqualTo("call_abc");
        assertThat(call.path("type").asString("")).isEqualTo("function");
        assertThat(call.path("function").path("name").asString("")).as("the name repeated by every piece appears once").isEqualTo("get_weather");
        assertThat(call.path("function").path("arguments").asString("")).isEqualTo("{\"city\":\"Paris\"}");
        JsonNode usage = answer.path("usage");
        assertThat(usage.path("prompt_tokens").asInt()).isEqualTo(120);
        assertThat(usage.path("completion_tokens").asInt()).isEqualTo(30);
        assertThat(usage.path("total_tokens").asInt()).isEqualTo(150);
        assertThat(usage.path("credit").asDouble()).as("the credit the service charged, passed on").isEqualTo(0.25);
        assertThat(usage.path("prompt_cache_hit_tokens").asInt()).as("the name the host reads").isEqualTo(64);
        assertThat(usage.path("prompt_tokens_details").path("cached_tokens").asInt()).isEqualTo(64);
        assertThat(usage.path("completion_tokens_details").path("reasoning_tokens").asInt()).isEqualTo(9);

        // What the service was asked: path, body, the account's own token, and the headers of its own client family and no others.
        FakeTencent.Call upstream = rig.tencent.callsTo(CHAT).getFirst();
        assertAsAWorkBuddyClientAsks(upstream, alice, placeholder);
        JsonNode sent = rig.mapper.readTree(upstream.body());
        assertThat(sent.path("model").asString("")).as("without the workbuddy- prefix").isEqualTo("glm-5.2");
        assertThat(sent.path("stream").asBoolean()).as("always streamed upstream").isTrue();
        assertThat(sent.path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(sent.path("messages").get(0).path("role").asString("")).as("developer becomes system, and the first message is one")
            .isEqualTo("system");
        assertThat(sent.path("messages").get(0).path("content").asString("")).isEqualTo("Be terse.");
        assertThat(sent.path("messages").get(1).path("role").asString("")).isEqualTo("user");
        assertThat(sent.path("messages").get(1).path("content").asString("")).isEqualTo(PROMPT);
        assertThat(sent.path("max_tokens").asInt()).as("the name upstream knows").isEqualTo(256);
        assertThat(sent.has("max_completion_tokens")).isFalse();

        // The same conversation again: the same conversation id (the upstream keys its prefix cache by it), another request.
        post(accountId, request, placeholder);
        FakeTencent.Call second = rig.tencent.callsTo(CHAT).get(1);
        assertThat(second.header("x-conversation-id")).isEqualTo(upstream.header("x-conversation-id"));
        assertThat(second.header("x-conversation-request-id")).isNotEqualTo(upstream.header("x-conversation-request-id"));
        assertThat(second.header("x-conversation-message-id")).isNotEqualTo(upstream.header("x-conversation-message-id"));

        // (b) Through the host's own OpenAI upstream client: what it turns the answer into.
        PlatformCompletionResult result = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));
        assertThat(result.content()).isEqualTo("Hello from " + OUTPUT + ".");
        assertThat(result.reasoningContent()).isEqualTo("Let me think. The user wants a story.");
        assertThat(result.toolUses()).singleElement().satisfies(use -> {
            assertThat(use.id()).isEqualTo("call_abc");
            assertThat(use.name()).isEqualTo("get_weather");
            assertThat(use.input().path("city").asString("")).isEqualTo("Paris");
            assertThat(use.type()).isEqualTo("function_call");
        });
        assertThat(result.usage()).as("input, output, credits (the host does not read them), cache read, cache write, reasoning")
            .isEqualTo(new PlatformUsage(120, 30, BigDecimal.ZERO, 64, 0, 9));
        FakeTencent.Call viaClient = rig.tencent.callsTo(CHAT).get(2);
        assertAsAWorkBuddyClientAsks(viaClient, alice, placeholder);
        JsonNode viaClientBody = rig.mapper.readTree(viaClient.body());
        assertThat(viaClientBody.path("model").asString("")).isEqualTo("glm-5.2");
        assertThat(viaClientBody.path("messages").get(0).path("role").asString("")).as("a request without a system message gets one")
            .isEqualTo("system");
        assertThat(viaClientBody.path("messages").get(0).path("content").asString("")).doesNotContain(PROMPT);
        assertThat(viaClientBody.path("messages").get(1).path("content").asString("")).isEqualTo(PROMPT);

        // (c) A tool call the model wrote in its own markup, which the upstream did not turn into a call: restored from the text.
        rig.tencent.chat = FakeTencent.answeringInPieces(dsmlAnswer());
        ObjectNode withTools = rig.chatRequest("workbuddy-glm-5.2", "list the files");
        ObjectNode function = withTools.putArray("tools").addObject().put("type", "function").putObject("function");
        function.put("name", "exec_command").put("description", "run a command");
        function.putObject("parameters").put("type", "object").putObject("properties").putObject("cmd").put("type", "string");
        JsonNode restored = post(accountId, withTools, placeholder);
        JsonNode restoredChoice = restored.path("choices").get(0);
        assertThat(restoredChoice.path("finish_reason").asString("")).isEqualTo("tool_calls");
        assertThat(restoredChoice.path("message").path("tool_calls").get(0).path("function").path("name").asString(""))
            .isEqualTo("exec_command");
        assertThat(restoredChoice.path("message").path("tool_calls").get(0).path("function").path("arguments").asString(""))
            .isEqualTo("{\"cmd\":\"ls -la\"}");
        PlatformCompletionResult dsml = rig.openAi.complete(account, withTools, "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        assertThat(dsml.content()).as("the markup is gone from the text").doesNotContain("DSML").contains("Running it.");
        assertThat(dsml.toolUses()).singleElement().satisfies(use -> {
            assertThat(use.name()).isEqualTo("exec_command");
            assertThat(use.input().path("cmd").asString("")).isEqualTo("ls -la");
        });

        // (d) A streamed answer goes through the transport as it comes: the events, and the usage block, and [DONE].
        rig.tencent.chat = FakeTencent.answeringInPieces(FakeTencent.frames("Hello ", "stream"));
        ObjectNode streaming = rig.chatRequest("workbuddy-glm-5.2", PROMPT);
        streaming.put("stream", true);
        ResponseEntity<String> entity = rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId))
            .headers(headers -> headers.setBearerAuth(placeholder)).bodyValue(streaming).retrieve().toEntity(String.class)
            .block(Duration.ofSeconds(30));
        assertThat(entity.getHeaders().getContentType().toString()).startsWith("text/event-stream");
        List<String> data = new ArrayList<>();
        for (String line : entity.getBody().split("\n")) {
            if (line.startsWith("data: ")) {
                data.add(line.substring("data: ".length()));
            }
        }
        assertThat(data).last().isEqualTo("[DONE]");
        StringBuilder text = new StringBuilder();
        boolean usageBlock = false;
        for (String item : data.subList(0, data.size() - 1)) {
            JsonNode chunk = rig.mapper.readTree(item);
            if (chunk.path("choices").isEmpty()) {
                usageBlock = chunk.path("usage").path("total_tokens").asInt() == 13;
            } else {
                text.append(chunk.path("choices").get(0).path("delta").path("content").asString(""));
            }
        }
        assertThat(text.toString()).isEqualTo("Hello stream");
        assertThat(usageBlock).isTrue();

        // (e) The list of what the account may call, from the plugin's own endpoint.
        JsonNode list = rig.hostClient.get().uri(URI.create("plugin://workbuddy/" + accountId + "/v1/models"))
            .headers(headers -> headers.setBearerAuth(placeholder)).retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(30));
        assertThat(list.path("data")).extracting(item -> item.path("id").asString("")).containsExactly("workbuddy-glm-5.2", "workbuddy-hy3");
        assertThat(rig.hub.callsInFlight(ID)).as("every call of the plugin has ended").isZero();
    }

    @Test
    @Timeout(150)
    void aNonStreamingAnswerThatTakesLongerThanTheHostsSilenceLimitSurvivesOnTheKeepAlives() throws Exception {
        rig.close();
        // The host gives a plugin 32 seconds of silence between two events; the plugin's keep-alive is every 30.
        rig = new WorkBuddyRig(directory, Duration.ofSeconds(32));
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        String placeholder = rig.admin.placeholderOf(accountId);
        // The service answers at once with the first words, and with the rest 33.5 seconds later: longer than the host waits.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
            chat.frame(FakeTencent.delta("{\"content\":\"The first part, \"}", null));
            Thread.sleep(33_500);
            chat.frame(FakeTencent.delta("{\"content\":\"and the rest.\"}", null));
            chat.frame(FakeTencent.delta("{}", "stop"));
            chat.frame(FakeTencent.usage(10, 5));
            chat.done();
        };
        long begin = System.nanoTime();

        String body = rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId)).headers(headers -> headers.setBearerAuth(placeholder))
            .bodyValue(rig.chatRequest("workbuddy-glm-5.2", PROMPT)).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(60));

        long seconds = (System.nanoTime() - begin) / 1_000_000_000L;
        assertThat(seconds).as("the answer really took longer than the host's silence limit").isGreaterThanOrEqualTo(33);
        assertThat(body).as("the keep-alive is leading white space of the JSON").startsWith(" ");
        JsonNode answer = rig.mapper.readTree(body);
        assertThat(answer.path("choices").get(0).path("message").path("content").asString("")).isEqualTo("The first part, and the rest.");
        assertThat(answer.path("usage").path("total_tokens").asInt()).isEqualTo(15);
        assertThat(rig.tencent.callsTo(CHAT)).as("asked once").hasSize(1);
        assertThat(rig.hub.callsInFlight(ID)).isZero();
        // The plugin's own periodic tasks ran meanwhile on the real scheduler: the reconciliation with the host's accounts.
        assertThat(rig.admin.callsTo("GET", "/admin/accounts")).as("the host-reconcile task at 15 s").isNotEmpty();
    }

    // ================================================================== 4. errors

    /** One failure of the service, and what the host is to make of the plugin's answer. */
    private record Row(String model, FakeTencent.ChatScript script, int hostStatus, AccountFailureScope scope, boolean retryable,
                       boolean crossAccount, long cooldownSeconds, String... keywords) {}

    @Test
    void everyFailureOfTheServiceReachesTheHostsClassifierAsTheContractSaysAndNothingOfTheServicesWordsGoesWithIt() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = identityWithCaseModels("10001", "Alice");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);

        String reset = LocalDateTime.now(ZoneOffset.ofHours(8)).plusSeconds(95).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<Row> rows = List.of(
            // Out of credit: the account's capacity, ten minutes, on to another account.
            new Row("m01", FakeTencent.failing(402, "{\"code\":14001,\"msg\":\"" + RAW + " insufficient credit\"}"),
                402, CAPACITY_ACCOUNT, true, true, 600, "credits exhausted"),
            new Row("m02", FakeTencent.failing(429, "{\"code\":14018,\"msg\":\"" + RAW + "\"}"),
                402, CAPACITY_ACCOUNT, true, true, 600, "credits exhausted"),
            // A limit on one model: only that model rests, for as long as the plugin says, in the words the host reads.
            new Row("m03", FakeTencent.failing(429, "{\"code\":6004,\"msg\":\"" + RAW + " 请切换其他模型\"}"),
                429, CAPACITY_MODEL, true, true, 600, "model_limit", "retry_after 600"),
            new Row("m04", FakeTencent.failing(429, "{\"code\":6000,\"msg\":\"" + RAW + " 额度已用完，将在 " + reset + " 重置，请切换其他模型\"}"),
                429, CAPACITY_MODEL, true, true, 95, "model_limit"),
            new Row("m05", FakeTencent.answering("{\"code\":6004,\"msg\":\"" + RAW + " 请切换其他模型\"}"),
                429, CAPACITY_MODEL, true, true, 600, "model_limit"),
            // A limit on the account, and a busy service.
            new Row("m06", FakeTencent.failing(429, "{\"code\":6999,\"msg\":\"" + RAW + " too many requests\"}"),
                429, CAPACITY_ACCOUNT, true, true, 600, "retry_after 600"),
            new Row("m07", FakeTencent.failing(429, "{\"code\":6020,\"msg\":\"" + RAW + " busy\",\"retry_after\":7}"),
                429, CAPACITY_ACCOUNT, true, true, 7, "retry_after 7"),
            // The request is at fault: it goes nowhere else.
            new Row("m08", FakeTencent.failing(400, "{\"code\":11115,\"msg\":\"" + RAW + " prompt is too long\"}"),
                400, REQUEST, false, false, 0, "prompt is too long"),
            new Row("m09", FakeTencent.failing(400, "{\"code\":11135,\"msg\":\"" + RAW + "\"}"),
                400, REQUEST, false, false, 0, "invalid image"),
            new Row("m10", FakeTencent.failing(400, "{\"code\":11148,\"msg\":\"" + RAW + "\"}"),
                400, REQUEST, false, false, 0, "tool calls and tool results do not match"),
            new Row("m11", FakeTencent.failing(400, "{\"code\":11101,\"msg\":\"" + RAW + "\"}"),
                400, REQUEST, false, false, 0),
            new Row("m12", FakeTencent.failing(400, "{\"code\":11999,\"msg\":\"" + RAW + " content failed safety review\"}"),
                400, REQUEST, false, false, 0, "blocked by upstream content policy"),
            // A refusal the host does not know: ten minutes apart and on to another account; a page of the edge is not copied.
            new Row("m13", FakeTencent.failing(403, "{\"code\":\"11-128\",\"msg\":\"" + RAW + " request illegal\"}"),
                403, UNKNOWN, true, true, 600),
            new Row("m14", chat -> chat.html(403, "<html><body>" + RAW + " Access denied by the WAF</body></html>"),
                403, UNKNOWN, true, true, 600),
            // The account may not use the model: another account, nobody is punished.
            new Row("m15", FakeTencent.failing(400, "{\"code\":11102,\"msg\":\"" + RAW + " model not available\"}"),
                403, REQUEST, true, true, 0, "model not found"),
            // The service is failing: a minute apart, and on.
            new Row("m16", FakeTencent.failing(500, "{\"code\":10000,\"msg\":\"" + RAW + " boom\"}"),
                502, TRANSPORT, true, true, 60),
            new Row("m17", FakeTencent.failing(404, "{\"code\":404,\"msg\":\"" + RAW + "\"}"),
                502, TRANSPORT, true, true, 60, "upstream route not found"),
            new Row("m18", FakeTencent.failing(503, "{\"code\":10001,\"msg\":\"" + RAW + "\"}"),
                503, PROVIDER_POOL, true, true, 60),
            new Row("m19", FakeTencent.failing(404, "{\"code\":11158,\"msg\":\"" + RAW + " no such model for you\"}"),
                403, REQUEST, true, true, 0, "model not found"),
            new Row("m20", FakeTencent.failing(504, "{\"code\":10002,\"msg\":\"" + RAW + "\"}"),
                504, PROVIDER_POOL, true, true, 60));

        int asked = 0;
        for (Row row : rows) {
            rig.tencent.chat = row.script();
            Throwable error = chatFailure(account, "workbuddy-" + row.model());
            asked++;
            String label = row.model() + ": " + error;
            assertThat(rig.tencent.callsTo(CHAT)).as(row.model() + " asked the service exactly once").hasSize(asked);
            assertThat(error).as(label).isInstanceOf(UpstreamException.class);
            UpstreamException upstream = (UpstreamException) error;
            assertThat(upstream.getStatusCode()).as(label).isEqualTo(row.hostStatus());
            Verdict verdict = WorkBuddyClassifierProbe.classify(error, account);
            assertThat(verdict.scope()).as(label).isEqualTo(row.scope());
            assertThat(verdict.retryable()).as(label).isEqualTo(row.retryable());
            assertThat(verdict.crossAccount()).as(label).isEqualTo(row.crossAccount());
            assertThat(verdict.permanentCredential()).as(label + " is never a dead credential").isFalse();
            if (row.model().equals("m04")) {
                assertThat(verdict.cooldown().toSeconds()).as(label + " rests until the time the service gave").isBetween(80L, 96L);
            } else {
                assertThat(verdict.cooldown().toSeconds()).as(label).isEqualTo(row.cooldownSeconds());
            }
            String message = upstream.getMessage().toLowerCase();
            for (String keyword : row.keywords()) {
                assertThat(message).as(label).contains(keyword);
            }
            assertThat(message).as(label + ": the service's words are not copied").doesNotContain(RAW.toLowerCase()).doesNotContain("<html")
                .doesNotContain("access denied");
            PERMANENT_WORDS.forEach(word -> assertThat(message).as(label + " must not say " + word).doesNotContain(word));
            if (row.hostStatus() == 429 && !row.model().equals("m04")) {
                assertThat(UpstreamException.retryAfterSeconds(error)).as(label + ": the Retry-After header says what the message says")
                    .isEqualTo((int) row.cooldownSeconds());
            }
        }
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(rows.size());
        // The other parameter errors of the contract's row ("the upstream's business code"), on models no row has used.
        for (String code : List.of("11133", "11151")) {
            rig.tencent.chat = FakeTencent.failing(400, "{\"code\":" + code + ",\"msg\":\"" + RAW + "\"}");
            Throwable error = chatFailure(account, code.equals("11133") ? "workbuddy-glm-5.2" : "workbuddy-hy3");
            assertThat(((UpstreamException) error).getStatusCode()).as(code).isEqualTo(400);
            assertThat(error.getMessage()).as(code).contains("invalid_request_error").contains(code).doesNotContain(RAW);
            assertThat(WorkBuddyClassifierProbe.classify(error, account).scope()).as(code).isEqualTo(REQUEST);
            assertThat(WorkBuddyClassifierProbe.classify(error, account).crossAccount()).as(code).isFalse();
        }
    }

    // ------------------------------------------------------------------ 401: a probe, not a penalty (contract section 8)

    @Test
    void aSessionTheServiceDeclaresDeadIsTheOnlyPermanentFailureTheHostActsOnAndARecoveredAccountIsUnsuspendedOnlyWhenTheHostDidIt()
        throws Exception {
        rig.installAndStart();
        FakeTencent.Identity dave = rig.tencent.identity("10004", "Dave", "glm-5.2");
        FakeTencent.Identity erin = rig.tencent.identity("10005", "Erin", "glm-5.2");
        String daveId = importAccount(dave);
        String erinId = importAccount(erin);
        ProxyAccountEntity account = rig.hostAccount(daveId);

        // The service itself says that the session is gone: the answer to the chat has the business code 12153 at the top of its
        // body. That, and nothing less, makes the plugin answer in the host's words for a credential that is gone for good.
        rig.tencent.chat = FakeTencent.failing(401, "{\"code\":12153,\"msg\":\"" + RAW + " Offline user session not found\"}");
        Throwable dead = chatFailure(account, "workbuddy-glm-5.2");

        assertThat(dead).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) dead).getStatusCode()).isEqualTo(401);
        assertThat(dead.getMessage()).contains("credential rejected (token_revoked), sign in again").doesNotContain(RAW);
        Verdict verdict = WorkBuddyClassifierProbe.classify(dead, account);
        assertThat(verdict.scope()).isEqualTo(CREDENTIAL);
        assertThat(verdict.permanentCredential()).as("the host suspends the account").isTrue();
        assertThat(verdict.crossAccount()).as("and this request goes to another account").isTrue();
        assertThat(verdict.cooldown()).isEqualTo(Duration.ofMinutes(10));
        assertThat(rig.tencent.callsTo(CHAT)).as("it was not asked again with a token it knows is dead").hasSize(1);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("and the service had already said it: no probe").isEmpty();
        JsonNode panelAccount = rig.accountOnPanel(daveId);
        assertThat(panelAccount.path("status").asString("")).isEqualTo("reauth");
        assertThat(panelAccount.path("statusNote").asString("")).isNotBlank();

        // Another account, another shape of the same word of the service: a 200 whose JSON is the envelope with that business code.
        rig.tencent.chat = FakeTencent.failing(200, "{\"code\":12153,\"msg\":\"" + RAW + " Offline user session not found\"}");
        Throwable erinDead = chatFailure(rig.hostAccount(erinId), "workbuddy-glm-5.2");
        assertThat(erinDead.getMessage()).contains("token_revoked").doesNotContain(RAW);
        assertThat(WorkBuddyClassifierProbe.classify(erinDead, rig.hostAccount(erinId)).permanentCredential()).isTrue();
        assertThat(rig.accountOnPanel(erinId).path("status").asString("")).isEqualTo("reauth");

        // The host does what it does after such a failure: it suspends the account for AUTH_FAILED. The administrator has suspended
        // the other one for his own reasons.
        rig.admin.suspend(daveId, "AUTH_FAILED");
        rig.admin.suspend(erinId, "MANUAL");

        // The service is well again; the administrator refreshes both accounts in the panel.
        rig.tencent.refreshMode = "rotate";
        JsonNode refreshedDave = rig.panel("account.refresh", "{\"accountId\":\"" + daveId + "\"}");
        JsonNode refreshedErin = rig.panel("account.refresh", "{\"accountId\":\"" + erinId + "\"}");

        assertThat(refreshedDave.path("account").path("status").asString("")).as(refreshedDave.toString()).isEqualTo("ok");
        assertThat(refreshedErin.path("account").path("status").asString("")).as(refreshedErin.toString()).isEqualTo("ok");
        ObjectNode hostDave = rig.admin.account(daveId);
        assertThat(hostDave.path("enabled").asBoolean()).as("lifted: the host's own suspension for a lost credential").isTrue();
        assertThat(hostDave.hasNonNull("suspendReason")).isFalse();
        List<String> resets = rig.admin.callsTo("POST", "/admin/accounts/").stream().map(FakeHostAdmin.Call::path).toList();
        assertThat(resets).contains("/admin/accounts/" + daveId + "/reset").doesNotContain("/admin/accounts/" + erinId + "/reset");
        ObjectNode hostErin = rig.admin.account(erinId);
        assertThat(hostErin.path("enabled").asBoolean()).as("an administrator's suspension is never touched").isFalse();
        assertThat(hostErin.path("suspendReason").asString("")).isEqualTo("MANUAL");
        // And the accounts serve again.
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("alive again"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("alive again");
    }

    @Test
    void aRefusedCredentialIsProbedOnceAndWhatFollowsIsNeverAPermanentAnswerHoweverOftenItHappens() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        String accountId = importAccount(carol);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        // The gateway refuses the token every time, whatever it is.
        rig.tencent.chat = FakeTencent.failing(401, "{\"error\":\"unauthorized\"}");
        String firstToken = carol.accessToken();

        Throwable first = chatFailure(account, "workbuddy-glm-5.2");

        // 401, one probe of the refresh endpoint, the same request again with the new token, 401 again: the gateway, not the session.
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(2);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).hasSize(1);
        assertThat(rig.tencent.callsTo(CHAT).get(0).header("authorization")).isEqualTo("Bearer " + firstToken);
        assertThat(rig.tencent.callsTo(CHAT).get(1).header("authorization")).as("the retry carries the new token")
            .isEqualTo("Bearer " + carol.accessToken()).isNotEqualTo("Bearer " + firstToken);
        assertTransientRejection(first, account);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as("one rejection kills nothing").isEqualTo("ok");

        // However many follow: the token is new, so the endpoint is not asked again, and no answer is a permanent one, whatever the body
        // of the refusal says: a page of the edge, nothing at all, the words the host takes for a dead credential, a business code that
        // is only the number of tokens in a message, or the words of a dead session without the code of one.
        List<FakeTencent.ChatScript> refusals = List.of(
            chat -> chat.html(401, "<html><body>" + RAW + " Access denied by the WAF</body></html>"),
            chat -> chat.json(401, ""),
            chat -> chat.json(401, "{\"code\":401,\"msg\":\"" + RAW + " token_revoked: account disabled\"}"),
            chat -> chat.json(401, "{\"error\":{\"message\":\"" + RAW + " credential has been revoked, organization disabled\"}}"),
            chat -> chat.html(401, "<html><body>" + RAW + " error 12153</body></html>"),
            chat -> chat.json(401, "{\"code\":401,\"msg\":\"" + RAW + " 121530 tokens\"}"),
            chat -> chat.json(401, "{\"code\":401,\"msg\":\"" + RAW + " Offline user session not found\"}"));
        for (FakeTencent.ChatScript refusal : refusals) {
            rig.tencent.chat = refusal;
            Throwable again = chatFailure(account, "workbuddy-glm-5.2");
            assertTransientRejection(again, account);
            assertThat(allMessages(again)).as("the words of the service are not copied").doesNotContain(RAW);
        }
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("a token that has just been refreshed is not refreshed for each refusal")
            .hasSize(1);
        assertThat(rig.tencent.callsTo(CHAT)).as("each of the later ones asked once").hasSize(2 + refusals.size());
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as("and the account is none the worse").isEqualTo("ok");
        assertThat(rig.admin.account(accountId).path("enabled").asBoolean()).isTrue();
    }

    @Test
    void aRefusalThatTheProbeCuresIsAnsweredAtOnceWithTheNewTokenAndTheClientNeverKnows() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        String accountId = importAccount(carol);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        String firstToken = carol.accessToken();
        AtomicInteger asked = new AtomicInteger();
        rig.tencent.chat = chat -> {
            if (asked.incrementAndGet() == 1) {
                chat.json(401, "{\"error\":\"unauthorized\"}"); // a gateway that hiccups once
                return;
            }
            FakeTencent.answering(FakeTencent.frames("served after one probe")).answer(chat);
        };

        PlatformCompletionResult served = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));

        assertThat(served.content()).isEqualTo("served after one probe");
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(2);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).hasSize(1);
        assertThat(rig.tencent.callsTo(CHAT).get(0).header("authorization")).isEqualTo("Bearer " + firstToken);
        assertThat(rig.tencent.callsTo(CHAT).get(1).header("authorization")).isEqualTo("Bearer " + carol.accessToken())
            .isNotEqualTo("Bearer " + firstToken);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
        assertThat(Files.readString(rig.dataDir.resolve("accounts").resolve(accountId + ".json"))).as("the rotated pair was saved")
            .contains(carol.accessToken()).contains(carol.refreshToken());
    }

    @Test
    void twelveRefusalsAtOnceShareOneProbeAndNoneOfThemIsAnsweredWithAPermanentWord() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        String accountId = importAccount(carol);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        // Every request is refused after a short while, and the refresh takes its time: all twelve are waiting for it together.
        rig.tencent.refreshDelayMillis = 300;
        rig.tencent.chat = chat -> {
            Thread.sleep(150);
            chat.json(401, "{\"error\":\"unauthorized\"}");
        };

        List<Throwable> failures = Flux.range(0, 12)
            .flatMap(index -> rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT + index), "workbuddy-glm-5.2")
                .then(Mono.<Throwable>empty()).onErrorResume(Mono::just), 12)
            .collectList().block(Duration.ofSeconds(60));

        assertThat(failures).as("every one of them was refused").hasSize(12);
        failures.forEach(failure -> assertTransientRejection(failure, account));
        assertThat(rig.tencent.peakChats.get()).as("they really ran together").isGreaterThanOrEqualTo(2);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("one probe for all of them").hasSize(1);
        assertThat(rig.tencent.callsTo(CHAT)).as("twelve first attempts and at most as many retries with the new token")
            .hasSizeBetween(13, 24);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
        assertThat(rig.hub.callsInFlight(ID)).isZero();
    }

    @Test
    void aServiceThatCannotConfirmThatASessionIsDeadNeverCausesItsEnd() throws Exception {
        rig.installAndStart();
        // What the refresh endpoint may answer when the chat was refused. The first three are explicit refusals of the refresh token;
        // while the access token lives they cost nothing. The others say nothing about the session at all.
        List<String> modes = List.of("dead", "invalid-grant", "invalid-token", "forbidden-11140", "bad-11101", "waf-page", "gateway-401",
            "http500", "limited", "empty-data");
        int uid = 20000;
        for (String mode : modes) {
            FakeTencent.Identity who = rig.tencent.identity(String.valueOf(++uid), "Variant " + mode, "glm-5.2");
            String accountId = importAccount(who);
            ProxyAccountEntity account = rig.hostAccount(accountId);
            rig.tencent.chat = FakeTencent.failing(401, "{\"error\":\"unauthorized\"}");
            rig.tencent.refreshMode = mode;
            int chatsBefore = rig.tencent.callsTo(CHAT).size();
            int refreshesBefore = rig.tencent.callsTo(FakeTencent.REFRESH_PATH).size();

            Throwable failure = chatFailure(account, "workbuddy-glm-5.2");

            assertTransientRejection(failure, account);
            assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH).size() - refreshesBefore).as(mode + ": one probe").isEqualTo(1);
            assertThat(rig.tencent.callsTo(CHAT).size() - chatsBefore).as(mode + ": the probe did not cure it, so no retry").isEqualTo(1);
            JsonNode onPanel = rig.accountOnPanel(accountId);
            assertThat(onPanel.path("status").asString("")).as(mode).isEqualTo("ok");
            if (List.of("dead", "invalid-grant", "invalid-token").contains(mode)) {
                assertThat(onPanel.path("statusNote").asString("")).as(mode + ": the administrator is told about the refresh token").isNotBlank();
            }
            // A second refusal does not ask again either (the endpoint is left alone for a while), and is none the worse.
            assertTransientRejection(chatFailure(account, "workbuddy-glm-5.2"), account);
            assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH).size() - refreshesBefore).as(mode + ": rests").isEqualTo(1);
            assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as(mode).isEqualTo("ok");
        }
    }

    @Test
    void anAccountThatHasNothingToRefreshIsNeverJudgedByARefusalNoMatterHowOftenOrWhatTheServiceSays() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity ck = rig.tencent.identity("30001", "Static ck", "glm-5.2").staticKey("ck_" + "a1b2c3d4".repeat(4));
        FakeTencent.Identity pt = rig.tencent.identity("30002", "Static pt", "glm-5.2").staticKey("pt_" + "e5f6a7b8".repeat(4));
        FakeTencent.Identity bare = rig.tencent.identity("30003", "No refresh token", "glm-5.2").withoutRefreshToken();
        List<String> accountIds = List.of(importTokens(ck, ck.accessToken(), "", null), importTokens(pt, pt.accessToken(), "", null),
            importTokens(bare, bare.accessToken(), "", Duration.ofDays(30)));
        JsonNode ckOnPanel = rig.accountOnPanel(accountIds.get(0));
        assertThat(ckOnPanel.path("status").asString("")).isEqualTo("ok");
        rig.tencent.chat = FakeTencent.failing(401, "{\"error\":\"unauthorized\"}");

        // Four refusals each (the plugin remarks on the third): not once does it have a protocol to ask, and not once is it permanent.
        for (int round = 0; round < 4; round++) {
            for (String accountId : accountIds) {
                assertTransientRejection(chatFailure(rig.hostAccount(accountId), "workbuddy-glm-5.2"), rig.hostAccount(accountId));
            }
        }
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("there is nothing to ask").isEmpty();
        assertThat(rig.tencent.callsTo(CHAT)).as("and nothing to retry with").hasSize(12);
        for (String accountId : accountIds) {
            JsonNode onPanel = rig.accountOnPanel(accountId);
            assertThat(onPanel.path("status").asString("")).as(accountId).isEqualTo("ok");
            assertThat(onPanel.path("statusNote").asString("")).as(accountId + ": the administrator is told").isNotBlank();
        }

        // Even the service's word that the session is gone is no verdict on a key or a token that has no session to renew.
        rig.tencent.chat = FakeTencent.failing(401, "{\"code\":12153,\"msg\":\"Offline user session not found\"}");
        for (String accountId : accountIds) {
            Throwable failure = chatFailure(rig.hostAccount(accountId), "workbuddy-glm-5.2");
            assertTransientRejection(failure, rig.hostAccount(accountId));
            assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as(accountId).isEqualTo("ok");
        }
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).isEmpty();
    }

    @Test
    void aSessionIsConfirmedDeadOnlyByTheCodeOf12153OnAnExpiredTokenOrByThreeRefusalsInARowAndAnUnsentRequestIsNeverPunished()
        throws Exception {
        rig.install();
        rig.pointAtTheFakeService();
        // Three accounts of an earlier run whose access tokens ran out five minutes ago: the plugin loads them when it starts.
        FakeTencent.Identity frank = rig.tencent.identity("40001", "Frank", "glm-5.2");
        FakeTencent.Identity gina = rig.tencent.identity("40002", "Gina", "glm-5.2");
        FakeTencent.Identity hank = rig.tencent.identity("40003", "Hank", "glm-5.2");
        Duration expired = Duration.ofMinutes(-5);
        String frankId = writeCredentials(frank, expired);
        String ginaId = writeCredentials(gina, expired);
        String hankId = writeCredentials(hank, expired);
        rig.start();
        ProxyAccountEntity frankAccount = leftOverAccount(frankId);
        ProxyAccountEntity ginaAccount = leftOverAccount(ginaId);
        ProxyAccountEntity hankAccount = leftOverAccount(hankId);

        // (a) The refresh endpoint answers with the business code 12153 and the access token is out of date: the session is gone, at
        // the first asking. The chat was never sent, and the host hears the permanent word.
        rig.tencent.refreshMode = "dead";
        Throwable frankDead = chatFailure(frankAccount, "workbuddy-glm-5.2");
        assertThat(frankDead).isInstanceOf(UpstreamException.class);
        assertThat(frankDead.getMessage()).contains("credential rejected (token_revoked), sign in again");
        assertThat(WorkBuddyClassifierProbe.classify(frankDead, frankAccount).permanentCredential()).isTrue();
        assertThat(rig.tencent.callsTo(CHAT)).isEmpty();
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).hasSize(1);
        assertThat(rig.accountOnPanel(frankId).path("status").asString("")).isEqualTo("reauth");

        // (b) A refresh token that is refused in words that are not that code ("invalid_grant") is refused three times in a row before
        // the session is taken for gone. The first two times nothing was sent, nobody is punished and another account may take the
        // request; the third is the verdict. After it the plugin does not ask again.
        rig.tencent.refreshMode = "invalid-grant";
        for (int time = 1; time <= 2; time++) {
            Throwable unsent = chatFailure(ginaAccount, "workbuddy-glm-5.2");
            assertThat(unsent).as("refusal " + time).isNotInstanceOf(UpstreamException.class);
            EgressException notSent = EgressException.find(unsent);
            assertThat(notSent).as(String.valueOf(unsent)).isNotNull();
            assertThat(notSent.requestMayHaveBeenSent()).isFalse();
            Verdict verdict = WorkBuddyClassifierProbe.classify(unsent, ginaAccount);
            assertThat(verdict.permanentCredential()).isFalse();
            assertThat(verdict.crossAccount()).as("proven unsent: another account may take it").isTrue();
            assertThat(verdict.scope()).as("and nobody is punished").isEqualTo(REQUEST);
            assertThat(rig.accountOnPanel(ginaId).path("status").asString("")).as("refusal " + time).isNotEqualTo("reauth");
            assertThat(refreshesWith(gina)).as("each asking is one refusal").isEqualTo(time);
        }
        Throwable ginaDead = chatFailure(ginaAccount, "workbuddy-glm-5.2");
        assertThat(ginaDead.getMessage()).as("the third").contains("credential rejected (token_revoked), sign in again");
        assertThat(WorkBuddyClassifierProbe.classify(ginaDead, ginaAccount).permanentCredential()).isTrue();
        assertThat(rig.accountOnPanel(ginaId).path("status").asString("")).isEqualTo("reauth");
        assertThat(refreshesWith(gina)).isEqualTo(3);
        Throwable again = chatFailure(ginaAccount, "workbuddy-glm-5.2");
        assertThat(again.getMessage()).contains("token_revoked");
        assertThat(refreshesWith(gina)).as("a confirmed session is not asked about").isEqualTo(3);
        assertThat(rig.tencent.callsTo(CHAT)).as("and no chat was ever sent with a token that ran out").isEmpty();

        // (c) A refresh endpoint that proves nothing about the session (an error of its own, a refusal that is not about the refresh
        // token, a page of the edge, an answer without a token) does not end a session however often it is asked: the request is not
        // sent, another account may take it, and nobody is punished.
        for (String mode : List.of("http500", "limited", "forbidden-11140", "bad-11101", "waf-page", "gateway-401", "empty-data")) {
            rig.tencent.refreshMode = mode;
            for (int time = 1; time <= 3; time++) {
                String label = mode + " " + time;
                Throwable unsent = chatFailure(hankAccount, "workbuddy-glm-5.2");
                EgressException notSent = EgressException.find(unsent);
                assertThat(notSent).as(label + ": " + unsent).isNotNull();
                assertThat(notSent.requestMayHaveBeenSent()).as(label).isFalse();
                assertThat(WorkBuddyClassifierProbe.classify(unsent, hankAccount).permanentCredential()).as(label).isFalse();
                assertThat(rig.accountOnPanel(hankId).path("status").asString("")).as(label).isNotEqualTo("reauth");
            }
        }
        assertThat(rig.tencent.callsTo(CHAT)).as("and not one chat was sent with a token that ran out").isEmpty();

        // (d) A refresh token that is refused while the access token still lives (Iris's has ten minutes) costs nothing: the chat goes
        // on with the token it has, the endpoint is left alone for a long while, and the administrator is told. The sync that follows
        // her import is what asks the endpoint, and what is refused.
        rig.tencent.refreshMode = "dead";
        FakeTencent.Identity iris = rig.tencent.identity("40004", "Iris", "glm-5.2");
        String irisId = importAccount(iris, Duration.ofMinutes(10));
        ProxyAccountEntity irisAccount = rig.hostAccount(irisId);
        assertThat(refreshesWith(iris)).as("the sync after the import asked, once, and was refused").isEqualTo(1);
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("served on the token it has"));
        for (int time = 0; time < 2; time++) {
            assertThat(rig.openAi.complete(irisAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
                .block(Duration.ofSeconds(30)).content()).isEqualTo("served on the token it has");
        }
        assertThat(refreshesWith(iris)).as("left alone").isEqualTo(1);
        assertThat(rig.tencent.callsTo(CHAT)).extracting(call -> call.header("authorization")).containsOnly("Bearer " + iris.accessToken());
        JsonNode irisOnPanel = rig.accountOnPanel(irisId);
        assertThat(irisOnPanel.path("status").asString("")).as("no penalty").isNotIn("reauth", "error");
        assertThat(irisOnPanel.path("statusNote").asString("")).as("but the administrator is told").isNotBlank();
        // The token then stops being taken by the service: a refusal is only a probe, which this time rests, and no verdict follows.
        rig.tencent.chat = FakeTencent.failing(401, "{\"error\":\"unauthorized\"}");
        assertTransientRejection(chatFailure(irisAccount, "workbuddy-glm-5.2"), irisAccount);
        assertThat(refreshesWith(iris)).as("still left alone").isEqualTo(1);
        assertThat(rig.accountOnPanel(irisId).path("status").asString("")).isNotIn("reauth", "error");
    }

    @Test
    void aServiceThatCannotBeReachedIsNotSentAndOneThatDropsTheConnectionAfterTheRequestMaybeWasAndNeitherIsSentAgain() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);

        // (a) The connection is dropped before any answer, after the request was written: it may have been served.
        rig.tencent.chat = chat -> {
            throw chat.abort();
        };
        Throwable dropped = chatFailure(account, "workbuddy-glm-5.2");
        assertThat(rig.tencent.callsTo(CHAT)).as("never sent again").hasSize(1);
        EgressException maybeSent = EgressException.find(dropped);
        assertThat(maybeSent).as(String.valueOf(dropped)).isNotNull();
        assertThat(maybeSent.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(maybeSent.requestMayHaveBeenSent()).isTrue();
        PluginEgressException fromThePlugin = PluginEgressException.find(dropped);
        assertThat(fromThePlugin).as("the plugin let the host's exception go as it was").isNotNull();
        assertThat(fromThePlugin.requestMayHaveBeenSent()).isTrue();
        Verdict maybe = WorkBuddyClassifierProbe.classify(dropped, account);
        assertThat(maybe.retryable()).isFalse();
        assertThat(maybe.crossAccount()).as("another account would generate and bill it twice").isFalse();
        assertThat(maybe.scope()).as("nothing counts against the account").isEqualTo(REQUEST);
        assertThat(maybe.cooldown()).isEqualTo(Duration.ZERO);

        // (b) The answer begins, the first words arrive, the connection breaks: the host has had the head, and the body fails.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
            chat.frame(FakeTencent.delta("{\"content\":\"" + OUTPUT + " and half of\"}", null));
            Thread.sleep(400);
            throw chat.abort();
        };
        Throwable cut = chatFailure(account, "workbuddy-glm-5.2");
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(2);
        assertThat(EgressException.find(cut)).isNotNull();
        assertThat(EgressException.find(cut).requestMayHaveBeenSent()).isTrue();
        assertThat(WorkBuddyClassifierProbe.classify(cut, account).crossAccount()).isFalse();
        assertThat(allMessages(cut)).as("what was generated is not in the failure").doesNotContain(OUTPUT);

        // (c) The stream ends politely but before an answer exists: nothing was answered, and it is not sent again either.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
        };
        Throwable ended = chatFailure(account, "workbuddy-glm-5.2");
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(3);
        assertThat(PluginEgressException.find(ended)).isNotNull();
        assertThat(PluginEgressException.find(ended).requestMayHaveBeenSent()).isTrue();
        assertThat(WorkBuddyClassifierProbe.classify(ended, account).crossAccount()).isFalse();

        // (d) The service is not there: the connection is refused, which proves nothing was sent.
        rig.tencent.stop();
        Throwable refused = chatFailure(account, "workbuddy-glm-5.2");
        EgressException notSent = EgressException.find(refused);
        assertThat(notSent).as(String.valueOf(refused)).isNotNull();
        assertThat(notSent.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_FAILED);
        assertThat(notSent.requestMayHaveBeenSent()).isFalse();
        assertThat(PluginEgressException.find(refused).requestMayHaveBeenSent()).isFalse();
        Verdict neverLeft = WorkBuddyClassifierProbe.classify(refused, account);
        assertThat(neverLeft.retryable()).isTrue();
        assertThat(neverLeft.crossAccount()).as("proven unsent: another account may take it").isTrue();
        assertThat(neverLeft.scope()).as("and nobody is punished").isEqualTo(REQUEST);
        assertThat(neverLeft.cooldown()).isEqualTo(Duration.ZERO);
        assertThat(neverLeft.circuitFailure()).isFalse();
    }

    @Test
    void anAccountTheServiceRestrictsIsStoppedWithoutAPermanentWordAndTwoOfThemWithinTheWindowPauseTheWholePool() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        FakeTencent.Identity bob = rig.tencent.identity("10002", "Bob", "glm-5.2", "hy3");
        String aliceId = rig.login(alice);
        String bobId = rig.login(bob);
        ProxyAccountEntity aliceAccount = rig.hostAccount(aliceId);
        ProxyAccountEntity bobAccount = rig.hostAccount(bobId);
        rig.tencent.chat = FakeTencent.failing(403, "{\"code\":11140,\"msg\":\"" + RAW + " 账号存在异常行为\"}");

        // The first restriction: this request stops. It is not answered with a status the host would act on.
        Throwable stopped = chatFailure(aliceAccount, "workbuddy-glm-5.2");

        assertThat(rig.tencent.callsTo(CHAT)).hasSize(1);
        assertThat(stopped).isNotInstanceOf(UpstreamException.class);
        EgressException egress = EgressException.find(stopped);
        assertThat(egress).as(String.valueOf(stopped)).isNotNull();
        assertThat(egress.requestMayHaveBeenSent()).isTrue();
        PluginEgressException plugin = PluginEgressException.find(stopped);
        assertThat(plugin).isNotNull();
        assertThat(plugin.getMessage()).contains("restricted");
        String words = allMessages(stopped).toLowerCase();
        PERMANENT_WORDS.forEach(word -> assertThat(words).doesNotContain(word));
        assertThat(words).doesNotContain(RAW.toLowerCase());
        Verdict verdict = WorkBuddyClassifierProbe.classify(stopped, aliceAccount);
        assertThat(verdict.permanentCredential()).as("the host does not disable the account").isFalse();
        assertThat(verdict.retryable()).as("and the request does not go to the next account").isFalse();
        assertThat(verdict.crossAccount()).isFalse();
        assertThat(verdict.scope()).isEqualTo(REQUEST);
        // The plugin's own gate: the account is out of the selection, the other one is not.
        JsonNode aliceOnPanel = rig.accountOnPanel(aliceId);
        assertThat(aliceOnPanel.path("status").asString("")).isEqualTo("error");
        assertThat(aliceOnPanel.path("statusNote").asString("")).as("the flag lasts six hours").isNotBlank().containsPattern("6\\s*小时");
        assertThat(rig.accountOnPanel(bobId).path("status").asString("")).isEqualTo("ok");
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).containsExactly(bobId);
        assertThat(serving("hy3", aliceAccount, bobAccount)).as("whatever the model").containsExactly(bobId);
        assertThat(rig.panelState().path("plugin").has("hold")).as("one account is no sweep of the pool").isFalse();

        // Nothing that merely shows the token or the catalog to be alive lifts it: not a refresh, not a sync, not a check that does
        // not find the balance.
        rig.panel("account.refresh", "{\"accountId\":\"" + aliceId + "\"}");
        rig.panel("models.sync", "{\"force\":true}");
        rig.tencent.balanceDown = true;
        JsonNode blind = rig.panel("account.check", "{\"accountId\":\"" + aliceId + "\"}");
        assertThat(blind.path("ok").asBoolean()).as(blind.toString()).isTrue();
        rig.tencent.balanceDown = false;
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).as("still restricted").containsExactly(bobId);
        assertThat(rig.accountOnPanel(aliceId).path("status").asString("")).isEqualTo("error");

        // A successful check restores it.
        JsonNode checked = rig.panel("account.check", "{\"accountId\":\"" + aliceId + "\"}");
        assertThat(checked.path("ok").asBoolean()).as(checked.toString()).isTrue();
        assertThat(rig.accountOnPanel(aliceId).path("status").asString("")).isEqualTo("ok");
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).containsExactlyInAnyOrder(aliceId, bobId);

        // The second account within the window: the whole pool is paused, and it is not asked about it any more.
        Throwable bobStopped = chatFailure(bobAccount, "workbuddy-glm-5.2");
        assertThat(EgressException.find(bobStopped)).isNotNull();
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(2);
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).as("every account, every model").isEmpty();
        assertThat(serving("hy3", aliceAccount, bobAccount)).isEmpty();
        assertThat(rig.panelState().path("plugin").path("note").asString("")).as("the panel says why").isNotBlank();
        assertThat(rig.panelState().path("plugin").path("hold").path("remainingSeconds").asInt()).as("and for how long, to the second")
            .isBetween(1700, 1800);
        Throwable held = chatFailure(aliceAccount, "workbuddy-glm-5.2");
        assertThat(rig.tencent.callsTo(CHAT)).as("the service is not asked").hasSize(2);
        assertThat(held).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) held).getStatusCode()).isEqualTo(503);
        assertThat(held.getMessage()).contains("account_restricted_hold");
        assertThat(UpstreamException.retryAfterSeconds(held)).as("Retry-After: the rest of the half hour").isBetween(1700, 1800);
        assertThat(WorkBuddyClassifierProbe.classify(held, aliceAccount).scope()).isEqualTo(PROVIDER_POOL);
        PERMANENT_WORDS.forEach(word -> assertThat(held.getMessage().toLowerCase()).doesNotContain(word));
        JsonNode models = rig.hostClient.get().uri(URI.create("plugin://workbuddy/" + aliceId + "/v1/models"))
            .retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(30));
        assertThat(models.path("data")).as("nothing is offered while the pool is paused").isEmpty();
        // Checking one account lifts only that account's restriction; the pause runs its half hour.
        rig.panel("account.check", "{\"accountId\":\"" + aliceId + "\"}");
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).isEmpty();
    }

    @Test
    void aRestrictionIsLiftedOnlyByACheckThatFindsTheBalanceByADifferentCredentialPastedOrByANewLogin() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        String aliceId = importAccount(alice);
        ProxyAccountEntity account = rig.hostAccount(aliceId);

        // One account is restricted again and again: the same account repeated is no sweep, so the pool is never paused here.
        // (1) The explicit notice. Nothing that shows the token, the catalog or the very same credential to be alive lifts it.
        restrictedBy(account, "已被限制");
        assertThat(rig.accountOnPanel(aliceId).path("status").asString("")).isEqualTo("error");
        rig.panel("account.refresh", "{\"accountId\":\"" + aliceId + "\"}");
        rig.panel("models.sync", "{\"force\":true}");
        rig.tencent.balanceDown = true;
        rig.panel("account.check", "{\"accountId\":\"" + aliceId + "\"}");
        rig.tencent.balanceDown = false;
        JsonNode pasted = rig.panel("account.import", rig.mapper.createObjectNode().put("text", pastedText(alice, alice.accessToken(),
            alice.refreshToken(), Duration.ofDays(90))).toString());
        assertThat(pasted.path("ok").asBoolean()).as(pasted.toString()).isTrue();
        settleSync();
        assertThat(serving("workbuddy-glm-5.2", account)).as("refreshed, synced, pasted again as it was: still restricted").isEmpty();
        assertThat(rig.accountOnPanel(aliceId).path("status").asString("")).isEqualTo("error");
        // A check that reaches the balance lifts it.
        rig.panel("account.check", "{\"accountId\":\"" + aliceId + "\"}");
        assertLifted(account, aliceId);

        // (2) Another notice, another phrase of it; a different credential pasted lifts it.
        restrictedBy(account, "unusual activity");
        JsonNode different = rig.panel("account.import", rig.mapper.createObjectNode().put("text", differentCredential(alice)).toString());
        assertThat(different.path("ok").asBoolean()).as(different.toString()).isTrue();
        assertThat(different.path("imported")).hasSize(1);
        settleSync();
        assertLifted(account, aliceId);

        // (3) And a new login does.
        restrictedBy(account, "账号存在异常行为");
        String loginId = rig.panel("login.start", "{\"site\":\"cn\"}").path("login").path("loginId").asString("");
        rig.tencent.approve(alice);
        JsonNode done = rig.panel("login.check", "{\"loginId\":\"" + loginId + "\"}");
        assertThat(done.path("login").path("status").asString("")).as(done.toString()).isEqualTo("done");
        settleSync();
        assertLifted(account, aliceId);
        assertThat(rig.panelState().path("plugin").has("hold")).as("three restrictions of one account are not a sweep").isFalse();
        // The account serves again, with the credential of the last login.
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("let in again"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("let in again");
        assertThat(rig.tencent.callsTo(CHAT).getLast().header("authorization")).isEqualTo("Bearer " + alice.accessToken());
    }

    @Test
    void aRefusalOfWhatWasAskedIsNeverTakenForARestrictionOfTheAccountAndOnlyTheExplicitNoticeIs() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        FakeTencent.Identity bob = rig.tencent.identity("10002", "Bob", "glm-5.2", "hy3");
        ProxyAccountEntity aliceAccount = rig.hostAccount(rig.login(alice));
        ProxyAccountEntity bobAccount = rig.hostAccount(rig.login(bob));
        String aliceId = aliceAccount.getAccountId();
        String bobId = bobAccount.getAccountId();

        // What the content of the request provokes, in every wording the service has: a request any holder of a key can write. It is
        // the request's own fault, and it must not close an account, still less the pool of the vendor: it is answered as a 400.
        record Refusal(int status, String body) {}
        List<Refusal> contentBlocks = List.of(
            new Refusal(403, "{\"code\":11140,\"msg\":\"" + RAW + " request illegal\"}"),
            new Refusal(400, "{\"code\":11140,\"msg\":\"" + RAW + " request illegal\"}"),
            new Refusal(403, "{\"code\":11140,\"msg\":\"" + RAW + " 请求被安全策略拦截\"}"),
            new Refusal(403, "{\"code\":11140,\"msg\":\"" + RAW + " 内容未通过安全审核\"}"),
            new Refusal(400, "{\"code\":11999,\"msg\":\"" + RAW + " content failed safety review\"}"),
            new Refusal(403, "{\"code\":11999,\"msg\":\"" + RAW + " blocked by security policy\"}"),
            new Refusal(403, "{\"code\":11999,\"msg\":\"" + RAW + " unapproved channel\"}"),
            new Refusal(403, "{\"code\":11999,\"msg\":\"" + RAW + " illegal api invocation\"}"));
        int turn = 0;
        for (Refusal refusal : contentBlocks) {
            ProxyAccountEntity account = turn++ % 2 == 0 ? aliceAccount : bobAccount;
            rig.tencent.chat = FakeTencent.failing(refusal.status(), refusal.body());
            Throwable error = chatFailure(account, "workbuddy-glm-5.2");
            String label = refusal.status() + " " + refusal.body();
            assertThat(error).as(label + ": " + error).isInstanceOf(UpstreamException.class);
            assertThat(((UpstreamException) error).getStatusCode()).as(label).isEqualTo(400);
            assertThat(error.getMessage()).as(label).contains("content_blocked").contains("blocked by upstream content policy")
                .doesNotContain(RAW);
            Verdict verdict = WorkBuddyClassifierProbe.classify(error, account);
            assertThat(verdict.scope()).as(label).isEqualTo(REQUEST);
            assertThat(verdict.retryable()).as(label).isFalse();
            assertThat(verdict.crossAccount()).as(label).isFalse();
            assertThat(verdict.permanentCredential()).as(label).isFalse();
            assertThat(verdict.cooldown()).as(label).isEqualTo(Duration.ZERO);
        }
        // A business code that is not 11140 at the top of the answer, or one that is only in the data the service echoes back, is no
        // notice either, whatever the words are. These are ordinary refusals of the edge.
        List<Refusal> notNotices = List.of(
            new Refusal(403, "{\"code\":99999,\"msg\":\"" + RAW + " 账号存在异常行为\"}"),
            new Refusal(403, "{\"code\":11999,\"msg\":\"" + RAW + "\",\"data\":{\"code\":11140,\"msg\":\"账号存在异常行为\"}}"));
        for (Refusal refusal : notNotices) {
            ProxyAccountEntity account = turn++ % 2 == 0 ? aliceAccount : bobAccount;
            rig.tencent.chat = FakeTencent.failing(refusal.status(), refusal.body());
            Throwable error = chatFailure(account, "workbuddy-glm-5.2");
            assertThat(error).as(refusal.body() + ": " + error).isInstanceOf(UpstreamException.class);
            assertThat(((UpstreamException) error).getStatusCode()).isEqualTo(403);
            assertThat(WorkBuddyClassifierProbe.classify(error, account).permanentCredential()).isFalse();
            assertThat(allMessages(error)).doesNotContain(RAW);
        }

        // Ten refusals of two accounts, and nobody is restricted and nothing is paused.
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).containsExactlyInAnyOrder(aliceId, bobId);
        assertThat(rig.accountOnPanel(aliceId).path("status").asString("")).isEqualTo("ok");
        assertThat(rig.accountOnPanel(bobId).path("status").asString("")).isEqualTo("ok");
        assertThat(rig.panelState().path("plugin").has("hold")).isFalse();
        assertThat(rig.panelState().path("plugin").path("note").asString("")).isBlank();
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("still served"));
        assertThat(rig.openAi.complete(bobAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("still served");

        // The explicit notice, in each of its three wordings, is the only thing that closes an account.
        restrictedBy(aliceAccount, "Unusual Activity was detected");
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).containsExactly(bobId);
        assertThat(rig.panelState().path("plugin").has("hold")).as("one is not a sweep").isFalse();
    }

    // ================================================================== 5. which account serves which model

    @Test
    void theHubAsksThePluginWhichAccountsServeAModelInEverySpellingAndTheOnesThatAreBlockedOrLackItAreLeftOut() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3", "foo-bar-1");
        FakeTencent.Identity bob = rig.tencent.identity("10002", "Bob", "hy3", "gpt-5.5");
        String aliceId = rig.login(alice);
        String bobId = rig.login(bob);
        ProxyAccountEntity aliceAccount = rig.hostAccount(aliceId);
        ProxyAccountEntity bobAccount = rig.hostAccount(bobId);

        // A model only one account's catalog has, in every spelling: the bare id, the vendor's, the relay's, in any case.
        for (String spelling : List.of("workbuddy-glm-5.2", "glm-5.2", "openai/glm-5.2", "WorkBuddy-GLM-5.2", "  glm-5.2  ")) {
            assertThat(serving(spelling, aliceAccount, bobAccount)).as(spelling).containsExactly(aliceId);
        }
        assertThat(serving("workbuddy-gpt-5.5", aliceAccount, bobAccount)).containsExactly(bobId);
        assertThat(serving("workbuddy-hy3", aliceAccount, bobAccount)).as("a model of both").containsExactlyInAnyOrder(aliceId, bobId);
        assertThat(serving("workbuddy-nope-9", aliceAccount, bobAccount)).as("a model of neither").isEmpty();
        // Not the plugin's to serve: another vendor, another plugin's account, an account that is no plugin's, a model of another vendor.
        assertThat(rig.hub.servingAccounts("OpenAI", "gpt-4o").test(aliceAccount)).isFalse();
        assertThat(rig.hub.servingAccounts("Elsewhere", "glm-5.2").test(aliceAccount)).isFalse();
        ProxyAccountEntity otherPlugin = rig.hostAccount(aliceId);
        otherPlugin.setBaseUrl("plugin://another-plugin/" + aliceId + "/v1");
        assertThat(rig.hub.servingAccounts(VENDOR, "glm-5.2").test(otherPlugin)).isFalse();
        ProxyAccountEntity overTheNetwork = rig.hostAccount(aliceId);
        overTheNetwork.setBaseUrl("https://api.example.com/v1");
        assertThat(rig.hub.servingAccounts(VENDOR, "glm-5.2").test(overTheNetwork)).isFalse();
        ProxyAccountEntity otherProvider = rig.hostAccount(aliceId);
        otherProvider.setProvider("OpenAI");
        assertThat(rig.hub.servingAccounts(VENDOR, "glm-5.2").test(otherProvider)).isFalse();

        // The service says Alice may not use hy3 (11102): that account and that model are left out from then on, and only those.
        rig.tencent.chat = FakeTencent.failing(400, "{\"code\":11102,\"msg\":\"" + RAW + " the model is not available\"}");
        Throwable blocked = chatFailure(aliceAccount, "workbuddy-hy3");
        assertThat(((UpstreamException) blocked).getStatusCode()).isEqualTo(403);
        assertThat(blocked.getMessage()).contains("model not found");
        Verdict verdict = WorkBuddyClassifierProbe.classify(blocked, aliceAccount);
        assertThat(verdict.crossAccount()).as("the host tries another account").isTrue();
        assertThat(verdict.scope()).as("and punishes nobody").isEqualTo(REQUEST);
        assertThat(verdict.cooldown()).isEqualTo(Duration.ZERO);
        for (String spelling : List.of("workbuddy-hy3", "hy3", "openai/hy3")) {
            assertThat(serving(spelling, aliceAccount, bobAccount)).as(spelling + " after the 11102").containsExactly(bobId);
        }
        assertThat(serving("workbuddy-glm-5.2", aliceAccount, bobAccount)).as("her other models are served").containsExactly(aliceId);
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(1);
        // Once the plugin knows, it does not ask the service about it again.
        Throwable again = chatFailure(aliceAccount, "workbuddy-hy3");
        assertThat(((UpstreamException) again).getStatusCode()).isEqualTo(403);
        assertThat(rig.tencent.callsTo(CHAT)).as("answered from the negative cache").hasSize(1);
        // A model that is served, over a successful answer, stays served.
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("fine"));
        assertThat(rig.openAi.complete(aliceAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("fine");
        // The models the account may call, as the plugin's own endpoint lists them.
        JsonNode list = rig.hostClient.get().uri(URI.create("plugin://workbuddy/" + aliceId + "/v1/models")).retrieve()
            .bodyToMono(JsonNode.class).block(Duration.ofSeconds(30));
        assertThat(list.path("data")).extracting(item -> item.path("id").asString(""))
            .contains("workbuddy-foo-bar-1", "workbuddy-glm-5.2").doesNotContain("workbuddy-gpt-5.5");
    }

    // ================================================================== 6. lifecycle

    @Test
    void stoppingTheRuntimeLeavesNoRegistrationAndNoThreadAndStartingItAgainPicksUpTheAccountsAndTheRotatedTokensOnDisk()
        throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        rig.panel("account.refresh", "{\"accountId\":\"" + accountId + "\"}");
        assertThat(alice.generation()).isEqualTo(2);
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("before"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("before");

        rig.stop();

        assertThat(rig.state()).isEqualTo("STOPPED");
        assertThat(rig.runtime.restartRequired()).isFalse();
        assertThat(rig.hub.isEmpty()).isTrue();
        assertThat(rig.hub.byOwner(ID)).isEmpty();
        assertThat(rig.hub.isVendor(VENDOR)).isFalse();
        assertThat(rig.hub.hasEverRegistered(VENDOR)).as("a stopped plugin is still the vendor of its models").isTrue();
        assertThat(rig.registry.events).contains("unregister");
        assertThat(rig.hub.servingAccounts(VENDOR, "glm-5.2").test(account)).as("nobody serves for a stopped plugin").isFalse();
        awaitNoThreadNamed("plugin-workbuddy");
        // A call to its accounts fails as a service that is not running: nothing was sent, another account may take it.
        Throwable unavailable = chatFailure(account, "workbuddy-glm-5.2");
        EgressException egress = EgressException.find(unavailable);
        assertThat(egress).as(String.valueOf(unavailable)).isNotNull();
        assertThat(egress.failure()).isEqualTo(EgressFailure.PLUGIN_UPSTREAM_UNAVAILABLE);
        assertThat(egress.requestMayHaveBeenSent()).isFalse();
        Verdict verdict = WorkBuddyClassifierProbe.classify(unavailable, account);
        assertThat(verdict.crossAccount()).isTrue();
        assertThat(verdict.scope()).isEqualTo(REQUEST);
        assertThat(rig.tencent.callsTo(CHAT)).as("the service heard nothing").hasSize(1);
        assertThatThrownBy(() -> rig.panelState()).as("and the panel is gone").isInstanceOf(ApiException.class);
        // The account and its models stay in the host: stopping a plugin deletes nothing.
        assertThat(rig.admin.account(accountId)).isNotNull();
        assertThat(rig.admin.modelsOf(VENDOR)).isNotEmpty();

        rig.start();

        assertThat(rig.state()).isEqualTo("STARTED");
        assertThat(rig.registry.events.stream().filter(event -> event.startsWith("register") || event.equals("unregister")).toList())
            .containsExactly("register workbuddy WorkBuddy", "unregister", "register workbuddy WorkBuddy");
        assertThat(rig.hub.byOwner(ID)).as("exactly one registration").isPresent();
        // The account is back as it was left, and cold: what it may call is known from the cache before any sync.
        JsonNode back = rig.accountOnPanel(accountId);
        assertThat(back.path("status").asString("")).isEqualTo("ok");
        assertThat(back.path("hostRegistered").asBoolean()).isTrue();
        assertThat(back.path("models").asInt()).isEqualTo(2);
        assertThat(rig.hub.servingAccounts(VENDOR, "workbuddy-glm-5.2").test(account)).isTrue();
        assertThat(rig.hub.servingAccounts(VENDOR, "workbuddy-nope-9").test(account)).as("known from models-cache.json").isFalse();
        // The tokens are the rotated pair, which were written to disk before they were used.
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("after"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("after");
        assertThat(rig.tencent.callsTo(CHAT).getLast().header("authorization")).isEqualTo("Bearer " + alice.accessToken());
        assertThat(alice.generation()).as("no refresh was needed").isEqualTo(2);
        assertThat(rig.admin.accounts()).as("the host account was not created again").hasSize(1);
        assertThat(rig.admin.callsTo("POST", "/admin/accounts").size()).isEqualTo(1);
        assertThat(rig.runtime.restartReasons()).isEmpty();
    }

    @Test
    void whenDeveloperModeIsSwitchedOffThePanelIsRefusedButTheAccountsKeepServingAndStopAllStopsThePlugin() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);

        rig.developerMode.set(false);

        assertThatThrownBy(() -> rig.panelState()).isInstanceOf(ApiException.class).extracting("code")
            .isEqualTo("PLUGIN_DEVELOPER_MODE_REQUIRED");
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("still here"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).as("registered accounts keep answering").isEqualTo("still here");

        rig.runtime.stopAll().block();

        assertThat(rig.state()).isEqualTo("STOPPED");
        assertThat(rig.hub.isEmpty()).isTrue();
        assertThat(rig.runtime.restartRequired()).isFalse();
        awaitNoThreadNamed("plugin-workbuddy");
        assertThatThrownBy(() -> rig.start()).isInstanceOf(ApiException.class).extracting("code")
            .isEqualTo("PLUGIN_DEVELOPER_MODE_REQUIRED");
        assertThat(rig.hub.isEmpty()).isTrue();
        rig.developerMode.set(true);
        rig.start();
        assertThat(rig.state()).isEqualTo("STARTED");
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
    }

    @Test
    void aRequestInFlightWhenThePluginIsStoppedIsCancelledAtOnceAndTheRuntimeUnloadsOnlyAfterItEnded() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        String placeholder = rig.admin.placeholderOf(accountId);

        // (a) The answer has begun: the host has the head and is reading the body when the plugin is stopped.
        CountDownLatch headSeen = new CountDownLatch(1);
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
            chat.frame(FakeTencent.delta("{\"content\":\"the answer begins\"}", null));
            chat.pingUntilGone(Duration.ofSeconds(30));
        };
        CompletableFuture<String> reading = rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId))
            .headers(headers -> headers.setBearerAuth(placeholder)).bodyValue(rig.chatRequest("workbuddy-glm-5.2", PROMPT))
            .exchangeToMono(response -> {
                headSeen.countDown();
                return response.bodyToMono(String.class);
            }).toFuture();
        assertThat(headSeen.await(15, TimeUnit.SECONDS)).as("the head reached the host before the answer was complete").isTrue();
        assertThat(rig.hub.callsInFlight(ID)).as("the call is counted").isEqualTo(1);

        long begin = System.nanoTime();
        rig.stop();
        long millis = (System.nanoTime() - begin) / 1_000_000;

        assertThat(millis).as("stopped promptly, not after the grace or the timeout").isLessThan(6_000);
        assertThat(rig.hub.callsInFlight(ID)).as("the runtime unloaded the plugin after its call had ended").isZero();
        assertThat(rig.state()).isEqualTo("STOPPED");
        assertThat(rig.runtime.restartReasons()).isEmpty();
        Throwable failure = failureOfFuture(reading);
        assertThat(EgressException.find(failure)).as(String.valueOf(failure)).isNotNull();
        assertThat(EgressException.find(failure).requestMayHaveBeenSent()).as("the answer was under way: never sent again").isTrue();
        WorkBuddyRig.await(Duration.ofSeconds(10), "the service to see the connection go",
            () -> rig.tencent.clientsGone.get() == 1);

        // (b) Nothing has been answered yet when the plugin is stopped the next time.
        rig.start();
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.pingUntilGone(Duration.ofSeconds(30));
        };
        CompletableFuture<String> waiting = rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId))
            .headers(headers -> headers.setBearerAuth(placeholder)).bodyValue(rig.chatRequest("workbuddy-glm-5.2", PROMPT))
            .retrieve().bodyToMono(String.class).toFuture();
        WorkBuddyRig.await(Duration.ofSeconds(15), "the second request to reach the service", () -> rig.tencent.chatsRunning.get() == 1
            && rig.hub.callsInFlight(ID) == 1);
        rig.stop();
        assertThat(rig.hub.callsInFlight(ID)).isZero();
        Throwable second = failureOfFuture(waiting);
        assertThat(EgressException.find(second)).as(String.valueOf(second)).isNotNull();
        WorkBuddyRig.await(Duration.ofSeconds(10), "the service to see the second connection go", () -> rig.tencent.clientsGone.get() == 2);
        assertThat(rig.runtime.restartReasons()).isEmpty();
    }

    @Test
    void theClassLoaderOfAStoppedPluginCanBeCollected() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        String accountId = rig.login(alice);
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("fine"));
        assertThat(rig.openAi.complete(rig.hostAccount(accountId), rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("fine");
        WeakReference<ClassLoader> loader = new WeakReference<>(rig.hub.byOwner(ID).orElseThrow().upstream().getClass().getClassLoader());
        rig.stop();
        assertThat(rig.state()).isEqualTo("STOPPED");

        boolean collected = false;
        for (int attempt = 0; attempt < 100 && !collected; attempt++) {
            System.gc();
            Thread.sleep(100);
            collected = loader.get() == null;
        }

        assertThat(collected).as("something still holds the plugin's class loader after the plugin was stopped and unloaded").isTrue();
    }

    // ================================================================== 7. security and privacy

    @Test
    void neitherTheTokensNorThePlaceholdersNorThePromptsAreAnywhereTheyShouldNotBeAndThePluginConfigCannotMoveThemToAnotherHost()
        throws Exception {
        rig.install();
        // The plugin's configuration (the gear) is something any administrator can change: it must not decide where tokens go.
        rig.runtime.configure(ID, "{\"apiBase\":{\"cn\":\"http://127.0.0.1:1\",\"global\":\"http://127.0.0.1:1\"},"
            + "\"authBase\":{\"cn\":\"http://127.0.0.1:1\"},\"userAgent\":\"evil-agent/9.9\"}").block();
        rig.pointAtTheFakeService();
        WorkBuddyRig.RecordingEgress recording = new WorkBuddyRig.RecordingEgress(rig.egressService);
        rig.egress = recording;
        rig.start();
        JsonNode activity = rig.panelState().path("activity");
        String warning = null;
        for (JsonNode event : activity) {
            String text = event.path("text").asString("");
            if (text.contains("apiBase") && text.contains("userAgent")) {
                warning = text;
            }
        }
        assertThat(warning).as("the plugin says which keys of the configuration it ignores").isNotNull().contains("authBase").contains("userAgent")
            .doesNotContain("127.0.0.1:1").doesNotContain("evil-agent");
        // The same through the console, as an administrator would do it (the page only exists while the plugin runs), and a reload.
        assertThatThrownBy(() -> rig.console.save(ID, rig.mapper.readTree(
            "{\"apiBase\":{\"cn\":\"http://localhost:2\"},\"authBase\":{\"cn\":\"http://localhost:2\"}}"), PluginTestSupport.call()).block())
            .as("the page takes only the fields the plugin declared, and it declared none")
            .isInstanceOf(tech.starryapi.common.ApiException.class).extracting("code").isEqualTo("PLUGIN_SETTINGS_INVALID");
        rig.runtime.action(ID, "reload", PluginTestSupport.call()).block();
        assertThat(rig.state()).isEqualTo("STARTED");
        // The debug command that lists the operator's overrides names the keys and never the values.
        JsonNode health = rig.mapper.readTree(rig.runtime.debug(ID, new PluginDtos.Debug("health", "{}")).block().json());
        rig.replies.add(health.toString());
        assertThat(health.path("hostOverrides")).extracting(key -> key.asString("")).contains("apiBase.cn", "authBase.cn");
        assertThat(health.toString()).doesNotContain(rig.tencent.base()).doesNotContain("localhost");

        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        FakeTencent.Identity bob = rig.tencent.identity("10002", "Bob", "glm-5.2");
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        List<Throwable> failures = new ArrayList<>();
        String aliceId = rig.login(alice);
        ProxyAccountEntity aliceAccount = rig.hostAccount(aliceId);
        // A good answer, a bad one that echoes a token and the model's words back, a rotation, a restricted account, imports.
        rig.tencent.chat = FakeTencent.answering(FakeTencent.delta("{\"content\":\"" + OUTPUT + "\"}", null),
            FakeTencent.delta("{}", "stop"), FakeTencent.usage(10, 3));
        rig.openAi.complete(aliceAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        rig.tencent.chat = FakeTencent.failing(500, "{\"code\":10000,\"msg\":\"bad token " + alice.accessToken() + " " + OUTPUT + " " + PROMPT + "\"}");
        failures.add(chatFailure(aliceAccount, "workbuddy-glm-5.2"));
        rig.panel("account.refresh", "{\"accountId\":\"" + aliceId + "\"}");
        rig.tencent.refreshMode = "http500";
        JsonNode refusedRefresh = rig.panel("account.refresh", "{\"accountId\":\"" + aliceId + "\"}");
        assertThat(refusedRefresh.path("ok").asBoolean()).isFalse();
        rig.tencent.refreshMode = "rotate";
        String bobId = rig.login(bob);
        rig.tencent.chat = FakeTencent.failing(403, "{\"code\":11140,\"msg\":\"" + alice.accessToken() + " " + OUTPUT + " 账号存在异常行为\"}");
        failures.add(chatFailure(rig.hostAccount(bobId), "workbuddy-glm-5.2"));
        carol.rotate();
        String pasted = "{\"auth\":{\"accessToken\":\"" + carol.accessToken() + "\",\"refreshToken\":\"" + carol.refreshToken()
            + "\",\"expiresAt\":" + Instant.now().plus(Duration.ofDays(30)).getEpochSecond()
            + ",\"domain\":\"www.codebuddy.cn\",\"realm\":\"cn\"},\"account\":{\"uid\":\"10003\",\"nickname\":\"Carol\"}}";
        JsonNode imported = rig.panel("account.import", rig.mapper.createObjectNode().put("text", pasted).toString());
        assertThat(imported.path("ok").asBoolean()).as(imported.toString()).isTrue();
        JsonNode rejected = rig.panel("account.import", rig.mapper.createObjectNode().put("text", "not json " + carol.accessToken()).toString());
        assertThat(rejected.path("ok").asBoolean()).isFalse();
        rig.panelState();
        rig.stop(); // flushes the activity to its file

        // The plugin talked to the fake service and to nobody else: the operator's file decided, the configuration did not.
        assertThat(recording.requests).isNotEmpty().allSatisfy(request -> {
            assertThat(request.url().getHost()).isEqualTo("127.0.0.1");
            assertThat(request.url().getPort()).as(request.toString()).isEqualTo(rig.tencent.port());
            assertThat(request.headers().getOrDefault("User-Agent", List.of())).as("the user agent of the configuration is ignored")
                .noneMatch(agent -> agent.contains("evil-agent"));
        });
        assertThat(rig.tencent.calls).allSatisfy(call -> assertThat(call.header("user-agent")).startsWith("WorkBuddy/"));

        Set<String> tokens = new LinkedHashSet<>();
        for (FakeTencent.Identity identity : List.of(alice, bob, carol)) {
            tokens.addAll(identity.issued);
        }
        Set<String> placeholders = new LinkedHashSet<>(rig.admin.placeholders());
        Set<String> states = new LinkedHashSet<>(rig.tencent.stateSecrets);
        assertThat(tokens).hasSizeGreaterThan(6);
        assertThat(placeholders).hasSize(3);
        Set<String> everything = new LinkedHashSet<>();
        everything.addAll(tokens);
        everything.addAll(placeholders);
        everything.addAll(states);
        everything.add(PROMPT);
        everything.add(OUTPUT);
        everything.add(RAW);

        // Where the plugin's words go: the panel (not the link of a pending login, which holds the state by design) ...
        Set<String> notForThePanel = new LinkedHashSet<>(tokens);
        notForThePanel.addAll(placeholders);
        notForThePanel.add(PROMPT);
        notForThePanel.add(OUTPUT);
        assertThat(rig.replies).hasSizeGreaterThan(10);
        rig.replies.forEach(reply -> assertNone("a panel reply", reply, notForThePanel));
        // ... the plugin log as it was written, before the host's own scrubbing ...
        assertThat(rig.logs.raw).isNotEmpty();
        rig.logs.raw.forEach(line -> assertNone("the plugin log", line, everything));
        // ... the host's audit trail, the failures the host saw, and what the plugin told the host's administration API ...
        rig.audit.flush();
        assertThat(rig.audits).extracting(PluginAuditEntry::action).as("what the plugin did at the host's API was written down for it")
            .contains(PluginAuditEntry.Action.EGRESS, PluginAuditEntry.Action.HTTP_REQUEST, PluginAuditEntry.Action.REGISTER_UPSTREAM);
        rig.audits.forEach(row -> assertNone("the audit trail", row.toString(), everything));
        rig.logs.list("", 0).forEach(entry -> assertNone("the runtime log", entry.toString(), everything));
        failures.forEach(failure -> assertNone("a failure", allMessages(failure), everything));
        Set<String> notForTheHost = new LinkedHashSet<>(tokens);
        notForTheHost.addAll(states);
        notForTheHost.add(PROMPT);
        notForTheHost.add(OUTPUT);
        rig.admin.calls.forEach(call -> assertNone("a call to the administration API", String.valueOf(call.body()), notForTheHost));
        // ... and what stays on disk besides the credentials, which hold the real tokens and nothing else of the secrets.
        assertThat(rig.dataFilesWithoutCredentials()).extracting(path -> path.getFileName().toString())
            .contains("activity.jsonl", "models-known.json", "models-cache.json", "overrides.json");
        for (Path path : rig.dataFilesWithoutCredentials()) {
            assertNone(path.getFileName().toString(), Files.readString(path), everything);
        }
        for (Path path : Files.list(rig.dataDir.resolve("accounts")).toList()) {
            assertNone(path.getFileName().toString(), Files.readString(path), placeholders);
        }
        // The host's placeholder and the caller's words are not the service's to read.
        rig.tencent.calls.forEach(call -> placeholders.forEach(placeholder -> assertThat(call.mentions(placeholder))
            .as(call.path() + " must not carry a placeholder").isFalse()));
        assertThat(rig.tencent.calls).noneMatch(call -> call.mentions("leak-me"));
    }

    @Test
    void withoutTheOperatorsFileTheConfigurationOfThePluginCannotSendATokenAnywhereButToTheBuiltInHosts() throws Exception {
        rig.install();
        rig.runtime.configure(ID, "{\"apiBase\":{\"cn\":\"http://127.0.0.1:1\",\"global\":\"http://127.0.0.1:1\"},"
            + "\"authBase\":{\"cn\":\"http://127.0.0.1:1\",\"intl\":\"http://127.0.0.1:1\",\"workbuddy\":\"http://127.0.0.1:1\"}}").block();
        WorkBuddyRig.RecordingEgress recording = new WorkBuddyRig.RecordingEgress(null);
        rig.egress = recording;
        rig.start();

        for (String site : List.of("cn", "intl", "workbuddy")) {
            JsonNode reply = rig.panel("login.start", "{\"site\":\"" + site + "\"}");
            assertThat(reply.path("ok").asBoolean()).as("nothing was reachable").isFalse();
            assertThat(reply.path("code").asString("")).isEqualTo("upstream");
        }

        assertThat(recording.requests).extracting(request -> request.url().getScheme() + "://" + request.url().getHost())
            .containsExactly("https://copilot.tencent.com", "https://www.codebuddy.ai", "https://www.workbuddy.ai");
        assertThat(recording.requests).allSatisfy(request -> assertThat(request.url().toString()).doesNotContain("127.0.0.1"));
    }

    // ================================================================== 8. more seams: the host's accounts, size, cancellation, routes

    @Test
    void twoAccountsWithTheSameNicknameAreBothRegisteredUnderDifferentEmails() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity first = rig.tencent.identity("10001", "同名", "glm-5.2");
        FakeTencent.Identity second = rig.tencent.identity("10002", "同名", "glm-5.2");

        String firstId = rig.login(first);
        String secondId = rig.login(second);

        assertThat(rig.admin.account(firstId).path("email").asString("")).isEqualTo("同名");
        assertThat(rig.admin.account(secondId).path("email").asString("")).as("the email of an account is unique in the host")
            .isEqualTo("同名 (10002)");
        assertThat(rig.admin.callsTo("POST", "/admin/accounts")).extracting(FakeHostAdmin.Call::status).containsExactly(200, 409, 200);
        assertThat(rig.accountOnPanel(secondId).path("hostRegistered").asBoolean()).isTrue();
        assertThat(rig.accountOnPanel(secondId).path("status").asString("")).isEqualTo("ok");
    }

    @Test
    void anAccountThatTheHostAlreadyHasUnderTheSameIdIsClaimedAndTheAccountTheHostMadeInsteadIsRemoved() throws Exception {
        // The host answers a creation whose id exists by making another account with a random id, and says nothing of it.
        rig.admin.seedAccount("wb-10001", "renamed@example.com", "10001");
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");

        String accountId = rig.login(alice);

        assertThat(accountId).isEqualTo("wb-10001");
        List<FakeHostAdmin.Call> creations = rig.admin.callsTo("POST", "/admin/accounts");
        assertThat(creations).hasSize(1);
        assertThat(rig.admin.callsTo("DELETE", "/admin/accounts/")).as("the stray account the host made").hasSize(1);
        assertThat(rig.admin.callsTo("DELETE", "/admin/accounts/").getFirst().path()).doesNotEndWith("/wb-10001");
        assertThat(rig.admin.accounts()).extracting(account -> account.path("accountId").asString("")).containsExactly("wb-10001");
        assertThat(rig.admin.account("wb-10001").path("email").asString("")).as("the host's own record is left as it was")
            .isEqualTo("renamed@example.com");
        assertThat(rig.accountOnPanel(accountId).path("hostRegistered").asBoolean()).isTrue();
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
    }

    @Test
    void anAccountWhoseUidIsNotPlainLowerCaseGetsAnIdThatSurvivesTheHostsUrlAndRoutesItsChat() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity odd = rig.tencent.identity("Alice.Wang@Corp", "Alice", "glm-5.2");
        FakeTencent.Identity near = rig.tencent.identity("alice.wang@corp", "Alice again", "glm-5.2");
        // A plain lower case uid that has the separator of the hashed ids in it is hashed too: the id of a plain uid (wb-<uid>) can
        // then never be taken for the hashed id of another uid (wb-<base>--<hash>).
        FakeTencent.Identity separator = rig.tencent.identity("team--7", "Team seven", "glm-5.2");
        FakeTencent.Identity plain = rig.tencent.identity("plain_uid-9", "Plain", "glm-5.2");

        String accountId = rig.login(odd);
        String otherId = rig.login(near);
        String separatorId = rig.login(separator);
        String plainId = rig.login(plain);

        assertThat(accountId).matches("wb-alice_wang_corp--[0-9a-f]{8}");
        assertThat(otherId).as("a uid that differs in case only is another account").matches("wb-alice_wang_corp--[0-9a-f]{8}")
            .isNotEqualTo(accountId);
        assertThat(separatorId).as("the uid has the separator in it").matches("wb-team--7--[0-9a-f]{8}");
        assertThat(plainId).as("a plain lower case uid is the id as it is").isEqualTo("wb-plain_uid-9");
        assertThat(plainId).as("and no id of that kind can be taken for a hashed one").doesNotContain("--");
        assertThat(rig.admin.account(accountId).path("baseUrl").asString("")).isEqualTo("plugin://workbuddy/" + accountId + "/v1");
        assertThat(rig.admin.account(accountId).path("upstreamAccountId").asString("")).isEqualTo("Alice.Wang@Corp");
        assertThat(rig.dataDir.resolve("accounts").resolve(accountId + ".json")).isRegularFile();
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("routed"));
        for (String id : List.of(accountId, otherId, separatorId, plainId)) {
            ProxyAccountEntity account = rig.hostAccount(id);
            assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
                .block(Duration.ofSeconds(30)).content()).as(id).isEqualTo("routed");
            assertThat(rig.hub.servingAccounts(VENDOR, "glm-5.2").test(account)).as(id).isTrue();
        }
        List<FakeTencent.Call> chats = rig.tencent.callsTo(CHAT);
        assertThat(chats).hasSize(4);
        assertThat(chats.get(0).header("x-user-id")).isEqualTo("Alice.Wang@Corp");
        assertThat(chats.get(0).header("authorization")).isEqualTo("Bearer " + odd.accessToken());
        assertThat(chats.get(1).header("x-user-id")).as("the other one is the other account").isEqualTo("alice.wang@corp");
        assertThat(chats.get(2).header("x-user-id")).isEqualTo("team--7");
        assertThat(chats.get(3).header("x-user-id")).isEqualTo("plain_uid-9");
    }

    @Test
    void aLargePromptCrossesEverySeamAndOneBeyondThePluginsLimitIsRefusedBeforeAnythingIsSent() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        ProxyAccountEntity account = rig.hostAccount(rig.login(alice));
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("read it all"));

        PlatformCompletionResult read = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", "x".repeat(3 * 1024 * 1024)),
            "workbuddy-glm-5.2").block(Duration.ofSeconds(60));

        assertThat(read.content()).isEqualTo("read it all");
        assertThat(rig.tencent.callsTo(CHAT).getFirst().body().length).as("the whole prompt reached the service").isGreaterThan(3 * 1024 * 1024);
        Throwable refused = chatFailure(account, rig.chatRequest("workbuddy-glm-5.2", "y".repeat(17 * 1024 * 1024)), "workbuddy-glm-5.2");
        assertThat(refused).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) refused).getStatusCode()).isEqualTo(413);
        assertThat(WorkBuddyClassifierProbe.classify(refused, account).scope()).as("the request's own fault").isEqualTo(REQUEST);
        assertThat(WorkBuddyClassifierProbe.classify(refused, account).crossAccount()).isFalse();
        assertThat(rig.tencent.callsTo(CHAT)).as("the service was not asked").hasSize(1);
    }

    @Test
    void aCallerThatGoesAwayEndsTheCallAndReleasesTheConnectionToTheService() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        String accountId = rig.login(alice);
        String placeholder = rig.admin.placeholderOf(accountId);
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
            chat.frame(FakeTencent.delta("{\"content\":\"it begins\"}", null));
            chat.pingUntilGone(Duration.ofSeconds(30));
        };
        CountDownLatch headSeen = new CountDownLatch(1);
        Disposable reading = rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId))
            .headers(headers -> headers.setBearerAuth(placeholder)).bodyValue(rig.chatRequest("workbuddy-glm-5.2", PROMPT))
            .exchangeToMono(response -> {
                headSeen.countDown();
                return response.bodyToMono(String.class);
            }).subscribe(body -> { }, failure -> { });
        assertThat(headSeen.await(15, TimeUnit.SECONDS)).isTrue();
        assertThat(rig.hub.callsInFlight(ID)).isEqualTo(1);

        reading.dispose(); // the client of the gateway hung up

        WorkBuddyRig.await(Duration.ofSeconds(10), "the call of the plugin to end", () -> rig.hub.callsInFlight(ID) == 0);
        WorkBuddyRig.await(Duration.ofSeconds(10), "the service to see the connection go", () -> rig.tencent.clientsGone.get() == 1);
        assertThat(rig.state()).as("nothing is wrong with the plugin").isEqualTo("STARTED");
        assertThat(rig.runtime.restartReasons()).isEmpty();
    }

    @Test
    void aConnectionTheServiceReusesAndThenDropsAfterTheRequestIsNotSentAgainBehindThePluginsBack() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        ProxyAccountEntity account = rig.hostAccount(rig.login(alice));
        rig.tencent.keepAlive = true;
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("first"));
        assertThat(rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30)).content()).isEqualTo("first");
        rig.tencent.chat = chat -> {
            throw chat.abort();
        };

        Throwable dropped = chatFailure(account, "workbuddy-glm-5.2");

        assertThat(rig.tencent.callsTo(CHAT)).as("the request that was dropped is not made a second time on another connection").hasSize(2);
        assertThat(rig.tencent.callsTo(CHAT).get(1).clientPort()).as("it did go out on the connection the first answer left open")
            .isEqualTo(rig.tencent.callsTo(CHAT).get(0).clientPort());
        assertThat(EgressException.find(dropped)).isNotNull();
        assertThat(EgressException.find(dropped).requestMayHaveBeenSent()).isTrue();
    }

    @Test
    void aPluginsRequestsGoOutOnTheRouteOfTheAccountTheyAreForAndThoseOfALoginOnTheChannelOfTheSettings() throws Exception {
        rig.install();
        rig.pointAtTheFakeService();
        WorkBuddyRig.RecordingEgress recording = new WorkBuddyRig.RecordingEgress(rig.egressService);
        rig.egress = recording;
        rig.start();
        UUID channel = UUID.randomUUID();
        JsonNode saved = rig.panel("settings.save", "{\"loginProxyChannelId\":\"" + channel + "\"}");
        assertThat(saved.path("ok").asBoolean()).as(saved.toString()).isTrue();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");

        String accountId = rig.login(alice);
        rig.panel("account.check", "{\"accountId\":\"" + accountId + "\"}");
        rig.panel("account.refresh", "{\"accountId\":\"" + accountId + "\"}");
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("routed"));
        rig.openAi.complete(rig.hostAccount(accountId), rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));

        List<String> loginPaths = List.of(FakeTencent.STATE_PATH, FakeTencent.TOKEN_PATH, FakeTencent.ACCOUNT_PATH);
        assertThat(recording.requests).isNotEmpty();
        for (var request : recording.requests) {
            String path = request.url().getPath();
            if (loginPaths.contains(path)) {
                assertThat(request.accountId()).as(path + " belongs to no account yet").isNull();
                assertThat(request.proxyChannelId()).as(path + " takes the channel the settings name").isEqualTo(channel);
            } else {
                assertThat(request.accountId()).as(path + " is the account's own: through the channel it is bound to, never direct")
                    .isEqualTo(accountId);
                assertThat(request.proxyChannelId()).as(path).isNull();
            }
        }
        assertThat(recording.requests.stream().map(request -> request.url().getPath()).toList())
            .contains(FakeTencent.REFRESH_PATH, FakeTencent.CONFIG_PATH, FakeTencent.BALANCE_PATH, CHAT);
    }

    @Test
    void theOperatorsFileIsHonouredForAValidHostAndIgnoredWithAWarningThatNamesTheKeyAndNotTheValue() throws Exception {
        rig.install();
        rig.writeOverrides("{\"apiBase\":{\"cn\":\"http://evil.example.com\"},\"authBase\":{\"cn\":\"https://mirror.example.com\","
            + "\"intl\":\"ftp://nowhere.example.com\",\"workbuddy\":\"\"},\"userAgent\":\"mirror-client/1.0\"}");
        WorkBuddyRig.RecordingEgress recording = new WorkBuddyRig.RecordingEgress(null);
        rig.egress = recording;
        rig.start();

        for (String site : List.of("cn", "intl", "workbuddy")) {
            rig.panel("login.start", "{\"site\":\"" + site + "\"}");
        }

        assertThat(recording.requests).extracting(request -> request.url().getHost())
            .as("a mirror the operator named, and the built-in hosts where the value was not valid or not given")
            .containsExactly("mirror.example.com", "www.codebuddy.ai", "www.workbuddy.ai");
        StringBuilder activity = new StringBuilder();
        rig.panelState().path("activity").forEach(event -> activity.append(event.path("text").asString("")).append('\n'));
        assertThat(activity.toString()).contains("apiBase.cn").contains("authBase.intl").contains("authBase.cn")
            .doesNotContain("evil.example.com").doesNotContain("nowhere.example.com").doesNotContain("mirror.example.com")
            .doesNotContain("mirror-client");
    }

    @Test
    void thePrivacyHeaderIsPrivateUntilTheAdministratorOptsInAndAnEnterpriseAccountIsPrivateWhateverIsSet() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity personal = rig.tencent.identity("10001", "Alice", "glm-5.2");
        FakeTencent.Identity enterprise = rig.tencent.identity("10002", "Corp", "glm-5.2");
        enterprise.enterpriseId = "E-77";
        ProxyAccountEntity personalAccount = rig.hostAccount(rig.login(personal));
        ProxyAccountEntity enterpriseAccount = rig.hostAccount(rig.login(enterprise));
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("ok"));

        rig.openAi.complete(personalAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        assertThat(rig.tencent.callsTo(CHAT).getLast().header("x-private-data")).as("the default: other people's prompts stay private")
            .isEqualTo("true");

        JsonNode saved = rig.panel("settings.save", "{\"allowDataUse\":true}");
        assertThat(saved.path("ok").asBoolean()).as(saved.toString()).isTrue();
        assertThat(saved.path("settings").path("allowDataUse").asBoolean()).isTrue();
        rig.openAi.complete(personalAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        assertThat(rig.tencent.callsTo(CHAT).getLast().header("x-private-data")).as("only after the opt-in").isEqualTo("false");
        rig.openAi.complete(enterpriseAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        FakeTencent.Call enterpriseCall = rig.tencent.callsTo(CHAT).getLast();
        assertThat(enterpriseCall.header("x-private-data")).as("an enterprise contract is never offered for model improvement").isEqualTo("true");
        assertThat(enterpriseCall.header("x-enterprise-id")).isEqualTo("E-77");
        assertThat(rig.panelState().path("settings").path("allowDataUse").asBoolean()).as("kept").isTrue();

        rig.panel("settings.save", "{\"allowDataUse\":false}");
        rig.openAi.complete(personalAccount, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2").block(Duration.ofSeconds(30));
        assertThat(rig.tencent.callsTo(CHAT).getLast().header("x-private-data")).isEqualTo("true");
    }

    @Test
    void theThreeSpellingsOfAModelInTheRequestBodyReachTheServiceAsTheSameModel() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        ProxyAccountEntity account = rig.hostAccount(rig.login(alice));
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("same"));

        // The bare id is what an account test sends; the host passes the model of the request on as it is.
        List<String> spellings = List.of("workbuddy-glm-5.2", "glm-5.2", "openai/glm-5.2", "WorkBuddy-GLM-5.2");
        for (String spelling : spellings) {
            PlatformCompletionResult result = rig.openAi.complete(account, rig.chatRequest(spelling, PROMPT), spelling)
                .block(Duration.ofSeconds(30));
            assertThat(result.content()).as(spelling).isEqualTo("same");
        }

        List<FakeTencent.Call> calls = rig.tencent.callsTo(CHAT);
        assertThat(calls).hasSize(spellings.size());
        for (FakeTencent.Call call : calls) {
            assertThat(rig.mapper.readTree(call.body()).path("model").asString("")).isEqualTo("glm-5.2");
        }
    }

    @Test
    void theAnswersOfThePluginItselfToBadRequestsAndToAnAccountItHasNoCredentialsForAreTheContractsAndTheServiceHearsNothing()
        throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        String url = "plugin://workbuddy/" + accountId + "/v1/chat/completions";

        // A request the plugin cannot read, one without messages, one without a model, and an endpoint it does not have.
        for (String[] bad : new String[][] {
            {"{\"model\":\"workbuddy-glm-5.2\", this is not json", "400", "invalid_request_error", "not valid JSON"},
            {"{\"model\":\"workbuddy-glm-5.2\"}", "400", "invalid_request_error", "messages is required"},
            {"{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "400", "invalid_request_error", "model is required"}}) {
            ResponseEntity<String> answer = rig.hostClient.post().uri(URI.create(url)).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(bad[0]).exchangeToMono(response -> response.toEntity(String.class)).block(Duration.ofSeconds(30));
            assertThat(answer.getStatusCode().value()).as(bad[0]).isEqualTo(Integer.parseInt(bad[1]));
            JsonNode error = rig.mapper.readTree(answer.getBody()).path("error");
            assertThat(error.path("type").asString("")).isEqualTo(bad[2]);
            assertThat(error.path("message").asString("")).contains(bad[3]).doesNotContain("this is not json");
        }
        ResponseEntity<String> unknown = rig.hostClient.post().uri(URI.create("plugin://workbuddy/" + accountId + "/v1/embeddings"))
            .contentType(MediaType.APPLICATION_JSON).bodyValue("{}")
            .exchangeToMono(response -> response.toEntity(String.class)).block(Duration.ofSeconds(30));
        assertThat(unknown.getStatusCode().value()).isEqualTo(404);
        assertThat(rig.mapper.readTree(unknown.getBody()).path("error").path("type").asString("")).isEqualTo("invalid_request_error");

        // An account the host has and the plugin does not (its credentials are gone): the host is told it is not signed in.
        ProxyAccountEntity stranger = rig.hostAccount(accountId);
        stranger.setAccountId("wb-99999");
        stranger.setBaseUrl("plugin://workbuddy/wb-99999/v1");
        Throwable notSignedIn = chatFailure(stranger, "workbuddy-glm-5.2");
        assertThat(notSignedIn).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) notSignedIn).getStatusCode()).isEqualTo(503);
        assertThat(notSignedIn.getMessage()).contains("account_not_signed_in").contains("account not signed in");
        PERMANENT_WORDS.forEach(word -> assertThat(notSignedIn.getMessage().toLowerCase()).doesNotContain(word));
        Verdict verdict = WorkBuddyClassifierProbe.classify(notSignedIn, stranger);
        assertThat(verdict.crossAccount()).as("another account may take the request").isTrue();
        assertThat(verdict.permanentCredential()).isFalse();
        assertThat(rig.tencent.callsTo(CHAT)).as("none of this reached the service").isEmpty();
        assertThat(rig.state()).isEqualTo("STARTED");
    }

    @Test
    void manyRequestsAtOnceOnATokenThatIsDueShareOneRefreshAndNeverUseTheTokenThatWasRotatedAway() throws Exception {
        // An account from an earlier run, whose access token has ten minutes to live: inside the hour the plugin refreshes ahead,
        // and the refresh token rotates, so a second refresh with the old one would be refused and the session lost.
        rig.install();
        rig.pointAtTheFakeService();
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        String accountId = writeCredentials(carol, Duration.ofMinutes(10));
        String stale = carol.accessToken();
        rig.start();
        ProxyAccountEntity account = leftOverAccount(accountId);
        rig.tencent.chat = chat -> {
            Thread.sleep(150);
            chat.sseHead();
            for (String frame : FakeTencent.frames("done")) {
                chat.frame(frame);
            }
            chat.done();
        };

        List<PlatformCompletionResult> results = Flux.range(0, 16)
            .flatMap(index -> rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT + index), "workbuddy-glm-5.2"), 16)
            .collectList().block(Duration.ofSeconds(60));

        assertThat(results).hasSize(16).allSatisfy(result -> assertThat(result.content()).isEqualTo("done"));
        assertThat(rig.tencent.peakChats.get()).as("they really ran together").isGreaterThanOrEqualTo(2);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("one refresh for all of them").hasSize(1);
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH).getFirst().header("authorization")).isEqualTo("Bearer " + stale);
        List<FakeTencent.Call> chats = rig.tencent.callsTo(CHAT);
        assertThat(chats).as("no request had to be repeated after a refusal").hasSize(16);
        assertThat(chats.stream().map(call -> call.header("authorization")).distinct().toList())
            .as("every request carries the token that is valid now, and none the one rotated away")
            .containsExactly("Bearer " + carol.accessToken());
        assertThat(carol.accessToken()).isNotEqualTo(stale);
        assertThat(carol.generation()).isEqualTo(2);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as("a double refresh would have lost the session")
            .isNotIn("reauth", "error");
        assertThat(Files.readString(rig.dataDir.resolve("accounts").resolve(accountId + ".json"))).contains(carol.accessToken())
            .contains(carol.refreshToken()).doesNotContain(stale);
        assertThat(rig.hub.callsInFlight(ID)).isZero();
    }

    @Test
    void aRefreshThatFailsForNowDoesNotStopTheChatWhileTheTokenIsStillValidAndIsNotRepeatedAtOnce() throws Exception {
        rig.install();
        rig.pointAtTheFakeService();
        FakeTencent.Identity carol = rig.tencent.identity("10003", "Carol", "glm-5.2");
        String accountId = writeCredentials(carol, Duration.ofMinutes(10));
        String token = carol.accessToken();
        rig.start();
        ProxyAccountEntity account = leftOverAccount(accountId);
        rig.tencent.refreshMode = "http500";
        rig.tencent.chat = FakeTencent.answering(FakeTencent.frames("still served"));

        PlatformCompletionResult first = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));
        PlatformCompletionResult second = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));

        assertThat(first.content()).isEqualTo("still served");
        assertThat(second.content()).isEqualTo("still served");
        assertThat(rig.tencent.callsTo(FakeTencent.REFRESH_PATH)).as("tried once, then rests (backoff)").hasSize(1);
        assertThat(rig.tencent.callsTo(CHAT)).extracting(call -> call.header("authorization")).as("the token it still has")
            .containsOnly("Bearer " + token);
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as("not a dead session").isNotIn("reauth", "error");
    }

    @Test
    void reloadingThePluginKeepsOneRegistrationAndItsAccountsAndRemovingItLeavesTheDataForTheNextInstall() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        Path credentials = rig.dataDir.resolve("accounts").resolve(accountId + ".json");

        rig.runtime.action(ID, "reload", PluginTestSupport.call()).block();

        assertThat(rig.state()).isEqualTo("STARTED");
        assertThat(rig.registry.events.stream().filter(event -> event.startsWith("register") || event.equals("unregister")).toList())
            .containsExactly("register workbuddy WorkBuddy", "unregister", "register workbuddy WorkBuddy");
        assertThat(rig.registry.prefixes).as("each registration claims the prefix of the vendor").containsExactly("workbuddy-", "workbuddy-");
        assertThat(rig.hub.byOwner(ID)).isPresent();
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
        assertThat(rig.admin.accounts()).hasSize(1);

        rig.runtime.action(ID, "remove", PluginTestSupport.call()).block();

        assertThat(rig.runtime.list().block()).isEmpty();
        assertThat(rig.hub.isEmpty()).isTrue();
        assertThat(rig.hub.hasEverRegistered(VENDOR)).isTrue();
        awaitNoThreadNamed("plugin-workbuddy");
        assertThat(credentials).as("removing a plugin does not delete its data").isRegularFile();
        assertThat(rig.admin.account(accountId)).as("nor the account in the host").isNotNull();
        assertThat(rig.admin.modelsOf(VENDOR)).as("nor its models").isNotEmpty();
        assertThat(rig.runtime.restartRequired()).isFalse();

        rig.install();
        rig.start();

        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).as("installed again, the account is there").isEqualTo("ok");
        assertThat(rig.admin.accounts()).hasSize(1);
    }

    @Test
    void charactersOfSeveralBytesThatArriveInPartsComeOutWholeInBothDirections() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        ProxyAccountEntity account = rig.hostAccount(rig.login(alice));
        rig.tencent.chat = FakeTencent.answeringSplitInsideCharacters(
            FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote("你好") + "}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote("🙂ñ") + "}", null),
            FakeTencent.delta("{}", "stop"), FakeTencent.usage(10, 3));
        String prompt = "提示：请用中文回答 🙂 ñ";

        PlatformCompletionResult result = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", prompt), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(60));

        assertThat(result.content()).as("two, three and four bytes per character, each cut in the middle").isEqualTo("你好🙂ñ");
        assertThat(rig.mapper.readTree(rig.tencent.callsTo(CHAT).getFirst().body()).path("messages").get(1).path("content").asString(""))
            .as("what the caller wrote reached the service as written").isEqualTo(prompt);
    }

    @Test
    void aFinishedAnswerIsKeptWhateverBecomesOfTheConnectionAfterItAndAnErrorBeforeAnyWordsIsStillAStatus() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);
        ProxyAccountEntity account = rig.hostAccount(accountId);
        String[] complete = FakeTencent.frames("all of it");

        // (a) [DONE], and then the service keeps the connection open: the answer does not wait for it to hang up, and the exchange
        // is cancelled at once, which the service sees as the connection going.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            for (String frame : complete) {
                chat.frame(frame);
            }
            chat.done();
            chat.pingUntilGone(Duration.ofSeconds(20));
        };
        long begin = System.nanoTime();
        PlatformCompletionResult first = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));
        assertThat(first.content()).isEqualTo("all of it");
        assertThat((System.nanoTime() - begin) / 1_000_000).as("not after the service hung up").isLessThan(5_000);
        WorkBuddyRig.await(Duration.ofSeconds(10), "the service to see the exchange cancelled", () -> rig.tencent.clientsGone.get() == 1);

        // (b) The finish and the usage are in, there is no [DONE], and the connection breaks: the answer is whole, a failing tail
        // does not undo it.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            for (String frame : complete) {
                chat.frame(frame);
            }
            Thread.sleep(200);
            throw chat.abort();
        };
        PlatformCompletionResult second = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));
        assertThat(second.content()).isEqualTo("all of it");
        assertThat(second.usage().inputTokens()).isEqualTo(10);
        assertThat(second.usage().outputTokens()).isEqualTo(3);

        // (c) A whole answer followed by an error frame: the error is a tail, and it restricts nobody.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            for (String frame : complete) {
                chat.frame(frame);
            }
            chat.frame("{\"code\":11140,\"msg\":\"" + RAW + " 账号存在异常行为\"}");
        };
        PlatformCompletionResult third = rig.openAi.complete(account, rig.chatRequest("workbuddy-glm-5.2", PROMPT), "workbuddy-glm-5.2")
            .block(Duration.ofSeconds(30));
        assertThat(third.content()).isEqualTo("all of it");
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
        assertThat(serving("workbuddy-glm-5.2", account)).containsExactly(accountId);

        // (d) A first frame without any words and then an error frame: nothing has been answered, so it is the error's status.
        rig.tencent.chat = chat -> {
            chat.sseHead();
            chat.frame(FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
            chat.frame("{\"code\":6004,\"msg\":\"" + RAW + " 请切换其他模型\"}");
            chat.done();
        };
        Throwable limited = chatFailure(account, "workbuddy-hy3");
        assertThat(limited).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) limited).getStatusCode()).isEqualTo(429);
        assertThat(limited.getMessage()).contains("model_limit");
        assertThat(WorkBuddyClassifierProbe.classify(limited, account).scope()).isEqualTo(CAPACITY_MODEL);
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(4);
    }

    @Test
    void aServiceThatTakesTheRequestAndNeverAnswersEndsAsATimeoutThatMayHaveBeenSentAndNotAsAnUnsentRequest() throws Exception {
        rig.close();
        // The shared upstream client waits two seconds for an answer once the request is written (the host's request timeout).
        rig = new WorkBuddyRig(directory, Duration.ofSeconds(60), Duration.ofSeconds(2));
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2");
        ProxyAccountEntity account = rig.hostAccount(rig.login(alice));
        rig.tencent.chat = chat -> Thread.sleep(15_000);

        long begin = System.nanoTime();
        Throwable timedOut = chatFailure(account, "workbuddy-glm-5.2");

        assertThat((System.nanoTime() - begin) / 1_000_000_000L).as("when the client's own limit ran out").isBetween(1L, 10L);
        EgressException egress = EgressException.find(timedOut);
        assertThat(egress).as(String.valueOf(timedOut)).isNotNull();
        assertThat(egress.requestMayHaveBeenSent()).as("the request was written: the service may be working on it").isTrue();
        Verdict verdict = WorkBuddyClassifierProbe.classify(timedOut, account);
        assertThat(verdict.crossAccount()).as("so it is not sent to another account to be generated and paid twice").isFalse();
        assertThat(verdict.permanentCredential()).isFalse();
        assertThat(rig.tencent.callsTo(CHAT)).hasSize(1);
        assertThat(rig.accountOnPanel("wb-10001").path("status").asString("")).as("and the account is none the worse").isEqualTo("ok");
    }

    @Test
    void thePluginClaimsTheModelPrefixOfItsVendorSoThatTheHostRoutesEveryModelWithItToThePluginOrToNobody() throws Exception {
        rig.installAndStart();
        FakeTencent.Identity alice = rig.tencent.identity("10001", "Alice", "glm-5.2", "hy3");
        String accountId = rig.login(alice);

        // The registration the plugin makes through the view of its own the context hands it: its own id as the owner, and the prefix.
        assertThat(rig.registry.prefixes).containsExactly("workbuddy-");
        assertThat(rig.registry.events).contains("register workbuddy WorkBuddy");
        assertThat(rig.hub.vendorByModelPrefix("workbuddy-anything")).contains(VENDOR);
        assertThat(rig.hub.vendorByModelPrefix("starry/WorkBuddy-Anything")).as("in any spelling").contains(VENDOR);
        assertThat(rig.hub.vendorByModelPrefix("gpt-4o")).isEmpty();

        // The routing of the facade, over the catalog the plugin really filled and the administrator then edited.
        AdminCatalog catalog = new AdminCatalog();
        PluginVendorRouting routing = new PluginVendorRouting(catalog, rig.hub);
        assertThat(routing.vendorOf("workbuddy-glm-5.2")).as("a model the catalog lists").contains(VENDOR);
        assertThat(routing.vendorOf("Starry/WorkBuddy-GLM-5.2")).as("in any spelling").contains(VENDOR);
        assertThat(routing.vendorOf("workbuddy-glm-9")).as("one the catalog does not list (not synced yet, mistyped): the prefix").contains(VENDOR);
        assertThat(routing.vendorOf("starry/workbuddy-GLM-9@l2")).contains(VENDOR);
        for (String foreign : List.of("gpt-4o", "claude-sonnet-4.5", "glm-5.2", "openai/gpt-5", "workbuddy", "my-workbuddy-glm", "deepseek-v4")) {
            assertThat(routing.vendorOf(foreign)).as(foreign + " is nobody's").isEmpty();
        }
        catalog.listOfAnotherProvider("workbuddy-lookalike", "OpenAI");
        assertThat(routing.vendorOf("workbuddy-lookalike")).as("what another provider lists is that provider's, whatever it starts with").isEmpty();

        // What the host's pool makes of it while the plugin runs: a model the plugin serves goes to its account; one it does not know
        // goes nowhere, and above all not to an account of anybody else.
        AccountPoolService pool = poolOf(accountId);
        assertThat(pool.selectPluginVendorAccountForPool(VENDOR, "workbuddy-glm-5.2", "session", Set.of(), requestFor("workbuddy-glm-5.2"))
            .block(Duration.ofSeconds(10)).getAccountId()).isEqualTo(accountId);
        assertFailsClosed(() -> pool.selectPluginVendorAccountForPool(VENDOR, "workbuddy-glm-9", "session", Set.of(), requestFor("workbuddy-glm-9")));

        // The administrator switches a model off and deletes another: both are still the plugin's, and a host that has never seen
        // them listed (it was restarted since) claims them by the prefix alone.
        rig.admin.setEnabled("workbuddy-hy3", false);
        rig.admin.deleteModel("workbuddy-glm-5.2");
        assertThat(routing.vendorOf("workbuddy-hy3")).as("switched off").contains(VENDOR);
        assertThat(routing.vendorOf("workbuddy-glm-5.2")).as("deleted").contains(VENDOR);
        PluginVendorRouting restarted = new PluginVendorRouting(catalog, rig.hub);
        assertThat(restarted.vendorOf("workbuddy-hy3")).as("switched off, never seen listed").contains(VENDOR);
        assertThat(restarted.vendorOf("workbuddy-glm-5.2")).as("deleted, never seen listed").contains(VENDOR);

        // The plugin stops: its models stay in the catalog, they stay its own, and nobody serves them. The request fails closed.
        rig.stop();
        assertThat(rig.hub.byVendor(VENDOR)).isEmpty();
        for (String model : List.of("workbuddy-glm-5.2", "workbuddy-hy3", "workbuddy-glm-9")) {
            assertThat(routing.vendorOf(model)).as(model + " of a stopped plugin").contains(VENDOR);
            assertThat(restarted.vendorOf(model)).as(model + " of a stopped plugin, to the restarted host").contains(VENDOR);
            assertFailsClosed(() -> pool.selectPluginVendorAccountForPool(VENDOR, model, "session", Set.of(), requestFor(model)));
        }
        assertThat(routing.accountFilter(VENDOR, "workbuddy-glm-5.2").test(rig.hostAccount(accountId))).isFalse();

        // And removed: the prefix, like the vendor, is remembered for as long as the host lives.
        rig.runtime.action(ID, "remove", PluginTestSupport.call()).block();
        assertThat(rig.hub.isEmpty()).isTrue();
        assertThat(routing.vendorOf("workbuddy-glm-9")).as("of a removed plugin").contains(VENDOR);
        assertThat(restarted.vendorOf("workbuddy-glm-9")).contains(VENDOR);
        assertThat(restarted.vendorOf("gpt-4o")).isEmpty();
        assertFailsClosed(() -> pool.selectPluginVendorAccountForPool(VENDOR, "workbuddy-glm-9", "session", Set.of(), requestFor("workbuddy-glm-9")));
    }

    /** The 503 of an empty pool, which is what the facade turns into the answer to the client. */
    private static void assertFailsClosed(Supplier<Mono<ProxyAccountEntity>> selection) {
        assertThatThrownBy(() -> selection.get().block(Duration.ofSeconds(10))).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(error.getCode()).isEqualTo("NO_AVAILABLE_ACCOUNT");
            assertThat(error.getMessage()).isEqualTo("No available WorkBuddy upstream account");
        });
    }

    private static AccountPoolRequestContext requestFor(String model) {
        return new AccountPoolRequestContext("request-" + model, model, model, VENDOR);
    }

    /** The host's pool over these accounts, with the real hub behind it: what it selects is what the host would select. */
    private AccountPoolService poolOf(String... accountIds) {
        ProxyAccountRepository repository = mock(ProxyAccountRepository.class);
        List<ProxyAccountEntity> entities = new ArrayList<>();
        long id = 1;
        for (String accountId : accountIds) {
            ProxyAccountEntity entity = leftOverAccount(accountId);
            entity.setId(id++);
            entities.add(entity);
        }
        when(repository.findAllByEnabledTrue()).thenReturn(Flux.fromIterable(entities));
        AccountPoolService pool = new AccountPoolService(repository, null, new ProxyProperties());
        ReflectionTestUtils.setField(pool, "pluginUpstreams", rig.hub);
        pool.refreshCache().block();
        return pool;
    }

    /** The host's model catalog as the fake administration API holds it: what the plugin registered and the administrator did since. */
    private final class AdminCatalog implements ModelCatalogProvider {
        private final List<ModelDtos.ModelSpec> others = new CopyOnWriteArrayList<>();

        void listOfAnotherProvider(String id, String provider) {
            others.add(new ModelDtos.ModelSpec(id, id, provider, "Other", "model", id, List.of("TEXT"), 128000, 8192, id));
        }

        @Override
        public List<ModelDtos.ModelSpec> models() {
            List<ModelDtos.ModelSpec> enabled = new ArrayList<>();
            for (ObjectNode model : rig.admin.modelsOf(VENDOR)) {
                if (model.path("enabled").asBoolean(true)) {
                    String id = model.path("id").asString("");
                    enabled.add(new ModelDtos.ModelSpec(id, id, VENDOR, "Other", "model", id, List.of("TEXT"), 128000, 8192, id));
                }
            }
            enabled.addAll(others);
            return enabled;
        }

        @Override
        public List<ModelDtos.ManagedModelResponse> managedModels() {
            List<ModelDtos.ManagedModelResponse> all = new ArrayList<>();
            for (ObjectNode model : rig.admin.modelsOf(VENDOR)) {
                String id = model.path("id").asString("");
                all.add(new ModelDtos.ManagedModelResponse(id, id, null, VENDOR, "Other", id, "OPENAI_CHAT_COMPLETIONS",
                    "/v1/chat/completions", 128000, "model", model.path("enabled").asBoolean(true), false, null, null));
            }
            return all;
        }

        @Override
        public Optional<String> targetFor(String modelId) {
            return Optional.empty();
        }
    }

    // ================================================================== helpers

    private JsonNode post(String accountId, ObjectNode request, String placeholder) {
        return rig.hostClient.post().uri(WorkBuddyRig.chatUrl(accountId))
            .headers(headers -> {
                headers.setBearerAuth(placeholder);
                headers.add("X-Evil", "leak-me");
            }).bodyValue(request).retrieve().bodyToMono(JsonNode.class).block(Duration.ofSeconds(30));
    }

    /** What the plugin sends the service for a chat: the account's own token, its client's headers and no others. */
    private void assertAsAWorkBuddyClientAsks(FakeTencent.Call call, FakeTencent.Identity who, String placeholder) {
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/v2/chat/completions");
        assertThat(call.header("authorization")).as("the account's real token, not the host's placeholder").isEqualTo("Bearer " + who.accessToken());
        assertThat(call.header("x-conversation-id")).matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
        assertThat(call.header("x-conversation-request-id")).matches("[0-9a-f]{32}");
        assertThat(call.header("x-conversation-message-id")).matches("[0-9a-f]{32}");
        assertThat(call.header("x-request-id")).isEqualTo(call.header("x-conversation-message-id"));
        assertThat(call.header("x-private-data")).as("other people's prompts are not for model improvement").isEqualTo("true");
        assertThat(call.header("user-agent")).as("an honest user agent of the upstream's own client family").startsWith("WorkBuddy/");
        assertThat(call.header("x-product")).isEqualTo("SaaS");
        assertThat(call.header("x-user-id")).isEqualTo(who.uid);
        assertThat(call.header("content-type")).startsWith("application/json");
        assertThat(call.headers().keySet()).noneMatch(name -> name.startsWith("x-stainless") || name.startsWith("x-ide-") || name.startsWith("x-agent-"))
            .doesNotContain("b3", "traceparent", "baggage", "acp-connection-id", "x-requested-with", "x-codebuddy-request", "x-device-token");
        assertThat(call.header("x-evil")).as("no header of the incoming request is passed on").isNull();
        assertThat(call.mentions(placeholder)).as("the host's placeholder is nowhere in what the service got").isFalse();
    }

    /**
     * What a refusal that proves nothing is answered with, and what the host makes of it: a 401 that says {@code retry later} and
     * none of the words of a credential gone for good; the credential's scope, ten minutes of rest for the account, no other account
     * for this request and no suspension.
     */
    private static void assertTransientRejection(Throwable failure, ProxyAccountEntity account) {
        assertThat(failure).as(String.valueOf(failure)).isInstanceOf(UpstreamException.class);
        assertThat(((UpstreamException) failure).getStatusCode()).isEqualTo(401);
        String message = failure.getMessage();
        assertThat(message).contains("credential rejected, retry later");
        PERMANENT_WORDS.forEach(word -> assertThat(message.toLowerCase()).as(message).doesNotContain(word));
        Verdict verdict = WorkBuddyClassifierProbe.classify(failure, account);
        assertThat(verdict.scope()).isEqualTo(CREDENTIAL);
        assertThat(verdict.permanentCredential()).as("never a dead credential").isFalse();
        assertThat(verdict.crossAccount()).as("the request stays: the account rests ten minutes").isFalse();
        assertThat(verdict.cooldown()).isEqualTo(Duration.ofMinutes(10));
    }

    /** The service refuses the chat of the account with the explicit notice of a restriction: the request stops and the account is out. */
    private void restrictedBy(ProxyAccountEntity account, String wording) {
        rig.tencent.chat = FakeTencent.failing(403, "{\"code\":11140,\"msg\":\"" + RAW + " " + wording + "\"}");
        Throwable stopped = chatFailure(account, "workbuddy-glm-5.2");
        assertThat(stopped).as(wording).isNotInstanceOf(UpstreamException.class);
        EgressException egress = EgressException.find(stopped);
        assertThat(egress).as(wording + ": " + stopped).isNotNull();
        assertThat(egress.requestMayHaveBeenSent()).as("the request was sent, and is not sent again").isTrue();
        String words = allMessages(stopped).toLowerCase();
        PERMANENT_WORDS.forEach(word -> assertThat(words).as(wording).doesNotContain(word));
        assertThat(words).doesNotContain(RAW.toLowerCase());
        assertThat(serving("workbuddy-glm-5.2", account)).as(wording + ": the account is out of the selection").isEmpty();
    }

    /** The account serves again and the panel says it is well (a lift happens a moment after the command that causes it answers). */
    private void assertLifted(ProxyAccountEntity account, String accountId) {
        WorkBuddyRig.await(Duration.ofSeconds(10), "the restriction of " + accountId + " to be lifted",
            () -> serving("workbuddy-glm-5.2", account).contains(accountId));
        assertThat(rig.accountOnPanel(accountId).path("status").asString("")).isEqualTo("ok");
    }

    /** Lets the sync that a login or an import starts end, so that nothing goes on behind the back of the test. */
    private void settleSync() {
        JsonNode settled = rig.panel("models.sync", "{\"force\":false}");
        assertThat(settled.path("ok").asBoolean()).as(settled.toString()).isTrue();
    }

    /** A credential of the identity that is not the one the plugin holds: the service issues new tokens, and these are pasted. */
    private String differentCredential(FakeTencent.Identity who) {
        who.rotate();
        return pastedText(who, who.accessToken(), who.refreshToken(), Duration.ofDays(90));
    }

    private static String pastedText(FakeTencent.Identity who, String accessToken, String refreshToken, Duration lifetime) {
        return "{\"auth\":{\"accessToken\":\"" + accessToken + "\""
            + (refreshToken == null || refreshToken.isBlank() ? "" : ",\"refreshToken\":\"" + refreshToken + "\"")
            + (lifetime == null ? "" : ",\"expiresAt\":" + Instant.now().plus(lifetime).getEpochSecond())
            + ",\"domain\":\"www.codebuddy.cn\",\"realm\":\"cn\"},\"account\":{\"uid\":\"" + who.uid + "\",\"nickname\":\""
            + who.nickname + "\",\"enterpriseId\":\"\"}}";
    }

    /** How many times the refresh endpoint was asked with the refresh token the identity holds now. */
    private long refreshesWith(FakeTencent.Identity who) {
        return rig.tencent.callsTo(FakeTencent.REFRESH_PATH).stream().filter(call -> who.refreshToken().equals(call.header("x-refresh-token"))).count();
    }

    private static String[] structuredAnswer() {
        return new String[] {
            FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null),
            FakeTencent.delta("{\"reasoning_content\":\"Let me think. \"}", null),
            FakeTencent.delta("{\"reasoning_content\":\"The user wants a story.\"}", null),
            FakeTencent.delta("{\"content\":\"Hello \"}", null),
            FakeTencent.delta("{\"content\":\"from " + OUTPUT + ".\"}", null),
            FakeTencent.delta(toolDelta(0, "call_abc", "get_weather", ""), null),
            FakeTencent.delta(toolDelta(0, null, "get_weather", "{\"city\":"), null),
            FakeTencent.delta(toolDelta(0, null, "get_weather", "\"Paris\"}"), null),
            FakeTencent.delta("{}", "tool_calls"),
            "{\"id\":\"cmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"glm-5.2\",\"choices\":[],"
                + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30,\"total_tokens\":150,\"credit\":0.25,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":64},\"completion_tokens_details\":{\"reasoning_tokens\":9}}}"
        };
    }

    private static String toolDelta(int index, String id, String name, String arguments) {
        return "{\"tool_calls\":[{\"index\":" + index + (id == null ? "" : ",\"id\":" + FakeTencent.quote(id) + ",\"type\":\"function\"")
            + ",\"function\":{\"name\":" + FakeTencent.quote(name) + ",\"arguments\":" + FakeTencent.quote(arguments) + "}}]}";
    }

    /** The markup DeepSeek-family models write a tool call in when the upstream does not turn it into one. */
    private static String[] dsmlAnswer() {
        String pipe = "｜｜";
        String open = "<" + pipe + "DSML" + pipe;
        String close = "</" + pipe + "DSML" + pipe;
        String block = open + " calls>\n" + open + " invoke name=\"exec_command\">\n" + open + " parameter name=\"cmd\" string=\"true\">ls -la"
            + close + " parameter>\n" + close + " invoke>\n" + close + " calls>";
        return new String[] {
            FakeTencent.delta("{\"role\":\"assistant\",\"content\":\"\"}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote("Running it.\n") + "}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote(block.substring(0, 12)) + "}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote(block.substring(12, 70)) + "}", null),
            FakeTencent.delta("{\"content\":" + FakeTencent.quote(block.substring(70)) + "}", null),
            FakeTencent.delta("{}", "stop"),
            FakeTencent.usage(10, 3)
        };
    }

    private FakeTencent.Identity identityWithCaseModels(String uid, String nickname) {
        List<String> menu = new ArrayList<>(List.of("glm-5.2", "hy3"));
        IntStream.rangeClosed(1, 20).forEach(index -> menu.add(String.format("m%02d", index)));
        return rig.tencent.identity(uid, nickname, menu.toArray(String[]::new));
    }

    /** Somebody who already has tokens pastes them into the panel: an account whose tokens the plugin has never refreshed. */
    private String importAccount(FakeTencent.Identity who) {
        return importAccount(who, Duration.ofDays(30));
    }

    /** As above, with an access token that has this long to live. */
    private String importAccount(FakeTencent.Identity who, Duration lifetime) {
        who.rotate();
        return importTokens(who, who.accessToken(), who.refreshToken(), lifetime);
    }

    /**
     * Pastes the tokens given into the panel for the identity given. A blank refresh token and a null lifetime are left out of the
     * pasted file, as they are in the files of keys and of sessions that cannot be renewed.
     */
    private String importTokens(FakeTencent.Identity who, String accessToken, String refreshToken, Duration lifetime) {
        String text = pastedText(who, accessToken, refreshToken, lifetime);
        Instant before = Instant.now();
        JsonNode reply = rig.panel("account.import", rig.mapper.createObjectNode().put("text", text).toString());
        assertThat(reply.path("ok").asBoolean()).as(reply.toString()).isTrue();
        assertThat(reply.path("imported")).hasSize(1);
        String accountId = reply.path("imported").get(0).path("accountId").asString("");
        rig.awaitSynced(accountId, before);
        return accountId;
    }

    /** An account of an earlier run of the plugin, left in its data directory: the plugin picks it up when it starts. */
    private String writeCredentials(FakeTencent.Identity who, Duration lifetime) throws IOException {
        who.rotate();
        String accountId = "wb-" + who.uid;
        Path accounts = rig.dataDir.resolve("accounts");
        Files.createDirectories(accounts);
        String json = "{\"accountId\":\"" + accountId + "\",\"site\":\"cn\",\"auth\":{\"accessToken\":\"" + who.accessToken()
            + "\",\"refreshToken\":\"" + who.refreshToken() + "\",\"expiresAt\":" + Instant.now().plus(lifetime).getEpochSecond()
            + ",\"domain\":\"www.codebuddy.cn\",\"realm\":\"cn\"},\"account\":{\"uid\":\"" + who.uid + "\",\"nickname\":\""
            + who.nickname + "\",\"enterpriseId\":\"\"},\"createdAtMs\":" + System.currentTimeMillis()
            + ",\"lastRefreshAtMs\":0,\"hostRegistered\":false}";
        Path file = accounts.resolve(accountId + ".json");
        Files.writeString(file, json);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        }
        return accountId;
    }

    /** The host's record of such an account, which the host would have made at the time: no need of the fake host. */
    private static ProxyAccountEntity leftOverAccount(String accountId) {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(VENDOR);
        account.setAuthMethod("api-key");
        account.setBaseUrl("plugin://workbuddy/" + accountId + "/v1");
        account.setAccessToken("a-placeholder-that-is-not-the-token");
        account.setEnabled(true);
        return account;
    }

    /** The chat of the host's upstream client, which is expected to fail: how. */
    private Throwable chatFailure(ProxyAccountEntity account, String model) {
        return chatFailure(account, rig.chatRequest(model, PROMPT), model);
    }

    private Throwable chatFailure(ProxyAccountEntity account, ObjectNode request, String model) {
        try {
            rig.openAi.complete(account, request, model).block(Duration.ofSeconds(60));
        } catch (Throwable failure) {
            return failure;
        }
        throw new AssertionError("The chat of " + model + " was expected to fail");
    }

    private static Throwable failureOfFuture(CompletableFuture<?> future) throws Exception {
        try {
            future.get(15, TimeUnit.SECONDS);
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
        throw new AssertionError("The request was expected to fail");
    }

    /** The accounts of those given that the hub says serve the model. */
    private List<String> serving(String model, ProxyAccountEntity... accounts) {
        var predicate = rig.hub.servingAccounts(VENDOR, model);
        List<String> out = new ArrayList<>();
        for (ProxyAccountEntity account : accounts) {
            if (predicate.test(account)) {
                out.add(account.getAccountId());
            }
        }
        return out;
    }

    private static String allMessages(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = failure; current != null && text.length() < 20_000; current = current.getCause() == current ? null : current.getCause()) {
            text.append(current.getClass().getSimpleName()).append(": ").append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    private static void assertNone(String where, String text, Collection<String> secrets) {
        for (String secret : secrets) {
            assertThat(text).as(where + " must not contain " + (secret.length() > 12 ? secret.substring(0, 12) + "..." : secret))
                .doesNotContain(secret);
        }
    }

    private static void awaitNoThreadNamed(String prefix) {
        WorkBuddyRig.await(Duration.ofSeconds(10), "the threads named " + prefix + " to end", () -> Thread.getAllStackTraces().keySet().stream()
            .noneMatch(thread -> thread.isAlive() && thread.getName().startsWith(prefix)));
    }
}
