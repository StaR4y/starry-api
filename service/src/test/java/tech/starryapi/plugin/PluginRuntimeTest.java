package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static tech.starryapi.plugin.PluginTestSupport.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.codec.multipart.FilePart;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.common.ApiException;
import tools.jackson.databind.ObjectMapper;

@Timeout(20)
class PluginRuntimeTest {
    @TempDir Path directory;
    PluginStore store;
    PluginRuntime runtime;
    PluginLogs logs;
    PluginAudit audit;
    /** The rows of the audit, as they were appended. */
    List<PluginAuditEntry> rows;
    Map<String, PluginStore.Installed> installed;
    AtomicBoolean enabled;

    @BeforeEach void setup() {
        System.clearProperty("starry.plugin.fixture.loaded");
        System.clearProperty("starry.plugin.fixture.closed");
        System.clearProperty("starry.plugin.fixture.taskDisposed");
        store = mock(PluginStore.class); logs = new PluginLogs();
        installed = new ConcurrentHashMap<>(); enabled = new AtomicBoolean(true);
        when(store.security()).thenAnswer(i -> Mono.fromSupplier(() -> new PluginStore.SecurityState(
            enabled.get(), null, null, null, null, null, null, null, false, 0, null)));
        when(store.installed()).thenAnswer(i -> Flux.defer(() -> Flux.fromIterable(new java.util.TreeMap<>(installed).values())));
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
        when(store.remove(anyString())).thenAnswer(i -> Mono.fromRunnable(() -> installed.remove(i.getArgument(0))));
        rows = collectRows(store);
        audit = audit(store, logs);
        runtime = new PluginRuntime(store, logs, audit, routes(), mock(ApplicationContext.class), new ObjectMapper(),
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false);
    }

    @AfterEach void cleanup() {
        var release = (CountDownLatch) System.getProperties().get("starry.plugin.fixture.release");
        if (release != null) release.countDown();
        runtime.shutdown();
        System.clearProperty("starry.plugin.fixture.loaded");
        System.clearProperty("starry.plugin.fixture.closed");
        System.clearProperty("starry.plugin.fixture.taskDisposed");
        for (var name : new String[] {"entered", "release", "exited", "recovered", "constructorThrows", "sent"}) {
            System.getProperties().remove("starry.plugin.fixture." + name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stop", "reload", "remove", "disable"})
    void lifecycleCleansManagedResourcesAndCancelsTasks(String action) throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"managed\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        if (action.equals("disable")) {
            enabled.set(false);
            runtime.stopAll().block();
        } else runtime.action("fixture-plugin", action, call()).block();
        assertThat(System.getProperty("starry.plugin.fixture.closed")).isEqualTo("1");
        assertThat(System.getProperty("starry.plugin.fixture.taskDisposed")).isEqualTo("true");
        assertThat(runtime.restartRequired()).isFalse();
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"fail", "stopFail"})
    void callbackFailuresStillCleanManagedResources(String failure) throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"managed\":true,\"" + failure + "\":true}").block();
        if (failure.equals("fail")) {
            assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).isInstanceOf(ApiException.class);
        } else {
            runtime.action("fixture-plugin", "start", call()).block();
            assertThatThrownBy(() -> runtime.action("fixture-plugin", "stop", call()).block()).isInstanceOf(ApiException.class);
        }
        assertThat(System.getProperty("starry.plugin.fixture.closed")).isEqualTo("1");
        assertThat(System.getProperty("starry.plugin.fixture.taskDisposed")).isEqualTo("true");
        assertThat(runtime.list().block().getFirst().autoStart()).isFalse();
    }

    @Test void installDoesNotExecuteAndLifecycleConfigDebugReloadRemoveWork() throws Exception {
        runtime.install(upload(), call()).block();
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).isNull();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPED");
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).isEqualTo("true");
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
        runtime.configure("fixture-plugin", "{\"value\":7}").block();
        assertThat(runtime.debug("fixture-plugin", new PluginDtos.Debug("health", "{}")).block().json()).isEqualTo("{}");
        runtime.action("fixture-plugin", "reload", call()).block();
        assertThat(runtime.debug("fixture-plugin", new PluginDtos.Debug("health", "{}")).block().json()).contains("7");
        runtime.action("fixture-plugin", "stop", call()).block();
        assertThat(runtime.list().block().getFirst().autoStart()).isFalse();
        runtime.action("fixture-plugin", "remove", call()).block();
        assertThat(runtime.list().block()).isEmpty();
        assertThat(runtime.restartRequired()).isFalse();
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void reloadAndReplacementUseFreshClassLoadersWithoutRestart() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        String first = generation();
        runtime.configure("fixture-plugin", "{\"value\":9}").block();
        runtime.action("fixture-plugin", "reload", call()).block();
        String second = generation();
        assertThat(second).isNotEqualTo(first);
        runtime.install(upload("fixture-plugin", "2.0.0"), call()).block();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPED");
        assertThat(runtime.list().block().getFirst().version()).isEqualTo("2.0.0");
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(generation()).isNotIn(first, second);
        assertThat(runtime.configuration("fixture-plugin").block()).contains("9");
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void cleanPartialStartFailureCanBeReconfiguredAndStartedWithoutRestart() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"managed\":true,\"fail\":true}").block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.restartRequired()).isFalse();
        runtime.configure("fixture-plugin", "{}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void failedStopBlocksStartReloadDebugAndReplacementEvenAfterCleanupRetry() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"stopFail\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(runtime.widgets()).extracting(PluginDtos.Widget::pluginId).containsExactly("fixture-plugin");
        assertThat(runtime.settingPages()).extracting(PluginDtos.SettingPage::title).containsExactly("Fixture settings");
        assertThat(runtime.widgetAsset("fixture-plugin", "fixture.png")).isNotNull();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "stop", call()).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).containsExactly("STOP_FAILED");
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("RESTART_REQUIRED");
        assertThat(runtime.widgetAsset("fixture-plugin", "fixture.png")).isNull();
        assertThat(runtime.widgets()).isEmpty();
        assertThat(runtime.settingPages()).isEmpty();
        for (String action : new String[] {"start", "reload"}) {
            assertThatThrownBy(() -> runtime.action("fixture-plugin", action, call()).block())
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RESTART_REQUIRED");
        }
        assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("health", "{}")).block())
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RESTART_REQUIRED");
        assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "generation", "{}").block())
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RESTART_REQUIRED");
        assertThatThrownBy(() -> runtime.install(upload(), call()).block()).isInstanceOf(ApiException.class);
        System.setProperty("starry.plugin.fixture.recovered", "true");
        runtime.action("fixture-plugin", "stop", call()).block();
        assertThat(runtime.restartRequired()).isTrue();
        assertThat(runtime.list().block().getFirst().autoStart()).isFalse();
    }

    @Test void failedResourceCloseRecordsReasonAndPreventsReload() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"closeFail\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "reload", call()).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).contains("RESOURCE_CLOSE_FAILED");
        assertThat(runtime.list().block().getFirst().autoStart()).isFalse();
    }

    @Test void cancelledFutureDoesNotHideStillRunningTask() throws Exception {
        fastRuntime();
        var entered = gate("entered"); var release = gate("release"); var exited = gate("exited");
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"stubbornTask\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            assertThatThrownBy(() -> runtime.action("fixture-plugin", "stop", call()).block()).isInstanceOf(ApiException.class);
            assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).contains("TASKS_STILL_RUNNING");
        } finally { release.countDown(); assertThat(exited.await(3, TimeUnit.SECONDS)).isTrue(); }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void timeoutOrCancellationCannotPublishLateStartAndQueuedTimeoutDoesNotRun(boolean cancel) throws Exception {
        fastRuntime();
        var entered = gate("entered"); var release = gate("release");
        runtime.install(upload(), call()).block();
        runtime.install(upload("other-plugin", "1.0.0"), call()).block();
        runtime.configure("fixture-plugin", "{\"blockStart\":true}").block();
        var started = runtime.action("fixture-plugin", "start", call()).toFuture();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            if (cancel) started.cancel(true);
            else assertThatThrownBy(() -> started.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
            assertThatThrownBy(() -> runtime.action("other-plugin", "start", call()).block()).isInstanceOf(ApiException.class)
                .extracting("code").isEqualTo("PLUGIN_BUSY");
            assertThat(runtime.restartReasons()).allMatch(reason -> reason.pluginId().equals("fixture-plugin"))
                .extracting(PluginDtos.RestartReason::code).contains(cancel ? "OPERATION_CANCELLED" : "OPERATION_TIMEOUT");
            assertThat(installed.get("fixture-plugin").autoStart()).isFalse();
        } finally { release.countDown(); }
        // A queued host operation is a barrier for the interrupted callback and its teardown.
        runtime.configure("fixture-plugin", "{}").block();
        assertThat(runtime.list().block()).allMatch(plugin -> !plugin.autoStart() && !plugin.state().equals("STARTED"));
        verify(store, never()).autoStart("fixture-plugin", true);
        assertThat(runtime.list().block()).filteredOn(p -> p.id().equals("other-plugin"))
            .extracting(PluginDtos.PluginInfo::state).containsExactly("STOPPED");
        assertThat(logs.list("other-plugin", 0)).filteredOn(entry -> entry.event().equals("OPERATION_TIMEOUT")).singleElement()
            .satisfies(entry -> assertThat(entry.fields()).containsEntry("operation", "START").containsEntry("started", "false"));
    }

    /** Two slow commands at once: each is within its time, and the second one has waited for the first. */
    @Test void theTimeOfAnOperationCountsFromItsTurn() throws Exception {
        fastRuntime();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        long start = System.nanoTime();
        var calls = List.of(runtime.moduleCall("fixture-plugin", "sleep", "700").toFuture(),
            runtime.moduleCall("fixture-plugin", "sleep", "700").toFuture());
        for (var call : calls) assertThat(call.get(5, TimeUnit.SECONDS).json()).isEqualTo("{}");
        assertThat((System.nanoTime() - start) / 1_000_000).as("longer than one operation may take").isGreaterThan(1_000);
        assertThat(runtime.restartReasons()).isEmpty();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
    }

    /** What a cut off operation still throws has nobody to go to. Reactor would write it to the server log, message and all. */
    @Test void whatAPluginThrowsAfterItsOperationWasCutOffIsNotWrittenDownByReactor() throws Exception {
        var dropped = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        reactor.core.publisher.Hooks.onErrorDropped(dropped::add);
        try {
            fastRuntime();
            runtime.install(upload(), call()).block();
            runtime.action("fixture-plugin", "start", call()).block();
            assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("sleep", "60000")).block())
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_OPERATION_TIMEOUT");
            // The next operation runs after the interrupted one has ended.
            runtime.configure("fixture-plugin", "{}").block();
            assertThat(logs.list("fixture-plugin", 0)).as("it is in the log of the plugins, without its message")
                .anyMatch(entry -> entry.event().equals("DEBUG_FAILED") && entry.error().type().endsWith("IllegalStateException"))
                .noneMatch(entry -> entry.toString().contains("private-"));
            assertThat(dropped).isEmpty();
        } finally {
            reactor.core.publisher.Hooks.resetOnErrorDropped();
        }
    }

    private String generation() {
        return runtime.debug("fixture-plugin", new PluginDtos.Debug("generation", "{}")).block().json();
    }

    private CountDownLatch gate(String name) {
        var gate = new CountDownLatch(1);
        System.getProperties().put("starry.plugin.fixture." + name, gate);
        return gate;
    }

    private void fastRuntime() {
        runtime.shutdown();
        runtime = new PluginRuntime(store, logs, audit, routes(), mock(ApplicationContext.class), new ObjectMapper(),
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false,
            Duration.ofSeconds(1), Duration.ofMillis(100));
    }

    @Test void disabledModeRejectsInstallationAndExecution() throws Exception {
        enabled.set(false);
        assertThatThrownBy(() -> runtime.install(upload(), call()).block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).isInstanceOf(ApiException.class);
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).isNull();
    }

    @Test void changedArtifactIsRejectedBeforeLoadingClass() throws Exception {
        runtime.install(upload(), call()).block();
        var p = installed.get("fixture-plugin");
        Files.writeString(directory.resolve("packages").resolve(p.id() + "-" + p.sha256() + ".jar"), "changed");
        assertThatThrownBy(() -> runtime.action(p.id(), "start", call()).block()).isInstanceOf(ApiException.class);
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).isNull();
    }

    @Test void aPluginThatFailsToStartIsNotStartedAgainAndTheListAndTheLogSayWhy() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"fail\":true}").block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("FAILED");
        assertThat(runtime.list().block().getFirst().autoStart()).isFalse();
        assertThat(runtime.list().block().getFirst().error()).as("the plugin's exception, not the host's around it").isEqualTo("AssertionError");
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("START_FAILED")).singleElement()
            .satisfies(entry -> {
                assertThat(entry.source()).isEqualTo("HOST");
                assertThat(entry.level()).isEqualTo("ERROR");
                assertThat(entry.error().type()).isEqualTo("java.lang.AssertionError");
                assertThat(entry.error().frames().getFirst()).contains("example.plugin.FixturePlugin.start");
                assertThat(entry.toString()).as("what it says is the plugin's to know").doesNotContain("test failure");
            });
    }

    @Test void whatPf4jSwallowsWhenAPluginStartsIsTheReasonThatIsShown() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"startThrows\":true}").block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getCode()).isEqualTo("PLUGIN_OPERATION_FAILED");
                assertThat(refusal.getMessage()).contains("IllegalArgumentException").doesNotContain("private-start-value");
            });
        assertThat(runtime.list().block().getFirst().error()).isEqualTo("IllegalArgumentException");
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("START_FAILED")).singleElement()
            .satisfies(entry -> assertThat(entry.error().frames().getFirst()).contains("example.plugin.FixturePlugin.start"));
        assertThat(logs.list("", 0).toString()).doesNotContain("private-start-value");
    }

    @Test void whatThePluginsConstructorThrowsIsTheReasonThatIsShown() throws Exception {
        runtime.install(upload(), call()).block();
        System.setProperty("starry.plugin.fixture.constructorThrows", "true");
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getCode()).isEqualTo("PLUGIN_OPERATION_FAILED");
                assertThat(refusal.getMessage()).contains("IllegalArgumentException").doesNotContain("private-constructor-value");
            });
        assertThat(runtime.list().block().getFirst().error()).isEqualTo("IllegalArgumentException");
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("START_FAILED")).singleElement()
            .satisfies(entry -> {
                assertThat(entry.error().type()).isEqualTo("java.lang.IllegalArgumentException");
                assertThat(entry.error().frames().getFirst()).contains("example.plugin.FixturePlugin.<init>");
            });
        assertThat(logs.list("", 0).toString()).doesNotContain("private-constructor-value");
        assertThat(runtime.restartReasons()).as("what the constructor had opened is not known to be closed")
            .extracting(PluginDtos.RestartReason::code).containsExactly("INITIALIZATION_FAILED");
    }

    @Test void aClassThatIsNoPluginIsRefusedByNameAndNotCreated() throws Exception {
        runtime.install(upload("fixture-plugin", "1.0.0", "{}", Map.of("Plugin-Class", "example.plugin.NotAPlugin")), call()).block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getCode()).isEqualTo("INVALID_PLUGIN");
                assertThat(refusal.getMessage()).contains("StarryPlugin");
            });
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).isNull();
        assertThat(runtime.restartReasons()).as("none of its code has run").isEmpty();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("FAILED");
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(runtime.list().block().getFirst().state()).as("corrected and started, without a restart").isEqualTo("STARTED");
    }

    // ---- what comes out of a plugin is the plugin's ----

    /** Reactor takes this error for the end of the process and tells nobody: the caller used to wait until the time was up. */
    @Test void anErrorThatWouldEndAThreadIsAnAnswerLikeAnyOther() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"managed\":true,\"overflow\":true}").block();
        long start = System.nanoTime();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getCode()).isEqualTo("PLUGIN_OPERATION_FAILED");
                assertThat(refusal.getMessage()).contains("StackOverflowError");
            });
        assertThat(runtime.list().block().getFirst().state()).as("and it does not stay as starting").isEqualTo("FAILED");
        assertThat(System.getProperty("starry.plugin.fixture.closed")).as("cleaned up").isNull();
        assertThat(runtime.restartReasons()).isEmpty();

        runtime.configure("fixture-plugin", "{}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("overflow", "{}")).block())
            .isInstanceOf(ApiException.class).hasMessageContaining("StackOverflowError");
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(15));
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.error() != null).extracting(PluginDtos.Log::event)
            .containsExactly("START_FAILED", "DEBUG_FAILED");
    }

    /** A plugin has the host's own exceptions on its class path. What it says with one is not what the host says. */
    @Test void aPluginCanNotSpeakAsTheHost() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("pretend", "{}")).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> {
                assertThat(refusal.getStatus().value()).as("the console signs out at a 401").isEqualTo(400);
                assertThat(refusal.getCode()).isEqualTo("PLUGIN_OPERATION_FAILED");
                assertThat(refusal.getMessage()).contains("ApiException").doesNotContain("private-pretence");
                assertThat(PluginApiCall.Result.of(refusal).outcome()).isEqualTo(PluginAuditEntry.Outcome.FAILED);
                assertThat(PluginApiCall.Result.of(refusal).exception()).isEqualTo("ApiException");
            });
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("DEBUG_FAILED")).singleElement().satisfies(entry -> {
            assertThat(entry.message()).isEmpty();
            assertThat(entry.error().type()).isEqualTo("tech.starryapi.common.ApiException");
            assertThat(entry.error().frames().getFirst()).contains("example.plugin.FixturePlugin.debug");
        });
        assertThat(logs.list("", 0).toString()).doesNotContain("private-pretence");
    }

    @Test void aPluginThatRequiresAnotherPluginSystemIsToldSo() throws Exception {
        runtime.install(upload("fixture-plugin", "1.0.0", "{}", Map.of("Plugin-Requires", "2.0.0")), call()).block();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block())
            .isInstanceOfSatisfying(ApiException.class, refusal -> assertThat(refusal.getMessage()).contains("Plugin-Requires", "1.0.0"));
        assertThat(System.getProperty("starry.plugin.fixture.loaded")).as("its code has not run").isNull();
        assertThat(runtime.restartReasons()).isEmpty();
    }

    /** PF4J logs what a plugin throws with its message, which is never logged here. */
    @Test void thePluginLibraryWritesNothingToTheServerLog() throws Exception {
        var settings = new org.springframework.boot.env.YamlPropertySourceLoader()
            .load("application", new org.springframework.core.io.ClassPathResource("application.yml")).getFirst();
        assertThat(settings.getProperty("logging.level.org.pf4j")).isEqualTo("OFF");
    }

    @Test void aRefusalOfTheHostIsShownWithItsOwnReason() throws Exception {
        runtime.install(upload(), call()).block();
        var p = installed.get("fixture-plugin");
        Files.writeString(directory.resolve("packages").resolve(p.id() + "-" + p.sha256() + ".jar"), "changed");
        assertThatThrownBy(() -> runtime.action(p.id(), "start", call()).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.list().block().getFirst().error()).contains("SHA-256");
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("START_FAILED")).singleElement()
            .satisfies(entry -> {
                assertThat(entry.message()).contains("SHA-256");
                assertThat(entry.fields()).containsEntry("code", "INVALID_PLUGIN");
                assertThat(entry.error()).as("the frames would be the host's").isNull();
            });
    }

    /** What the runtime does is in the log; the audit is for calls of the API, and the runtime is told of those and writes none. */
    @Test void theLifecycleIsLoggedAndTheRuntimeWritesNothingToTheAudit() throws Exception {
        var installation = call(PluginAuditEntry.Action.INSTALL, "");
        runtime.install(upload(), installation).block();
        var start = call(PluginAuditEntry.Action.START, "fixture-plugin");
        runtime.action("fixture-plugin", "start", start).block();
        runtime.configure("fixture-plugin", "{\"value\":\"private-value\"}").block();
        runtime.action("fixture-plugin", "stop", call()).block();
        runtime.action("fixture-plugin", "remove", call()).block();

        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.source().equals("HOST")).extracting(PluginDtos.Log::event)
            .containsExactly("INSTALLED", "STARTED", "CONFIGURED", "STOPPED", "REMOVED");
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("STARTED")).singleElement()
            .satisfies(entry -> assertThat(entry.fields()).containsEntry("version", "1.0.0").containsEntry("trigger", "api"));
        assertThat(logs.list("", 0).toString()).doesNotContain("private-value");
        assertThat(rows).isEmpty();
        assertThat(installation.succeeded().pluginId()).as("an upload names its plugin once it is known").isEqualTo("fixture-plugin");
        assertThat(installation.succeeded().detail()).contains("file=fixture.jar", "version=1.0.0", "sha256=");
        assertThat(start.succeeded().detail()).contains("version=1.0.0", "sha256=");
    }

    @Test void theListSaysWhatARunningPluginProvidesAndSinceWhen() throws Exception {
        runtime.install(upload(), call()).block();
        var stopped = runtime.list().block().getFirst();
        assertThat(stopped.startedAt()).isNull();
        assertThat(stopped.provides()).isEmpty();
        runtime.action("fixture-plugin", "start", call()).block();
        var running = runtime.list().block().getFirst();
        assertThat(running.startedAt()).isBetween(Instant.now().minusSeconds(20), Instant.now());
        assertThat(running.provides()).containsExactly("SETTINGS_PAGE", "PANEL_COMMANDS", "ASSISTANT", "WIDGET");
        runtime.action("fixture-plugin", "stop", call()).block();
        assertThat(runtime.list().block().getFirst().provides()).isEmpty();
    }

    @Test void onlyFilesOfThePluginsOwnJarAreServed() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(runtime.widgetAsset("fixture-plugin", "fixture.png")).isNotNull();
        // On the class path of these tests and not in the plugin: the plugin's class loader would find it.
        assertThat(getClass().getResource("/web/host-only.txt")).isNotNull();
        assertThat(runtime.widgetAsset("fixture-plugin", "host-only.txt")).isNull();
    }

    @Test void aSettingsFileThatCannotBeReadIsReportedWithThePlaceAndThePluginRuns() throws Exception {
        runtime.install(upload("fixture-plugin", "1.0.0", "{\"title\": oops}"), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
        assertThat(runtime.settingPages()).isEmpty();
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("SETTINGS_INVALID")).singleElement()
            .satisfies(entry -> {
                assertThat(entry.level()).isEqualTo("WARN");
                assertThat(entry.fields()).containsEntry("file", "web/settings.json").containsEntry("line", "1").containsKey("column");
            });
    }

    @Test void disableStopsPluginEvenWhenItsStopCallbackLogs() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        enabled.set(false);
        runtime.stopAll().block();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPED");
        assertThat(logs.list("fixture-plugin", 0)).anyMatch(e -> e.message().contains("fixture stop"));
    }

    // ---- the plugins stop with developer mode, and with the service ----

    /** A runtime whose plugins can send requests to servers outside; what they send is answered with 204. */
    private List<String> runtimeWithEgress(Duration operationTimeout, Duration cleanupGrace) {
        var sent = new java.util.concurrent.CopyOnWriteArrayList<String>();
        tech.starryapi.proxy.PluginEgress egress = request -> Flux.defer(() -> {
            sent.add(request.method() + " " + request.url());
            return Flux.just(new tech.starryapi.proxy.PluginWireEvent.Head(204, Map.of()));
        });
        var host = mock(ApplicationContext.class);
        when(host.getBean(tech.starryapi.proxy.PluginEgress.class)).thenReturn(egress);
        runtime.shutdown();
        runtime = new PluginRuntime(store, logs, audit, routes(), host, new ObjectMapper(),
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false, operationTimeout, cleanupGrace);
        return sent;
    }

    /** A plugin that has just been given a new token has to bring it home: that takes a request after the SDK is gone. */
    @ParameterizedTest
    @ValueSource(strings = {"stop", "disable", "shutdown"})
    void aStopCallbackCanStillFinishWhatItSends(String how) throws Exception {
        var sent = runtimeWithEgress(Duration.ofSeconds(10), Duration.ofSeconds(1));
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"sendWhenStopped\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        switch (how) {
            case "stop" -> runtime.action("fixture-plugin", "stop", call()).block();
            case "disable" -> { enabled.set(false); assertThat(runtime.stopAll().block()).isEmpty(); }
            default -> runtime.shutdown();
        }
        assertThat(sent).containsExactly("POST https://accounts.example.test/token");
        assertThat(System.getProperty("starry.plugin.fixture.sent")).contains("204");
        assertThat(runtime.restartReasons()).isEmpty();
        audit.flush();
        assertThat(rows).filteredOn(row -> row.action() == PluginAuditEntry.Action.EGRESS).singleElement()
            .extracting(PluginAuditEntry::outcome).isEqualTo(PluginAuditEntry.Outcome.SUCCEEDED);
    }

    @Test void turningTheModeOffStopsEveryPluginAndNamesTheOnesItCouldNot() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.install(upload("other-plugin", "1.0.0"), call()).block();
        runtime.configure("fixture-plugin", "{\"stopFail\":true}").block();
        for (String id : List.of("fixture-plugin", "other-plugin")) runtime.action(id, "start", call()).block();
        enabled.set(false);
        assertThat(runtime.stopAll().block()).containsExactly("fixture-plugin");
        assertThat(runtime.list().block()).extracting(PluginDtos.PluginInfo::id, PluginDtos.PluginInfo::state)
            .containsExactlyInAnyOrder(tuple("fixture-plugin", "RESTART_REQUIRED"), tuple("other-plugin", "STOPPED"));
    }

    /** The database has said already that nothing is to be started: that it is gone now is no reason to let a plugin run on. */
    @Test void turningTheModeOffStopsThePluginsAlsoWhenTheDatabaseIsGone() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"managed\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        when(store.autoStart(anyString(), anyBoolean())).thenReturn(Mono.error(new IllegalStateException()));
        assertThat(runtime.stopAll().block()).isEmpty();
        assertThat(System.getProperty("starry.plugin.fixture.closed")).isEqualTo("1");
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPED");
    }

    /** One plugin that never returns from its stop must not keep the others on the request path. */
    @Test void aPluginBehindOneThatHangsLosesWhatItRegisteredToo() throws Exception {
        var hub = runtimeWithUpstreamHub();
        var entered = gate("entered"); var release = gate("release");
        for (String id : List.of("fixture-plugin", "other-plugin")) {
            runtime.install(upload(id, "1.0.0"), call()).block();
            runtime.action(id, "start", call()).block();
        }
        hub.register("fixture-plugin", "Fixture", anUpstream());
        hub.register("other-plugin", "Other", anUpstream());
        var hold = runtime.debug("fixture-plugin", new PluginDtos.Debug("hold", "{}")).toFuture();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            enabled.set(false);
            var stopped = runtime.stopAll().toFuture();
            assertThat(hub.byOwner("fixture-plugin")).as("at once, whenever their turn comes").isEmpty();
            assertThat(hub.byOwner("other-plugin")).isEmpty();
            assertThat(runtime.widgets()).isEmpty();
            assertThat(runtime.settingPages()).isEmpty();
            assertThat(stopped.get(5, TimeUnit.SECONDS)).as("the caller is told which ones").containsExactly("fixture-plugin", "other-plugin");
            assertThat(runtime.list().block()).filteredOn(plugin -> plugin.id().equals("other-plugin")).singleElement().satisfies(plugin -> {
                assertThat(plugin.state()).isEqualTo("FAILED");
                assertThat(plugin.error()).contains("轮到它时才会停止");
            });
            assertThat(logs.list("other-plugin", 0)).as("its stop callback has not run").noneMatch(entry -> entry.message().contains("fixture stop"));
        } finally { release.countDown(); }
        assertThatThrownBy(() -> hold.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
        assertThat(eventually(() -> state("other-plugin").equals("STOPPED"))).as("it is stopped when its turn comes").isTrue();
        assertThat(logs.list("other-plugin", 0)).anyMatch(entry -> entry.message().contains("fixture stop"));
        assertThat(runtime.list().block()).filteredOn(plugin -> plugin.id().equals("other-plugin")).singleElement()
            .extracting(PluginDtos.PluginInfo::error).isEqualTo("");
    }

    /** Developer mode on again, and a plugin started again that still waited to be stopped: the old one goes, and the new one stays. */
    @Test void aPluginStartedAnewIsNotStoppedByAnOlderStop() throws Exception {
        fastRuntime();
        var entered = gate("entered"); var release = gate("release");
        for (String id : List.of("fixture-plugin", "other-plugin")) {
            runtime.install(upload(id, "1.0.0"), call()).block();
            runtime.action(id, "start", call()).block();
        }
        var hold = runtime.debug("fixture-plugin", new PluginDtos.Debug("hold", "{}")).toFuture();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            enabled.set(false);
            assertThat(runtime.stopAll().block()).containsExactly("fixture-plugin", "other-plugin");
            enabled.set(true);
            var started = runtime.action("other-plugin", "start", call()).toFuture();
            release.countDown();
            started.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); }
        assertThatThrownBy(() -> hold.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
        // Behind the stop that was still to come.
        runtime.configure("other-plugin", "{}").block();
        assertThat(state("other-plugin")).isEqualTo("STARTED");
        assertThat(logs.list("other-plugin", 0)).filteredOn(entry -> entry.source().equals("HOST")).extracting(PluginDtos.Log::event)
            .containsSubsequence("STARTED", "STOPPED", "STARTED").endsWith("STARTED", "CONFIGURED");
    }

    private String state(String id) {
        return runtime.list().block().stream().filter(plugin -> plugin.id().equals(id)).findFirst().orElseThrow().state();
    }

    private static boolean eventually(java.util.function.BooleanSupplier condition) throws InterruptedException {
        for (long end = System.nanoTime() + 5_000_000_000L; System.nanoTime() < end; Thread.sleep(10)) if (condition.getAsBoolean()) return true;
        return condition.getAsBoolean();
    }

    // ---- the plugins start with the service ----

    /** As the database has them when the service starts. */
    private void toStartWithTheService(String... ids) {
        for (String id : ids) installed.computeIfPresent(id, (key, p) -> new PluginStore.Installed(id, p.version(), p.provider(), p.description(),
            p.sha256(), p.size(), true, p.config(), p.installedAt()));
    }

    /** One that hangs uses up its own time. The others are no worse for it: they start, and need no restart. */
    @Test void eachPluginHasItsOwnTimeToStartWithTheService() throws Exception {
        fastRuntime();
        for (String id : List.of("a-slow-plugin", "fixture-plugin", "other-plugin")) runtime.install(upload(id, "1.0.0"), call()).block();
        runtime.configure("a-slow-plugin", "{\"sleepStart\":true}").block();
        toStartWithTheService("a-slow-plugin", "other-plugin");
        runtime.startup();
        assertThat(eventually(() -> state("other-plugin").equals("STARTED"))).isTrue();
        assertThat(state("a-slow-plugin")).isEqualTo("RESTART_REQUIRED");
        assertThat(state("fixture-plugin")).as("not one of those that start with the service").isEqualTo("STOPPED");
        assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::pluginId).containsOnly("a-slow-plugin");
        assertThat(installed.get("a-slow-plugin").autoStart()).isFalse();
        assertThat(installed.get("other-plugin").autoStart()).isTrue();
    }

    /** Behind one that never returns there is no turn to be had. The list says so, and the plugin is started with the service the next time. */
    @Test void aPluginWhoseTurnToStartDoesNotComeSaysSo() throws Exception {
        fastRuntime();
        var entered = gate("entered"); var release = gate("release");
        for (String id : List.of("a-stuck-plugin", "other-plugin")) runtime.install(upload(id, "1.0.0"), call()).block();
        runtime.configure("a-stuck-plugin", "{\"blockStart\":true}").block();
        toStartWithTheService("a-stuck-plugin", "other-plugin");
        runtime.startup();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(eventually(() -> state("other-plugin").equals("FAILED"))).isTrue();
            assertThat(runtime.list().block()).filteredOn(plugin -> plugin.id().equals("other-plugin")).singleElement()
                .satisfies(plugin -> assertThat(plugin.error()).contains("没有执行"));
            assertThat(installed.get("other-plugin").autoStart()).isTrue();
            assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::pluginId).containsOnly("a-stuck-plugin");
        } finally { release.countDown(); }
    }

    @Test void aPluginStoppedWhileOthersStartIsNotStarted() throws Exception {
        fastRuntime();
        for (String id : List.of("a-plugin", "other-plugin")) runtime.install(upload(id, "1.0.0"), call()).block();
        toStartWithTheService("a-plugin", "other-plugin");
        var both = List.copyOf(new java.util.TreeMap<>(installed).values());
        // The list is read, and then somebody stops one of the two before its turn comes.
        when(store.installed()).thenReturn(Flux.fromIterable(both)).thenAnswer(i -> Flux.defer(() -> Flux.fromIterable(new java.util.TreeMap<>(installed).values())));
        installed.computeIfPresent("other-plugin", (id, p) -> new PluginStore.Installed(id, p.version(), p.provider(), p.description(),
            p.sha256(), p.size(), false, p.config(), p.installedAt()));
        runtime.startup();
        assertThat(eventually(() -> state("a-plugin").equals("STARTED"))).isTrue();
        runtime.configure("a-plugin", "{}").block();
        assertThat(state("other-plugin")).isEqualTo("STOPPED");
    }

    /** The database says of a plugin that starts that it does not start with the service. When the service ends just then, that is undone. */
    @Test void aServiceStoppedWhileAPluginStartsStartsItTheNextTime() throws Exception {
        var entered = gate("entered"); var release = gate("release");
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"blockStart\":true}").block();
        toStartWithTheService("fixture-plugin");
        runtime.startup();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(installed.get("fixture-plugin").autoStart()).as("while it starts").isFalse();
        var stopping = java.util.concurrent.CompletableFuture.runAsync(runtime::shutdown);
        Thread.sleep(100);
        release.countDown();
        stopping.get(8, TimeUnit.SECONDS);
        assertThat(installed.get("fixture-plugin").autoStart()).isTrue();
    }

    @Test void aServiceWhoseDataIsLockedSaysThatItStartsNoPlugin() throws Exception {
        runtime.install(upload(), call()).block();
        toStartWithTheService("fixture-plugin");
        runtime.shutdown();
        var security = mock(tech.starryapi.admin.DataManagementSecurityService.class);
        when(security.isLocked()).thenReturn(Mono.just(true));
        runtime = new PluginRuntime(store, logs, audit, routes(), mock(ApplicationContext.class), new ObjectMapper(),
            new SystemMaintenanceTaskGate(security), directory.toString(), false);
        runtime.startup();
        assertThat(state("fixture-plugin")).isEqualTo("STOPPED");
        assertThat(logs.list("", 0)).filteredOn(entry -> entry.event().equals("STARTUP_SKIPPED")).singleElement()
            .extracting(PluginDtos.Log::level).isEqualTo("WARN");
    }

    /** Between the last look at the switch and the note that the plugin starts with the service, developer mode can be turned off. */
    @Test void aPluginDoesNotStartWithTheServiceWhenTheModeIsTurnedOffWhileItStarts() throws Exception {
        runtime.install(upload(), call()).block();
        when(store.autoStart("fixture-plugin", true)).thenAnswer(i -> Mono.fromRunnable(() -> enabled.set(false)));
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("PLUGIN_DEVELOPER_MODE_REQUIRED");
        assertThat(runtime.widgets()).isEmpty();
        assertThat(logs.list("fixture-plugin", 0)).anyMatch(entry -> entry.message().contains("fixture stop"));
        assertThat(installed.get("fixture-plugin").autoStart()).isFalse();
    }

    // ---- what could not be done with a plugin that runs on ----

    @ParameterizedTest
    @ValueSource(strings = {"stop", "reload", "remove"})
    void aPluginThatRunsOnIsNotShownAsFailedBecauseTheDatabaseWasGone(String action) throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        when(store.autoStart("fixture-plugin", false)).thenReturn(Mono.error(new java.io.IOException("private-database")))
            .thenAnswer(i -> Mono.empty());
        assertThatThrownBy(() -> runtime.action("fixture-plugin", action, call()).block()).isInstanceOfSatisfying(ApiException.class, refusal -> {
            assertThat(refusal.getCode()).as("nothing is wrong with the plugin").isEqualTo("PLUGIN_HOST_FAILED");
            assertThat(refusal.getStatus().value()).isEqualTo(500);
            assertThat(refusal.getMessage()).as("the exception itself, not what Reactor puts around it").contains("（IOException）").doesNotContain("private-");
        });
        assertThat(runtime.list().block().getFirst()).satisfies(plugin -> {
            assertThat(plugin.state()).isEqualTo("STARTED");
            assertThat(plugin.error()).isEmpty();
        });
        assertThat(logs.list("fixture-plugin", 0)).noneMatch(entry -> entry.toString().contains("private-"))
            .filteredOn(entry -> entry.event().equals(action.toUpperCase() + "_FAILED")).singleElement()
            .satisfies(entry -> assertThat(entry.error().type()).isEqualTo("java.io.IOException"));
        runtime.action("fixture-plugin", "stop", call()).block();
        assertThat(state("fixture-plugin")).isEqualTo("STOPPED");
    }

    @Test void aPluginWithoutCommandsSaysSoAndThatIsNoError() throws Exception {
        runtime.install(upload("silent-plugin", "1.0.0", "{}", Map.of("Plugin-Class", "example.plugin.SilentPlugin")), call()).block();
        runtime.action("silent-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.debug("silent-plugin", new PluginDtos.Debug("health", "{}")).block())
            .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_COMMAND_UNSUPPORTED");
        assertThat(logs.list("silent-plugin", 0)).noneMatch(entry -> entry.level().equals("ERROR"));
        assertThat(state("silent-plugin")).isEqualTo("STARTED");
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("unknown", "{}")).block())
            .as("the plugin's own exception of that class is an exception of the plugin").isInstanceOf(ApiException.class)
            .extracting("code").isEqualTo("PLUGIN_OPERATION_FAILED");
    }

    /** Pages ask for a picture of a plugin at any time, also while it is stopped: they get it, or are told that there is none. */
    @Test void aPictureAskedForWhileThePluginStopsIsThereOrNot() throws Exception {
        runtime.install(upload(), call()).block();
        var ended = new AtomicBoolean();
        var failures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        var served = new java.util.concurrent.atomic.AtomicInteger();
        var readers = java.util.stream.IntStream.range(0, 4).mapToObj(i -> Thread.ofPlatform().start(() -> {
            while (!ended.get()) {
                try { if (runtime.widgetAsset("fixture-plugin", "fixture.png") != null) served.incrementAndGet(); }
                catch (Throwable failure) { failures.add(failure); }
            }
        })).toList();
        for (int round = 0; round < 25; round++) {
            runtime.action("fixture-plugin", "start", call()).block();
            assertThat(eventually(() -> runtime.widgetAsset("fixture-plugin", "fixture.png") != null)).isTrue();
            runtime.action("fixture-plugin", "stop", call()).block();
        }
        ended.set(true);
        for (var reader : readers) reader.join(3_000);
        assertThat(failures).isEmpty();
        assertThat(served.get()).isPositive();
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void everyStopIsLoggedWithWhatCausedIt() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        runtime.action("fixture-plugin", "stop", call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        enabled.set(false);
        runtime.stopAll().block();
        enabled.set(true);
        runtime.action("fixture-plugin", "start", call()).block();
        runtime.shutdown();
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("STOPPED"))
            .allSatisfy(entry -> assertThat(entry.fields()).containsKey("duration_ms"))
            .extracting(entry -> entry.fields().get("trigger")).containsExactly("api", "developer-mode-off", "service-stop");
    }

    /** The web server lets its requests end before the plugins stop, and what the plugins send over is closed after them. */
    @Test void thePluginsStopBetweenTheWebServerAndTheConnections() throws Exception {
        var order = new java.util.concurrent.CopyOnWriteArrayList<String>();
        logs = new PluginLogs() {
            @Override public void add(String plugin, tech.starryapi.plugin.sdk.PluginContext.Level level, String message) {
                super.add(plugin, level, message);
                if ("fixture stop".equals(message)) order.add("plugin");
            }
        };
        fastRuntime();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        try (var context = new org.springframework.context.support.GenericApplicationContext()) {
            context.registerBean("webServer", Phase.class, () -> new Phase("web server", Integer.MAX_VALUE - 2048, order));
            context.registerBean("connections", Phase.class, () -> new Phase("connections", 0, order));
            context.registerBean("pluginRuntime", PluginRuntime.class, () -> runtime);
            context.refresh();
            assertThat(runtime.isRunning()).isTrue();
        }
        assertThat(order).as("each once").containsExactly("web server", "plugin", "connections");
        assertThat(runtime.isRunning()).isFalse();
    }

    private record Phase(String name, int phase, List<String> order) implements org.springframework.context.SmartLifecycle {
        @Override public void start() {}
        @Override public void stop() { order.add(name); }
        @Override public boolean isRunning() { return !order.contains(name); }
        @Override public int getPhase() { return phase; }
    }

    @Test void configuringNamesWhatIsDifferentAndNoValue() throws Exception {
        runtime.install(upload(), call()).block();
        assertThat(runtime.configure("fixture-plugin", "{\"a\":1,\"b\":\"x\",\"c\":{\"d\":[1,2.0]}}").block()).containsExactly("a", "b", "c");
        assertThat(runtime.configure("fixture-plugin", "{ \"b\": \"x\", \"a\": 1.0, \"c\": {\"d\": [1, 2]}, \"e\": null }").block())
            .as("written another way, and the same").isEmpty();
        assertThat(runtime.configure("fixture-plugin", "{\"b\":\"y\",\"c\":{\"d\":[1,3]}}").block()).containsExactly("b", "c", "a");
    }

    @Test void stopAllHasNoSideEffectsBeforeAuthorizationSubscribes() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        runtime.stopAll();
        assertThat(runtime.debug("fixture-plugin", new PluginDtos.Debug("health", "{}")).block().json()).isEqualTo("{}");
        assertThat(runtime.restartRequired()).isFalse();
    }

    @Test void invalidConfigurationNeverOverwritesExistingValue() throws Exception {
        runtime.install(upload(), call()).block();
        assertThatThrownBy(() -> runtime.configure("fixture-plugin", "[]").block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> runtime.configure("fixture-plugin", "{} {}").block()).isInstanceOf(ApiException.class);
        String oversized = "{\"value\":\"" + "\u4e2d".repeat(22000) + "\"}";
        assertThatThrownBy(() -> runtime.configure("fixture-plugin", oversized).block()).isInstanceOf(ApiException.class);
        assertThat(runtime.configuration("fixture-plugin").block()).isEqualTo("{}");
    }

    @Test void debugFailureIncludesStackFramesWithoutInputAndKeepsPluginRunning() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.debug("fixture-plugin", new PluginDtos.Debug("fail", "{\"secret\":\"private-value\"}")).block()).isInstanceOf(ApiException.class);
        assertThat(logs.list("fixture-plugin", 0))
            .anyMatch(e -> e.error() != null && e.error().frames().getFirst().contains("FixturePlugin.debug"))
            .noneMatch(e -> e.toString().contains("private-value"));
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
    }

    @Test void moduleCallRunsThePanelCommandsThePluginDeclared() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        var spec = runtime.settingSpec("fixture-plugin");
        assertThat(spec.view()).isEqualTo("fixture-panel");
        assertThat(spec.rpc().reads("generation")).isTrue();
        assertThat(spec.rpc().writes("health")).isTrue();
        assertThat(spec.rpc().writes("generation")).isFalse();

        assertThat(runtime.moduleCall("fixture-plugin", "generation", "{}").block().json())
            .contains("generation");
        runtime.moduleCall("fixture-plugin", "health", "{\"secret\":\"private-value\"}").block();
        assertThat(logs.list("", 0).toString()).doesNotContain("private-value");
    }

    @Test void panelCallsCannotUseUpTheLifecycleQueueAndCapacityComesBack() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        var entered = gate("entered"); var release = gate("release");
        var calls = new java.util.ArrayList<java.util.concurrent.CompletableFuture<PluginDtos.DebugResult>>();
        for (int i = 0; i < 8; i++) {
            calls.add(runtime.moduleCall("fixture-plugin", "hold", "{}").toFuture());
        }
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "generation", "{}").block())
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("PLUGIN_RPC_BUSY");
        } finally { release.countDown(); }
        for (var call : calls) call.get(5, TimeUnit.SECONDS);
        assertThat(runtime.moduleCall("fixture-plugin", "generation", "{}").block().json())
            .as("once they are done the panel may call again").contains("generation");
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void aPanelCommandThatFailsIsNamedInTheLog() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "fail", "{}").block())
            .isInstanceOf(ApiException.class);
        assertThat(logs.list("fixture-plugin", 0)).filteredOn(entry -> entry.event().equals("MODULE_RPC_FAILED")).singleElement()
            .satisfies(entry -> {
                assertThat(entry.fields()).containsEntry("command", "fail");
                assertThat(entry.error().type()).isEqualTo("java.lang.IllegalStateException");
            });
    }

    @Test void aPluginThatTimesOutLosesWhatItPutOnTheRequestPath() throws Exception {
        var hub = new tech.starryapi.proxy.PromptInjectionHub();
        var host = mock(ApplicationContext.class);
        when(host.getBeansOfType(tech.starryapi.proxy.PromptInjectionRegistry.class)).thenReturn(Map.of("hub", hub));
        runtime.shutdown();
        runtime = new PluginRuntime(store, logs, audit, routes(), host, new ObjectMapper(),
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false,
            Duration.ofSeconds(1), Duration.ofMillis(100));
        var entered = gate("entered"); var release = gate("release");
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"blockStart\":true}").block();
        hub.register("fixture-plugin", target -> java.util.List.of());
        hub.register("some-other-plugin", target -> java.util.List.of());
        hub.register(target -> java.util.List.of());
        var started = runtime.action("fixture-plugin", "start", call()).toFuture();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            assertThatThrownBy(() -> started.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
            assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).contains("OPERATION_TIMEOUT");
            assertThat(hub.providers()).as("the stuck plugin's provider is gone; another plugin's and an anonymous one stay")
                .hasSize(2);
        } finally { release.countDown(); }
    }

    private tech.starryapi.plugin.PluginUpstreamHub runtimeWithUpstreamHub() {
        return runtimeWithUpstreamHub(Duration.ofSeconds(1), Duration.ofMillis(100));
    }

    private tech.starryapi.plugin.PluginUpstreamHub runtimeWithUpstreamHub(Duration operationTimeout, Duration cleanupGrace) {
        var hub = new tech.starryapi.plugin.PluginUpstreamHub();
        var host = mock(ApplicationContext.class);
        when(host.getBeansOfType(tech.starryapi.proxy.PluginUpstreamRegistry.class)).thenReturn(Map.of("hub", hub));
        when(host.getBeansOfType(tech.starryapi.plugin.PluginUpstreamHub.class)).thenReturn(Map.of("hub", hub));
        runtime.shutdown();
        runtime = new PluginRuntime(store, logs, audit, routes(), host, new ObjectMapper(),
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(), directory.toString(), false,
            operationTimeout, cleanupGrace);
        return hub;
    }

    private static tech.starryapi.proxy.PluginUpstream anUpstream() {
        return request -> Flux.empty();
    }

    @Test void stoppingAPluginRevokesTheUpstreamItRegisteredAndNoOtherPluginsOne() throws Exception {
        var hub = runtimeWithUpstreamHub();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        hub.register("some-other-plugin", "Other", anUpstream());

        runtime.action("fixture-plugin", "stop", call()).block();

        assertThat(hub.byOwner("fixture-plugin")).isEmpty();
        assertThat(hub.byVendor("Fixture")).isEmpty();
        assertThat(hub.byOwner("some-other-plugin")).isPresent();
    }

    @Test void aPluginWhoseStopCallbackFailsStillLosesItsUpstream() throws Exception {
        var hub = runtimeWithUpstreamHub();
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"stopFail\":true}").block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());

        assertThatThrownBy(() -> runtime.action("fixture-plugin", "stop", call()).block()).isInstanceOf(ApiException.class);

        assertThat(hub.byOwner("fixture-plugin")).isEmpty();
    }

    @Test void reloadingAndRemovingAPluginRevokeItsUpstreamToo() throws Exception {
        var hub = runtimeWithUpstreamHub();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());

        runtime.action("fixture-plugin", "reload", call()).block();
        assertThat(hub.byOwner("fixture-plugin")).as("the reloaded plugin registers again when it starts").isEmpty();

        hub.register("fixture-plugin", "Fixture", anUpstream());
        runtime.action("fixture-plugin", "remove", call()).block();
        assertThat(hub.byOwner("fixture-plugin")).isEmpty();
    }

    /** The lines the table of upstreams logs about revocations while {@code action} runs. */
    private static java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> revocationsLoggedBy(java.util.concurrent.Callable<?> action) throws Exception {
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(tech.starryapi.plugin.PluginUpstreamHub.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        log.addAppender(appender);
        try {
            action.call();
        } finally {
            log.detachAppender(appender);
        }
        return appender.list.stream().filter(event -> event.getFormattedMessage().contains("revoked")).toList();
    }

    @Test void aPluginThatRegistersWhileItStopsLosesThatUpstreamToo() throws Exception {
        // The revocation before the stop callback cannot take away what the callback registers: the one after it does.
        var hubRef = new java.util.concurrent.atomic.AtomicReference<tech.starryapi.plugin.PluginUpstreamHub>();
        logs = new PluginLogs() {
            @Override public void add(String plugin, tech.starryapi.plugin.sdk.PluginContext.Level level, String message) {
                super.add(plugin, level, message);
                var hub = hubRef.get();
                if (hub != null && "fixture stop".equals(message)) hub.register(plugin, "Fixture", anUpstream());
            }
        };
        var hub = runtimeWithUpstreamHub();
        hubRef.set(hub);
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        hub.register("some-other-plugin", "Other", anUpstream());

        var revocations = revocationsLoggedBy(() -> runtime.action("fixture-plugin", "stop", call()).block());

        assertThat(hub.byOwner("fixture-plugin")).as("what it registered while it stopped is revoked as well").isEmpty();
        assertThat(hub.byVendor("Fixture")).isEmpty();
        assertThat(hub.byOwner("some-other-plugin")).isPresent();
        assertThat(revocations).extracting(event -> event.getLevel().toString()).as("the normal revocation, and the one that found something after the stop")
            .containsExactly("INFO", "WARN");
        assertThat(revocations.get(1).getFormattedMessage()).contains("fixture-plugin").contains("still registered");
    }

    @Test void aNormalStopRevokesTheUpstreamWithANoteAndNoWarning() throws Exception {
        var hub = runtimeWithUpstreamHub();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());

        var revocations = revocationsLoggedBy(() -> runtime.action("fixture-plugin", "stop", call()).block());

        assertThat(hub.byOwner("fixture-plugin")).isEmpty();
        assertThat(revocations).extracting(event -> event.getLevel().toString()).containsExactly("INFO");
        assertThat(revocations.getFirst().getFormattedMessage()).contains("fixture-plugin");
    }

    @Test void aPluginThatTimesOutHasItsUpstreamTakenAwayWithAWarning() throws Exception {
        var hub = runtimeWithUpstreamHub();
        var entered = gate("entered"); var release = gate("release");
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"blockStart\":true}").block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        try {
            var revocations = revocationsLoggedBy(() -> {
                var started = runtime.action("fixture-plugin", "start", call()).toFuture();
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> started.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
                return null;
            });

            assertThat(hub.byOwner("fixture-plugin")).isEmpty();
            assertThat(revocations).extracting(event -> event.getLevel().toString()).as("a plugin that needs a restart is not a normal stop").contains("WARN");
        } finally { release.countDown(); }
    }

    @Test void aPluginThatTimesOutLosesItsUpstreamToo() throws Exception {
        var hub = runtimeWithUpstreamHub();
        var entered = gate("entered"); var release = gate("release");
        runtime.install(upload(), call()).block();
        runtime.configure("fixture-plugin", "{\"blockStart\":true}").block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        hub.register("some-other-plugin", "Other", anUpstream());
        var started = runtime.action("fixture-plugin", "start", call()).toFuture();
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        try {
            assertThatThrownBy(() -> started.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(ApiException.class);
            assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).contains("OPERATION_TIMEOUT");
            assertThat(hub.byOwner("fixture-plugin")).isEmpty();
            assertThat(hub.byOwner("some-other-plugin")).isPresent();
        } finally { release.countDown(); }
    }

    @Test void stoppingAPluginWaitsForTheCallsIntoItToEndBeforeItsClassesAreUnloaded() throws Exception {
        var hub = runtimeWithUpstreamHub(Duration.ofSeconds(15), Duration.ofSeconds(5));
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        var call = hub.startCall("fixture-plugin");

        var stopped = runtime.action("fixture-plugin", "stop", call()).toFuture();
        Thread.sleep(400);

        assertThat(stopped).as("a call into the plugin is still open: its classes stay loaded").isNotDone();
        assertThat(hub.byOwner("fixture-plugin")).as("but no new call can begin").isEmpty();
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPING");
        call.end();
        stopped.get(10, TimeUnit.SECONDS);
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STOPPED");
        assertThat(runtime.restartRequired()).as("the call ended within the grace: nothing is left behind").isFalse();
        assertThat(runtime.restartReasons()).isEmpty();
    }

    @Test void aCallThatEndsAfterBeingCancelledByTheRevocationDelaysTheUnloadByAsLongAsItTakes() throws Exception {
        var hub = runtimeWithUpstreamHub(Duration.ofSeconds(15), Duration.ofSeconds(5));
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        var call = hub.startCall("fixture-plugin");
        long cancelledAfterMillis = 600;
        // What a call does when the revocation cancels it: it takes a while to let go.
        hub.byOwner("fixture-plugin").orElseThrow().lifetime().whenOver().subscribe(null, null, () -> {
            try { Thread.sleep(cancelledAfterMillis); } catch (InterruptedException ignored) { }
            call.end();
        });

        long start = System.nanoTime();
        runtime.action("fixture-plugin", "stop", call()).block();
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(hub.callsInFlight("fixture-plugin")).as("the stop returned after the call had ended").isZero();
        assertThat(tookMillis).as("it waited for the call").isGreaterThanOrEqualTo(cancelledAfterMillis - 100);
        assertThat(runtime.restartRequired()).isFalse();
    }

    @Test void aCallThatDoesNotEndWithinTheGraceKeepsTheClassesLoadedAndNeedsARestart() throws Exception {
        var hub = runtimeWithUpstreamHub(Duration.ofSeconds(15), Duration.ofMillis(300));
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        var stuck = hub.startCall("fixture-plugin");

        long start = System.nanoTime();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "stop", call()).block()).isInstanceOf(ApiException.class);
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(tookMillis).as("no new long wait: the grace and no more").isLessThan(5_000L);
        assertThat(runtime.restartReasons()).extracting(PluginDtos.RestartReason::code).contains("UPSTREAM_CALLS_STILL_ACTIVE");
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("RESTART_REQUIRED");
        assertThat(hub.byOwner("fixture-plugin")).as("it serves nothing meanwhile").isEmpty();
        assertThatThrownBy(() -> runtime.action("fixture-plugin", "start", call()).block()).as("and is not loaded again over code that still runs")
            .isInstanceOf(ApiException.class);
        stuck.end();
    }

    @Test void aStopOfAPluginWithNoOpenCallsDoesNotWait() throws Exception {
        var hub = runtimeWithUpstreamHub(Duration.ofSeconds(15), Duration.ofSeconds(5));
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        hub.startCall("fixture-plugin").end();

        long start = System.nanoTime();
        runtime.action("fixture-plugin", "stop", call()).block();

        assertThat((System.nanoTime() - start) / 1_000_000).as("the grace is a limit, not a delay").isLessThan(3_000L);
    }

    @Test void theCallsOfAPluginAreCancelledWhileItIsStillWholeBeforeItsStopCallbackRuns() throws Exception {
        // The plugin's stop callback logs "fixture stop": what the registration looked like at that moment is recorded.
        logs = spy(logs);
        var hub = runtimeWithUpstreamHub();
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        hub.register("fixture-plugin", "Fixture", anUpstream());
        var life = hub.byOwner("fixture-plugin").orElseThrow().lifetime();
        var overWhenStopRan = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        doAnswer(invocation -> {
            if ("fixture stop".equals(invocation.getArgument(2))) {
                overWhenStopRan.set(life.isOver());
            }
            return invocation.callRealMethod();
        }).when(logs).add(anyString(), any(), anyString());

        runtime.action("fixture-plugin", "stop", call()).block();

        assertThat(overWhenStopRan.get()).as("the registration was over when the plugin's stop callback ran").isTrue();
    }

    @Test void moduleCallNeedsARunningPluginAndValidJson() throws Exception {
        runtime.install(upload(), call()).block();
        assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "generation", "{}").block())
            .isInstanceOf(ApiException.class);
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "generation", "{").block())
            .isInstanceOf(ApiException.class);
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
    }

    @Test void moduleCallFailureIsReportedByClassOnlyAndKeepsThePluginRunning() throws Exception {
        runtime.install(upload(), call()).block();
        runtime.action("fixture-plugin", "start", call()).block();
        assertThatThrownBy(() -> runtime.moduleCall("fixture-plugin", "fail", "{\"secret\":\"private-value\"}").block()).isInstanceOf(ApiException.class);
        assertThat(logs.list("fixture-plugin", 0))
            .anyMatch(e -> e.error() != null && e.error().frames().getFirst().contains("FixturePlugin.debug"))
            .noneMatch(e -> e.toString().contains("private-value"));
        assertThat(runtime.list().block().getFirst().state()).isEqualTo("STARTED");
    }

    private FilePart upload() throws Exception {
        return upload("fixture-plugin", "1.0.0");
    }

    private FilePart upload(String id, String version) throws Exception {
        return upload(id, version, new ObjectMapper().writeValueAsString(Map.of(
            "title", "Fixture settings",
            "group", "内容与界面",
            "assistant", true,
            "view", "fixture-panel",
            "rpc", Map.of("read", List.of("generation"), "write", List.of("health", "fail"))
        )));
    }

    private FilePart upload(String id, String version, String settings) throws Exception {
        return upload(id, version, settings, Map.of());
    }

    private FilePart upload(String id, String version, String settings, Map<String, String> attributes) throws Exception {
        var manifest = new Manifest(); var a = manifest.getMainAttributes();
        a.put(Attributes.Name.MANIFEST_VERSION, "1.0"); a.putValue("Plugin-Id", id);
        a.putValue("Plugin-Version", version); a.putValue("Plugin-Class", "example.plugin.FixturePlugin");
        a.putValue("Starry-Plugin-Api", "1");
        attributes.forEach(a::putValue);
        Path jar = directory.resolve("input.jar");
        String type = a.getValue("Plugin-Class").replace('.', '/') + ".class";
        try (var out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var in = getClass().getResourceAsStream("/" + type)) {
            out.putNextEntry(new JarEntry(type)); in.transferTo(out); out.closeEntry();
            out.putNextEntry(new JarEntry("web/widget.json"));
            out.write(new ObjectMapper().writeValueAsBytes(Map.of("title", "Fixture", "image", "fixture.png"))); out.closeEntry();
            out.putNextEntry(new JarEntry("web/settings.json"));
            out.write(settings.getBytes(java.nio.charset.StandardCharsets.UTF_8)); out.closeEntry();
            out.putNextEntry(new JarEntry("web/fixture.png"));
            out.write(java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aNioAAAAASUVORK5CYII="));
            out.closeEntry();
        }
        FilePart file = mock(FilePart.class);
        when(file.filename()).thenReturn("fixture.jar");
        byte[] bytes = Files.readAllBytes(jar);
        when(file.content()).thenAnswer(i -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));
        when(file.delete()).thenReturn(Mono.empty());
        return file;
    }
}
