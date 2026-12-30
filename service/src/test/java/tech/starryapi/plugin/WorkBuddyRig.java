package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import tech.starryapi.account.AccountTokenRefreshService;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.account.ProxyAccountRepository;
import tech.starryapi.admin.AdminSessionService;
import tech.starryapi.admin.AdminUserEntity;
import tech.starryapi.admin.AdminUserRepository;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.config.JacksonConfig;
import tech.starryapi.config.ProductionWebClients;
import tech.starryapi.config.ProxyProperties;
import tech.starryapi.model.ModelCatalogProvider;
import tech.starryapi.platform.openai.OpenAiUpstreamClient;
import tech.starryapi.plugin.sdk.PluginContext;
import tech.starryapi.proxy.PluginEgress;
import tech.starryapi.proxy.PluginEgressException;
import tech.starryapi.proxy.PluginEgressRequest;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRegistry;
import tech.starryapi.proxy.PluginWireEvent;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Everything the packaged WorkBuddy plugin meets, assembled the way the host assembles it, around the real classes: the real
 * {@link PluginRuntime} (real archive check, real PF4J class loader, real plugin context), the real {@link PluginUpstreamHub},
 * {@link PluginUpstreamTransport} and {@link PluginEgressService} over a real {@code WebClient}, the real
 * {@link AdminSessionService} behind the context's {@code request(...)}, the real {@link PluginModuleSettingsService} for the panel's
 * commands and the real {@link OpenAiUpstreamClient} for what the host does with the plugin's answers. Only the edges are fakes: the
 * database ({@code PluginStore}, the account repository), the administration API ({@link FakeHostAdmin}) and the Tencent service
 * ({@link FakeTencent}), which the plugin reaches through the operator's {@code overrides.json} and nothing else.
 */
final class WorkBuddyRig implements AutoCloseable {

    static final String ID = "workbuddy";
    static final String VENDOR = "WorkBuddy";
    /**
     * From {@code service/}: the repository is {@code Develop/Java/starry-api} and the plugin {@code Develop/workbuddy}. The
     * environment variable {@code WORKBUDDY_JAR} names another build of the plugin to try (a candidate, or a deliberately broken one).
     */
    static final Path JAR = Path.of(System.getenv().getOrDefault("WORKBUDDY_JAR", "../../../workbuddy/build/libs/starry-workbuddy-plugin.jar"))
        .toAbsolutePath().normalize();

    /** The plugin log as the plugin wrote it, before the host's own scrubbing of secrets, so a leak is not hidden by it. */
    static final class RecordingLogs extends PluginLogs {
        final List<String> raw = new CopyOnWriteArrayList<>();

        @Override
        public void add(String plugin, PluginContext.Level level, String message) {
            raw.add(plugin + " " + level + " " + message);
            super.add(plugin, level, message);
        }
    }

    /** What the plugin registers with the host and what is revoked, counted on the way to the real table. */
    static final class CountingRegistry implements PluginUpstreamRegistry {
        private final PluginUpstreamHub hub;
        final List<String> events = new CopyOnWriteArrayList<>();
        /** The model prefix each registration claimed; empty for none. */
        final List<String> prefixes = new CopyOnWriteArrayList<>();

        CountingRegistry(PluginUpstreamHub hub) {
            this.hub = hub;
        }

        @Override
        public void register(String owner, String vendor, String modelPrefix, PluginUpstream upstream) {
            events.add("register " + owner + " " + vendor);
            prefixes.add(modelPrefix == null ? "" : modelPrefix);
            hub.register(owner, vendor, modelPrefix, upstream);
        }

        @Override
        public void unregister(PluginUpstream upstream) {
            events.add("unregister");
            hub.unregister(upstream);
        }

        @Override
        public void revoke(String owner) {
            events.add("revoke " + owner);
            hub.revoke(owner);
        }

        long count(String prefix) {
            return events.stream().filter(event -> event.startsWith(prefix)).count();
        }
    }

    /**
     * Stands in front of the egress: records every request the plugin makes through it, and either passes the request on or, with
     * no delegate, refuses it as one that never left (nothing touches a network).
     */
    static final class RecordingEgress implements PluginEgress {
        private final PluginEgress delegate;
        final List<PluginEgressRequest> requests = new CopyOnWriteArrayList<>();

        RecordingEgress(PluginEgress delegate) {
            this.delegate = delegate;
        }

        @Override
        public Flux<PluginWireEvent> exchange(PluginEgressRequest request) {
            requests.add(request);
            if (delegate == null) {
                return Flux.error(new PluginEgressException("The request did not reach the remote server.", false,
                    new java.net.ConnectException("refused by the test")));
            }
            return delegate.exchange(request);
        }
    }

    final Path directory;
    final Path dataDir;
    final ObjectMapper mapper = JacksonConfig.newMapper();
    final RecordingLogs logs = new RecordingLogs();
    final PluginUpstreamHub hub = new PluginUpstreamHub();
    final CountingRegistry registry = new CountingRegistry(hub);
    final AdminSessionService sessions = new AdminSessionService(new ProxyProperties());
    final FakeHostAdmin admin;
    final FakeTencent tencent;
    /** What the store was told to audit, which is host-side text a plugin command may end up in. */
    /** The rows of the audit; {@code audit.flush()} writes what was collected. */
    final List<PluginAuditEntry> audits;
    final PluginAudit audit;
    /** Every reply of a panel command, as the console would have received it. */
    final List<String> replies = new CopyOnWriteArrayList<>();
    final AtomicBoolean developerMode = new AtomicBoolean(true);
    final Map<String, PluginStore.Installed> installed = new ConcurrentHashMap<>();
    private final ConnectionProvider pool = ConnectionProvider.builder("workbuddy-it").maxConnections(64).build();
    final PluginEgressService egressService;
    /** What the plugin gets as {@code PluginEgress}: the real service, unless a test puts something else in front of it. */
    volatile PluginEgress egress;
    final PluginUpstreamTransport transport;
    /** A web client with the real transport in front: what the host's upstream clients are given. */
    final WebClient hostClient;
    final OpenAiUpstreamClient openAi;
    final PluginRuntime runtime;
    final PluginModuleSettingsService console;

    WorkBuddyRig(Path directory) throws IOException {
        this(directory, Duration.ofSeconds(60));
    }

    /**
     * @param transportTimeout the longest silence the host tolerates from a plugin that is answering, as
     *     {@code STARRY_REQUEST_TIMEOUT} sets it
     */
    WorkBuddyRig(Path directory, Duration transportTimeout) throws IOException {
        this(directory, transportTimeout, Duration.ofMinutes(2));
    }

    /**
     * @param upstreamResponseTimeout how long the shared upstream client waits for the answer of a server once the request is written
     *     ({@code ProxyProperties.requestTimeout} sets it in the host)
     */
    WorkBuddyRig(Path directory, Duration transportTimeout, Duration upstreamResponseTimeout) throws IOException {
        this.directory = directory;
        this.dataDir = directory.toAbsolutePath().normalize().resolve("data").resolve(ID);
        this.admin = new FakeHostAdmin(mapper, sessions);
        this.tencent = new FakeTencent();

        // The shared upstream client, as HttpClientConfig builds it (the account egress filter is a no-op for an account that has
        // no proxy channel, which is every account here); the response timeout is long, the host's is the transport's own.
        HttpClient httpClient = HttpClient.create(pool).compress(true).responseTimeout(upstreamResponseTimeout)
            .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000);
        WebClient upstreamClient = WebClient.builder().clientConnector(new ReactorClientHttpConnector(httpClient))
            .exchangeStrategies(ProductionWebClients.strategies()).build();
        ProxyAccountRepository accounts = mock(ProxyAccountRepository.class);
        when(accounts.findByAccountId(anyString())).thenAnswer(invocation -> {
            ProxyAccountEntity account = new ProxyAccountEntity();
            account.setAccountId(invocation.getArgument(0));
            account.setProvider(VENDOR);
            account.setBaseUrl("plugin://" + ID + "/" + invocation.getArgument(0) + "/v1");
            return Mono.just(account);
        });
        this.egressService = new PluginEgressService(upstreamClient, accounts);
        this.egress = egressService;
        this.transport = new PluginUpstreamTransport(hub, ProductionWebClients.strategies(), transportTimeout);
        this.hostClient = ProductionWebClients.builder().filter(transport.filter()).build();
        this.openAi = new OpenAiUpstreamClient(mapper, hostClient, mock(AccountTokenRefreshService.class));

        PluginStore store = mock(PluginStore.class);
        when(store.security()).thenAnswer(i -> Mono.fromSupplier(() -> new PluginStore.SecurityState(
            developerMode.get(), null, null, null, null, null, null, null, false, 0, null)));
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
        when(store.remove(anyString())).thenAnswer(i -> Mono.fromRunnable(() -> installed.remove(i.getArgument(0, String.class))));
        this.audits = PluginTestSupport.collectRows(store);
        this.audit = PluginTestSupport.audit(store, logs);

        AdminUserRepository users = mock(AdminUserRepository.class);
        AdminUserEntity root = new AdminUserEntity();
        root.setUserId("root");
        root.setUsername("admin");
        root.setEnabled(true);
        root.setRole("ADMIN");
        root.setFirstLogin(false);
        when(users.findApplicationRoot()).thenReturn(Mono.just(root));

        ApplicationContext host = mock(ApplicationContext.class);
        when(host.getBean(PluginUpstreamRegistry.class)).thenReturn(registry);
        when(host.getBean(PluginUpstreamHub.class)).thenReturn(hub);
        when(host.getBean(PluginEgress.class)).thenAnswer(i -> egress);
        when(host.getBean(AdminSessionService.class)).thenReturn(sessions);
        when(host.getBean(AdminUserRepository.class)).thenReturn(users);
        when(host.getBeansOfType(PluginUpstreamRegistry.class)).thenReturn(Map.of("registry", registry));
        when(host.getBeansOfType(PluginUpstreamHub.class)).thenReturn(Map.of("hub", hub));
        when(host.getEnvironment()).thenReturn(new MockEnvironment());

        this.runtime = new PluginRuntime(store, logs, audit, PluginTestSupport.routes(), host, mapper, SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(),
            directory.toString(), false, Duration.ofSeconds(60), Duration.ofSeconds(2));
        // Where the plugin context finds the administration API: the address of the server that has just come up.
        WebServerApplicationContext webContext = mock(WebServerApplicationContext.class);
        WebServer webServer = mock(WebServer.class);
        when(webServer.getPort()).thenReturn(admin.port());
        when(webContext.getServerNamespace()).thenReturn(null);
        WebServerInitializedEvent ready = mock(WebServerInitializedEvent.class);
        when(ready.getApplicationContext()).thenReturn(webContext);
        when(ready.getWebServer()).thenReturn(webServer);
        runtime.serverReady(ready);

        this.console = new PluginModuleSettingsService(runtime, mapper, mock(ModelCatalogProvider.class));
    }

    @Override
    public void close() {
        try {
            runtime.shutdown();
        } finally {
            tencent.close();
            admin.close();
            pool.dispose();
        }
    }

    // ------------------------------------------------------------------ lifecycle

    void install() throws IOException {
        runtime.install(upload(), PluginTestSupport.call()).block();
    }

    void start() {
        runtime.action(ID, "start", PluginTestSupport.call()).block();
    }

    void stop() {
        runtime.action(ID, "stop", PluginTestSupport.call()).block();
    }

    String state() {
        return runtime.list().block().stream().filter(plugin -> plugin.id().equals(ID)).findFirst().orElseThrow().state();
    }

    /** The operator's file: where the plugin sends its requests, written before the plugin starts and read when it does. */
    void writeOverrides(String json) throws IOException {
        Files.createDirectories(dataDir);
        Files.writeString(dataDir.resolve("overrides.json"), json, StandardCharsets.UTF_8);
    }

    /** Every host of the plugin is the fake service. */
    void pointAtTheFakeService() throws IOException {
        String base = tencent.base();
        writeOverrides("{\"apiBase\":{\"cn\":\"" + base + "\",\"global\":\"" + base + "\"},\"authBase\":{\"cn\":\"" + base
            + "\",\"intl\":\"" + base + "\",\"workbuddy\":\"" + base + "\"}}");
    }

    /** Installs the plugin, points it at the fake service and starts it. */
    void installAndStart() throws IOException {
        install();
        pointAtTheFakeService();
        start();
    }

    private FilePart upload() throws IOException {
        FilePart file = mock(FilePart.class);
        when(file.filename()).thenReturn("starry-workbuddy-plugin.jar");
        byte[] bytes = Files.readAllBytes(JAR);
        when(file.content()).thenAnswer(i -> Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));
        when(file.delete()).thenReturn(Mono.empty());
        return file;
    }

    // ------------------------------------------------------------------ the console

    /** A command of the plugin's panel, through the rpc the console uses: the commands the plugin declared and no others. */
    JsonNode panel(String command, String json) {
        PluginDtos.DebugResult result = console.rpc(ID, new PluginDtos.ModuleRpc(command, json), PluginTestSupport.call()).block(Duration.ofSeconds(90));
        replies.add(result.json());
        return mapper.readTree(result.json());
    }

    JsonNode panel(String command) {
        return panel(command, "{}");
    }

    JsonNode panelState() {
        return panel("panel.state");
    }

    JsonNode accountOnPanel(String accountId) {
        for (JsonNode account : panelState().path("accounts")) {
            if (account.path("accountId").asString("").equals(accountId)) {
                return account;
            }
        }
        return null;
    }

    /** The whole browser login of the panel for somebody with an account at the service: the host account id. */
    String login(FakeTencent.Identity who) {
        Instant before = Instant.now();
        JsonNode started = panel("login.start", "{\"site\":\"cn\"}");
        assertThat(started.path("ok").asBoolean()).as(started.toString()).isTrue();
        String loginId = started.path("login").path("loginId").asString("");
        tencent.approve(who);
        JsonNode checked = panel("login.check", "{\"loginId\":\"" + loginId + "\"}");
        assertThat(checked.path("login").path("status").asString("")).as(checked.toString()).isEqualTo("done");
        String accountId = checked.path("login").path("accountId").asString("");
        awaitSynced(accountId, before);
        return accountId;
    }

    /** The model sync a login starts has finished and the account's catalog is known. */
    void awaitSynced(String accountId, Instant after) {
        await(Duration.ofSeconds(30), "the model sync after the login", () -> {
            JsonNode state = panelState();
            JsonNode models = state.path("models");
            if (models.path("lastSyncAt").isNull() || models.path("lastSyncAt").isMissingNode()) {
                return false;
            }
            Instant last = Instant.parse(models.path("lastSyncAt").asString(""));
            for (JsonNode account : state.path("accounts")) {
                if (account.path("accountId").asString("").equals(accountId)) {
                    return !last.isBefore(after) && models.path("lastSyncOk").asBoolean(false) && account.path("models").asInt(0) > 0;
                }
            }
            return false;
        });
    }

    // ------------------------------------------------------------------ the host's side of an account

    /** The host's own record of an account: what the pool holds and what the upstream client is given. */
    ProxyAccountEntity hostAccount(String accountId) {
        var stored = admin.account(accountId);
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId(accountId);
        account.setProvider(stored.path("provider").asString(""));
        account.setAuthMethod(stored.path("authMethod").asString(""));
        account.setBaseUrl(stored.path("baseUrl").asString(""));
        account.setUpstreamAccountId(stored.path("upstreamAccountId").asString(""));
        account.setRegion(stored.path("region").asString(""));
        account.setAccessToken(admin.placeholderOf(accountId));
        account.setEnabled(true);
        return account;
    }

    /** A chat request as the host passes it to the upstream client. */
    ObjectNode chatRequest(String model, String user) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.putArray("messages").addObject().put("role", "user").put("content", user);
        return body;
    }

    /** The URL the host gives the web client for the chat of an account. */
    static URI chatUrl(String accountId) {
        return URI.create("plugin://" + ID + "/" + accountId + "/v1/chat/completions");
    }

    // ------------------------------------------------------------------ waiting

    static void await(Duration within, String what, BooleanSupplier condition) {
        long end = System.nanoTime() + within.toNanos();
        while (true) {
            if (condition.getAsBoolean()) {
                return;
            }
            if (System.nanoTime() > end) {
                throw new AssertionError("Gave up waiting for " + what + " after " + within.toSeconds() + " s");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for " + what);
            }
        }
    }

    /** The plugin's files under its data directory, with the credential files (which hold the real tokens) left out. */
    List<Path> dataFilesWithoutCredentials() throws IOException {
        if (!Files.isDirectory(dataDir)) {
            return List.of();
        }
        try (var walk = Files.walk(dataDir)) {
            return walk.filter(Files::isRegularFile).filter(path -> !dataDir.relativize(path).startsWith("accounts")).toList();
        }
    }
}
