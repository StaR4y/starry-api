package tech.starryapi.plugin;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import org.pf4j.JarPluginManager;
import org.pf4j.Plugin;
import org.pf4j.PluginFactory;
import org.pf4j.PluginRuntimeException;
import org.pf4j.PluginState;
import org.pf4j.PluginWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import tech.starryapi.admin.SystemMaintenanceTaskGate;
import tech.starryapi.common.ApiException;
import tech.starryapi.plugin.sdk.PluginContext;
import tech.starryapi.plugin.sdk.StarryPlugin;
import tools.jackson.databind.ObjectMapper;

@Service
public class PluginRuntime implements SmartLifecycle {
    private static final Duration DB_TIMEOUT = Duration.ofSeconds(15);
    /** How long the plugins may take to stop, all together, when the service does. */
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(10);
    /** Panel commands that may be running or waiting at once. */
    private static final int MODULE_CALL_LIMIT = 8;
    private static final String TIMEOUT = "OPERATION_TIMEOUT";
    /** The code of the answer to a call whose operation took too long or was cancelled. */
    static final String TIMEOUT_CODE = "PLUGIN_OPERATION_TIMEOUT";
    /** The code of the answer to a call whose operation was given up before its turn had come: nothing of it has run. */
    static final String BUSY_CODE = "PLUGIN_BUSY";
    private final PluginStore store;
    private final PluginLogs logs;
    private final PluginAudit audit;
    private final PluginApiRoutes routes;
    private final ApplicationContext host;
    private final ObjectMapper json;
    private final SystemMaintenanceTaskGate maintenance;
    private final Path root;
    private final boolean runtimeDisabled;
    private final JarPluginManager manager;
    private final Scheduler operations = Schedulers.newBoundedElastic(1, 32, "plugin-lifecycle");
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Map<String, String> errors = new ConcurrentHashMap<>();
    private final Map<String, PluginHostContext> contexts = new ConcurrentHashMap<>();
    /** What each running plugin declares in its own JAR. */
    private final Map<String, Declaration> declarations = new ConcurrentHashMap<>();
    private final Map<String, PluginDtos.RestartReason> restartReasons = new ConcurrentHashMap<>();
    private final ThreadLocal<Execution> execution = new ThreadLocal<>();
    /**
     * The plugins that start with the service and are just being started, or reloaded. The database says of them that they do not,
     * so that one that takes the process down does not do so at every start; see {@link #shutdown} for a service that is stopped then.
     */
    private final Set<String> starting = ConcurrentHashMap.newKeySet();
    /** Panel commands in flight (running or queued); see {@link #moduleCall}. */
    private final AtomicInteger moduleCalls = new AtomicInteger();
    /** How long an operation may wait for its turn, and then how long it may take. */
    private final Duration operationTimeout;
    private final Duration cleanupGrace;
    private final AtomicBoolean shutdown = new AtomicBoolean();
    private volatile boolean serving;
    private volatile URI base = URI.create("http://127.0.0.1:8080/");

    @Autowired
    public PluginRuntime(PluginStore store, PluginLogs logs, PluginAudit audit, PluginApiRoutes routes,
                         ApplicationContext host, ObjectMapper json, SystemMaintenanceTaskGate maintenance,
                         @Value("${starry.plugins.directory:./data/plugins}") String directory,
                         @Value("${starry.plugins.disabled:false}") boolean runtimeDisabled) {
        this(store, logs, audit, routes, host, json, maintenance, directory, runtimeDisabled, Duration.ofSeconds(60),
            Duration.ofSeconds(2));
    }

    PluginRuntime(PluginStore store, PluginLogs logs, PluginAudit audit, PluginApiRoutes routes, ApplicationContext host,
                  ObjectMapper json, SystemMaintenanceTaskGate maintenance, String directory, boolean runtimeDisabled,
                  Duration operationTimeout, Duration cleanupGrace) {
        this.store = store;
        this.logs = logs;
        this.audit = audit;
        this.routes = routes;
        this.host = host;
        this.json = json;
        this.maintenance = maintenance;
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.runtimeDisabled = runtimeDisabled;
        this.operationTimeout = operationTimeout;
        this.cleanupGrace = cleanupGrace;
        this.manager = new JarPluginManager(root.resolve("packages")) {
            @Override protected PluginFactory createPluginFactory() { return PluginRuntime::instantiate; }
        };
        manager.setSystemVersion("1.0.0");
    }

    /**
     * Creates the plugin. PF4J's own factory writes what a constructor throws to the server log, message included, and returns
     * nothing, so a plugin that fails there looks like a class of the wrong type. Here the exception is the reason.
     *
     * @throws PluginThrown when code of the plugin has run and failed; a class that is no plugin is refused before that
     */
    private static Plugin instantiate(PluginWrapper wrapper) {
        Constructor<?> constructor;
        try {
            Class<?> type = wrapper.getPluginClassLoader().loadClass(wrapper.getDescriptor().getPluginClass());
            if (!StarryPlugin.class.isAssignableFrom(type) || Modifier.isAbstract(type.getModifiers())) {
                throw PluginArchive.invalid("Plugin-Class 必须继承 StarryPlugin");
            }
            constructor = constructorOf(type);
        } catch (ReflectiveOperationException unusable) {
            throw notPublic();
        }
        try {
            return (Plugin) (constructor.getParameterCount() == 0 ? constructor.newInstance() : constructor.newInstance(wrapper));
        } catch (InvocationTargetException thrown) {
            throw new PluginThrown(thrown.getCause());
        } catch (LinkageError broken) {
            throw new PluginThrown(broken);
        } catch (ReflectiveOperationException unusable) {
            throw notPublic();
        }
    }

    private static Constructor<?> constructorOf(Class<?> type) throws NoSuchMethodException {
        try {
            return type.getConstructor(PluginWrapper.class);
        } catch (NoSuchMethodException none) {
            return type.getConstructor();
        }
    }

    private static ApiException notPublic() {
        return PluginArchive.invalid("Plugin-Class 无法创建：类和它的构造方法（参数为 PluginWrapper）都必须是 public");
    }

    @EventListener
    public void serverReady(WebServerInitializedEvent event) {
        if (event.getApplicationContext().getServerNamespace() != null) return;
        boolean ssl = host.getEnvironment().getProperty("server.ssl.enabled", Boolean.class, false);
        String address = host.getEnvironment().getProperty("server.address", "127.0.0.1");
        if (address.equals("0.0.0.0") || address.equals("::")) address = "127.0.0.1";
        if (address.contains(":")) address = "[" + address + "]";
        base = URI.create((ssl ? "https://" : "http://") + address + ":" + event.getWebServer().getPort() + "/");
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startup() {
        maintenance.whenOperational(() -> startPlugins().thenReturn(true))
            .switchIfEmpty(Mono.fromRunnable(() -> logs.host("", PluginContext.Level.WARN, "STARTUP_SKIPPED",
                "数据管理处于锁定状态，没有启动任何插件", Map.of())))
            .subscribe(ignored -> {}, failure -> report("", "STARTUP_FAILED", Map.of(), failure));
    }

    /** Each in an operation of its own: one that hangs uses up its own time, and the others still get theirs. */
    private Mono<Void> startPlugins() {
        return operation("", "STARTUP", () -> runtimeDisabled || !store.security().block(DB_TIMEOUT).enabled() ? List.<String>of()
            : store.installed().filter(PluginStore.Installed::autoStart).map(PluginStore.Installed::id).collectList().block(DB_TIMEOUT))
            .flatMapIterable(ids -> ids).concatMap(id -> Mono.defer(() -> shutdown.get() ? Mono.empty() : startWithService(id))).then();
    }

    private Mono<Boolean> startWithService(String id) {
        return operation(id, "START", () -> {
            // As it is now: since the list was read, others have had their turn.
            var plugin = store.installed().filter(p -> p.id().equals(id) && p.autoStart()).next().block(DB_TIMEOUT);
            if (plugin == null) return false;
            starting.add(id);
            try { start(plugin, "service-start"); }
            catch (Throwable failure) { fail(id, "START_FAILED", failure); }
            finally { if (!shutdown.get()) starting.remove(id); }
            return true;
        }).onErrorResume(failure -> {
            // One that was cut off while it ran has its reason in the list already.
            if (!blocked(id) && !shutdown.get()) fail(id, "START_FAILED", failure);
            return Mono.just(false);
        });
    }

    public boolean disabled() { return runtimeDisabled; }
    public boolean restartRequired() { return !restartReasons.isEmpty(); }
    public List<PluginDtos.RestartReason> restartReasons() {
        return restartReasons.values().stream().sorted(java.util.Comparator.comparing(PluginDtos.RestartReason::at)).toList();
    }

    private boolean blocked(String id) { return restartReasons.values().stream().anyMatch(reason -> reason.pluginId().equals(id)); }

    private boolean running(String id) {
        var context = contexts.get(id);
        return "STARTED".equals(states.get(id)) && !blocked(id) && context != null && context.active();
    }

    /** The plugins that run, by id, with what they declare. */
    private Map<String, Declaration> running() {
        Map<String, Declaration> running = new TreeMap<>(declarations);
        running.keySet().removeIf(id -> !running(id));
        return running;
    }

    /**
     * @param settings what {@code web/settings.json} of the plugin says, or null when it has none that can be read
     * @param widget what {@code web/widget.json} says, or null
     */
    private record Declaration(Instant startedAt, PluginDtos.SettingSpec settings, WidgetSpec widget) {
        boolean hasPage() { return settings != null && settings.title() != null && !settings.title().isBlank(); }
    }

    private record WidgetSpec(String title, String image, String script) {
    }

    /** Reads what the plugin declares, once for each start: the JAR of a plugin that runs does not change. */
    private Declaration load(String id) {
        var settings = declared(id, "web/settings.json", PluginDtos.SettingSpec.class, "SETTINGS_INVALID");
        var widget = declared(id, "web/widget.json", WidgetSpec.class, "WIDGET_INVALID");
        if (widget != null && (widget.image() == null || PluginWebAssets.classpathResource(widget.image()) == null)) {
            logs.host(id, PluginContext.Level.WARN, "WIDGET_INVALID", "image 没有填写，或不是 web/ 下的文件",
                Map.of("file", "web/widget.json"));
            widget = null;
        }
        return new Declaration(Instant.now(), settings, widget);
    }

    private <T> T declared(String id, String file, Class<T> type, String event) {
        try {
            byte[] content = ownFile(id, file);
            return content == null ? null : json.readValue(content, type);
        } catch (tools.jackson.core.JacksonException failure) {
            // The file is part of the plugin's JAR, and what is wrong with it is what its author needs to know.
            var at = failure.getLocation();
            logs.host(id, PluginContext.Level.WARN, event, failure.getOriginalMessage(), at == null ? Map.of("file", file)
                : Map.of("file", file, "line", at.getLineNr(), "column", at.getColumnNr()));
        } catch (Exception failure) {
            logs.failure(id, event, Map.of("file", file), failure);
        }
        return null;
    }

    /** A file of the plugin's own JAR, or null. The plugin's class loader would go on to look in this service's. */
    private byte[] ownFile(String id, String name) throws IOException {
        var wrapper = manager.getPlugin(id);
        if (wrapper == null || !(wrapper.getPluginClassLoader() instanceof URLClassLoader own)) return null;
        URL file = own.findResource(name);
        if (file == null) return null;
        // A JAR opened for this alone and closed after it. One from the cache of the JDK stays open when the plugin is gone, and is
        // closed under this reader when the plugin is stopped meanwhile.
        var connection = file.openConnection();
        connection.setUseCaches(false);
        try (var stream = connection.getInputStream()) {
            return stream.readAllBytes();
        }
    }

    public List<PluginDtos.Widget> widgets() {
        List<PluginDtos.Widget> widgets = new ArrayList<>();
        running().forEach((id, plugin) -> {
            WidgetSpec spec = plugin.widget();
            if (spec == null) {
                return;
            }
            String title = spec.title() == null || spec.title().isBlank() ? id : spec.title().trim();
            String scriptUrl = null;
            if (spec.script() != null && !spec.script().isBlank()
                && PluginWebAssets.classpathResource(spec.script()) != null) {
                scriptUrl = "/plugin-assets/" + id + "/" + spec.script().replaceFirst("^/+", "");
            }
            widgets.add(new PluginDtos.Widget(
                id,
                title,
                "/plugin-assets/" + id + "/" + spec.image().replaceFirst("^/+", ""),
                scriptUrl
            ));
        });
        return List.copyOf(widgets);
    }

    public Resource widgetAsset(String pluginId, String relativePath) {
        if (!running(pluginId)) {
            return null;
        }
        String resource = PluginWebAssets.classpathResource(relativePath);
        try {
            byte[] content = resource == null ? null : ownFile(pluginId, resource);
            return content == null ? null : new ByteArrayResource(content);
        } catch (IOException | RuntimeException unreadable) {
            // The plugin is being stopped, and its JAR closed.
            return null;
        }
    }

    public List<PluginDtos.SettingPage> settingPages() {
        List<PluginDtos.SettingPage> pages = new ArrayList<>();
        running().forEach((id, plugin) -> {
            if (!plugin.hasPage()) {
                return;
            }
            PluginDtos.SettingSpec spec = plugin.settings();
            String group = spec.group() == null || spec.group().isBlank() ? "内容与界面" : spec.group().trim();
            pages.add(new PluginDtos.SettingPage(id, spec.title().trim(), group));
        });
        return List.copyOf(pages);
    }

    public PluginDtos.SettingSpec settingSpec(String pluginId) {
        Declaration plugin = declarations.get(pluginId);
        return plugin == null ? null : plugin.settings();
    }

    public boolean moduleSettingsAvailable(String pluginId) {
        return running(pluginId) && settingSpec(pluginId) != null;
    }

    /** What a running plugin adds to the service, by the names of {@link PluginDtos.PluginInfo#provides}. */
    private List<String> provides(String id) {
        Declaration plugin = declarations.get(id);
        if (plugin == null || !running(id)) return List.of();
        List<String> provides = new ArrayList<>();
        if (plugin.hasPage()) provides.add("SETTINGS_PAGE");
        if (plugin.settings() != null) {
            var rpc = plugin.settings().rpc();
            if (!rpc.read().isEmpty() || !rpc.write().isEmpty()) provides.add("PANEL_COMMANDS");
            if (plugin.settings().assistant()) provides.add("ASSISTANT");
        }
        if (plugin.widget() != null) provides.add("WIDGET");
        var context = contexts.get(id);
        if (context != null) provides.addAll(context.provides());
        return provides;
    }

    public Mono<String> assistantConfigJson() {
        for (var entry : running().entrySet()) {
            PluginDtos.SettingSpec spec = entry.getValue().settings();
            if (spec == null || !spec.assistant()) {
                continue;
            }
            String id = entry.getKey();
            return store.installed()
                .filter(plugin -> plugin.id().equals(id))
                .next()
                .map(plugin -> plugin.config() == null || plugin.config().isBlank() ? "{}" : plugin.config());
        }
        return Mono.empty();
    }

    /**
     * Changes the configuration from the plugin's settings page. {@code change} gets the stored configuration and gives the new one,
     * or the same when there is nothing to change; it runs where nothing else can change the configuration in between.
     *
     * @return the configuration as it is stored now
     */
    public Mono<String> saveModuleConfig(String id, UnaryOperator<String> change) {
        return operation(id, "SAVE_SETTINGS", () -> {
            var plugin = find(id);
            if (!moduleSettingsAvailable(id)) {
                throw PluginArchive.invalid("请先启动提供设置页的插件");
            }
            String value = change.apply(plugin.config());
            if (value != null && value.equals(plugin.config())) return value;
            validateJson(value, true);
            store.config(id, value).block(DB_TIMEOUT);
            logs.host(id, PluginContext.Level.INFO, "CONFIGURED", "", Map.of("by", "settings-page"));
            return value;
        });
    }

    public Mono<List<PluginDtos.PluginInfo>> list() {
        return store.installed().map(p -> {
            Declaration current = running(p.id()) ? declarations.get(p.id()) : null;
            return new PluginDtos.PluginInfo(p.id(), p.version(), p.provider(), p.description(), p.sha256(), p.size(), p.autoStart(),
                blocked(p.id()) ? "RESTART_REQUIRED" : states.getOrDefault(p.id(), "STOPPED"), errors.getOrDefault(p.id(), ""),
                p.installedAt(), current == null ? null : current.startedAt(), provides(p.id()));
        }).collectList();
    }

    public Mono<Void> requireMode() {
        return store.security().flatMap(state -> state.enabled() && !runtimeDisabled ? Mono.empty()
            : Mono.error(PluginSecurityService.error(HttpStatus.FORBIDDEN, "PLUGIN_DEVELOPER_MODE_REQUIRED",
                runtimeDisabled ? "插件已被启动配置强制禁用" : "请先完成双重验证并开启开发者模式")));
    }

    /** @param call the call of the management API this is for; it is told which plugin was in the file */
    public Mono<Void> install(FilePart file, PluginApiCall call) {
        call.note("file", file.filename());
        if (file.filename() == null || !file.filename().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")) {
            return Mono.error(PluginArchive.invalid("仅支持普通 .jar 插件包"));
        }
        return requireMode().then(Mono.usingWhen(
            Mono.fromCallable(() -> Files.createTempFile("starry-plugin-", ".jar")).subscribeOn(Schedulers.boundedElastic()),
            path -> {
                AtomicLong size = new AtomicLong();
                var content = file.content().<DataBuffer>handle((buffer, sink) -> {
                    if (size.addAndGet(buffer.readableByteCount()) > PluginArchive.MAX_BYTES) {
                        DataBufferUtils.release(buffer);
                        sink.error(PluginArchive.invalid("插件包不能超过 32 MiB"));
                    } else sink.next(buffer);
                }).doOnDiscard(DataBuffer.class, DataBufferUtils::release);
                return DataBufferUtils.write(content, path).then(operation("", "INSTALL", () -> {
                    requireMode().block(DB_TIMEOUT);
                    String id = "";
                    try {
                        var plugin = PluginArchive.inspect(path);
                        id = plugin.id();
                        call.plugin(id);
                        call.note("version", plugin.version()).note("sha256", plugin.sha256());
                        requireReloadable(id);
                        List<PluginStore.Installed> installed = store.installed().collectList().block(DB_TIMEOUT);
                        var previous = installed.stream().filter(p -> p.id().equals(plugin.id())).findFirst();
                        if (previous.isEmpty() && installed.size() >= 100) throw PluginArchive.invalid("最多安装 100 个插件");
                        previous.ifPresent(old -> call.note("replaces", old.version()));
                        if (previous.isPresent()) stop(plugin.id());
                        Path target = artifact(plugin);
                        Files.createDirectories(target.getParent());
                        Path staged = Files.createTempFile(target.getParent(), ".install-", ".tmp");
                        try {
                            Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING);
                            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                        } finally { Files.deleteIfExists(staged); }
                        checkExecution();
                        store.save(plugin).block(DB_TIMEOUT);
                        if (previous.isPresent() && !previous.get().sha256().equals(plugin.sha256())) Files.deleteIfExists(artifact(previous.get()));
                        states.put(id, "STOPPED");
                        errors.remove(id);
                        logs.host(id, PluginContext.Level.INFO, "INSTALLED", "", Map.of("version", plugin.version(),
                            "sha256", plugin.sha256(), "size_bytes", plugin.size()));
                        return true;
                    } catch (Throwable failure) {
                        fail(id, "INSTALL_FAILED", failure);
                        throw publicFailure(failure);
                    }
                })).then();
            }, path -> Mono.fromRunnable(() -> {
                try { Files.deleteIfExists(path); } catch (Exception ignored) { }
            }).subscribeOn(Schedulers.boundedElastic()).then()
        )).doFinally(signal -> file.delete().subscribe(ignored -> {}, ignored -> {}));
    }

    /** @param call the call of the management API this is for; it is told which build of the plugin it was about */
    public Mono<Void> action(String id, String action, PluginApiCall call) {
        if (!List.of("start", "stop", "reload", "remove").contains(action)) return Mono.error(PluginArchive.invalid("未知插件操作"));
        String name = action.toUpperCase(java.util.Locale.ROOT);
        return operation(id, name, () -> {
            requireMode().block(DB_TIMEOUT);
            var plugin = find(id);
            call.note("version", plugin.version()).note("sha256", plugin.sha256());
            try {
                switch (action) {
                    case "start" -> start(plugin, "api");
                    case "stop" -> stop(id);
                    case "reload" -> {
                        requireReloadable(id);
                        if (plugin.autoStart()) starting.add(id);
                        try { stop(id); start(find(id), "api"); }
                        finally { if (!shutdown.get()) starting.remove(id); }
                    }
                    case "remove" -> {
                        stop(id);
                        store.remove(id).block(DB_TIMEOUT);
                        Files.deleteIfExists(artifact(plugin));
                        states.remove(id);
                        errors.remove(id);
                        logs.host(id, PluginContext.Level.INFO, "REMOVED", "", Map.of("version", plugin.version(), "data", "kept"));
                    }
                    default -> throw PluginArchive.invalid("未知插件操作");
                }
                return true;
            } catch (Throwable failure) {
                fail(id, name + "_FAILED", failure);
                throw publicFailure(failure);
            }
        }).then();
    }

    /** @param trigger what started it: the management API, or the start of the service */
    private void start(PluginStore.Installed plugin, String trigger) throws Exception {
        long begin = System.nanoTime();
        requireReloadable(plugin.id());
        checkExecution();
        requireMode().block(DB_TIMEOUT);
        if ("STARTED".equals(states.get(plugin.id()))) return;
        var before = contexts.get(plugin.id());
        // Developer mode was turned off and on again while the plugin still waited to be stopped.
        if (before != null && !before.active()) halt(plugin.id(), "developer-mode-off");
        Path path = artifact(plugin);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !plugin.sha256().equals(PluginArchive.digest(path))) {
            throw PluginArchive.invalid("插件文件缺失或 SHA-256 已改变，请重新上传");
        }
        store.autoStart(plugin.id(), false).block(DB_TIMEOUT);
        states.put(plugin.id(), "STARTING");
        boolean startInvoked = false;
        try {
            if (manager.getPlugin(plugin.id()) != null) throw new IllegalStateException("Previous plugin load was not released");
            track(plugin.id(), "LOAD");
            checkExecution();
            String loaded = manager.loadPlugin(path);
            if (!plugin.id().equals(loaded)) throw PluginArchive.invalid("插件身份与安装记录不一致");
            if (manager.getPlugin(loaded).getPluginState() == PluginState.DISABLED) {
                throw PluginArchive.invalid("插件的 Plugin-Requires 与宿主的插件系统版本 " + manager.getSystemVersion() + " 不符");
            }
            var starry = (StarryPlugin) manager.getPlugin(plugin.id()).getPlugin();
            Path data = root.resolve("data").resolve(plugin.id());
            Files.createDirectories(data);
            var context = new PluginHostContext(plugin, host, store, logs, new PluginApiObserver(plugin.id(), audit, logs, routes),
                data, base, json);
            contexts.put(plugin.id(), context);
            starry.initialize(context);
            checkExecution();
            requireMode().block(DB_TIMEOUT);
            track(plugin.id(), "START");
            checkExecution();
            startInvoked = true;
            if (byPlugin(() -> manager.startPlugin(plugin.id())) != PluginState.STARTED) {
                // PF4J swallows the plugin's exception into the wrapper. It is the reason, so it is what is reported.
                Throwable swallowed = manager.getPlugin(plugin.id()).getFailedException();
                throw swallowed == null ? PluginArchive.invalid("插件未能启动") : new PluginThrown(swallowed);
            }
            checkExecution();
            requireReloadable(plugin.id());
            // In this order: it is written only while developer mode is on, and when that was turned off meanwhile this ends here.
            store.autoStart(plugin.id(), true).block(DB_TIMEOUT);
            requireMode().block(DB_TIMEOUT);
            declarations.put(plugin.id(), load(plugin.id()));
            checkExecution();
            var current = execution.get();
            synchronized (current) {
                checkExecution();
                states.put(plugin.id(), "STARTED");
            }
            errors.remove(plugin.id());
            logs.host(plugin.id(), PluginContext.Level.INFO, "STARTED", "", Map.of("version", plugin.version(), "sha256", plugin.sha256(),
                "trigger", trigger, "duration_ms", (System.nanoTime() - begin) / 1_000_000));
            safePoint();
        } catch (Throwable failure) {
            if (failure instanceof PluginThrown && !contexts.containsKey(plugin.id())) {
                restart(plugin.id(), "START", "INITIALIZATION_FAILED", "插件构造或初始化失败，无法确认其自行创建的资源已释放");
            }
            tearDown(plugin.id(), startInvoked);
            if (!shutdown.get()) writeLater(store.autoStart(plugin.id(), false));
            // The caller reports it, and says in the list of plugins why.
            throw publicFailure(failure);
        }
    }

    /** Runs code of the plugin: whatever it throws comes out as {@link PluginThrown}, and is not taken for the host's own. */
    private static <T> T byPlugin(Callable<T> code) {
        try { return code.call(); }
        catch (Throwable thrown) { throw new PluginThrown(thrown); }
    }

    private void stop(String id) {
        store.autoStart(id, false).block(DB_TIMEOUT);
        halt(id, "api");
    }

    /**
     * Stops a plugin of which the database already says that it is not to be started with the service.
     *
     * @param trigger what stopped it: the management API, or that developer mode was turned off
     */
    private void halt(String id, String trigger) {
        checkExecution();
        long begin = System.nanoTime();
        states.put(id, "STOPPING");
        boolean wasLoaded = contexts.containsKey(id);
        if (!tearDown(id, false)) throw restartError();
        checkExecution();
        states.put(id, "STOPPED");
        errors.remove(id);
        // Replacing or removing a plugin that does not run stops nothing.
        if (wasLoaded) logStopped(id, trigger, begin);
        safePoint();
    }

    private void logStopped(String id, String trigger, long begin) {
        logs.host(id, PluginContext.Level.INFO, "STOPPED", "", Map.of("trigger", trigger,
            "duration_ms", (System.nanoTime() - begin) / 1_000_000));
    }

    private boolean tearDown(String id, boolean partialStart) {
        declarations.remove(id);
        var context = contexts.get(id);
        var wrapper = manager.getPlugin(id);
        boolean clean = true;
        if (wrapper != null || context != null) track(id, "STOP");
        if (context != null) context.stopTasks();
        // The calls the plugin is serving end while it is still whole: cancelled before its stop callback has let go of what they
        // use (and without waiting for a stop callback that is slow), and given the grace of the plugin's own cleanup, counted from here.
        revokeUpstreams(id, false);
        long upstreamCallsDeadline = System.nanoTime() + cleanupGrace.toNanos();
        try {
            if (wrapper != null) stopCallback(wrapper, partialStart);
        } catch (Throwable failure) {
            clean = false;
            restart(id, "STOP", "STOP_FAILED", "停止回调失败（" + PluginThrown.nameOf(failure) + "）");
            logs.failure(id, "STOP_CALLBACK_FAILED", failure);
        }
        // A provider on the request path must not outlive its plugin, even when stop() failed. The plugin loses the SDK first, so that
        // a thread of its own can not put one there again.
        if (context != null) context.deactivate();
        revokePromptInjections(id);
        revokeUpstreams(id, true);
        if (context != null) track(id, "CLEANUP");
        try {
            if (context != null) {
                var report = context.cleanup(cleanupGrace);
                if (report.resourceFailures() > 0) restart(id, "CLEANUP", "RESOURCE_CLOSE_FAILED", "托管资源关闭失败：" + report.resourceFailures());
                if (report.pendingResources() > 0) restart(id, "CLEANUP", "RESOURCES_STILL_CLOSING", "仍有资源关闭回调未结束：" + report.pendingResources());
                if (!report.tasksTerminated()) restart(id, "CLEANUP", "TASKS_STILL_RUNNING", "托管任务在清理等待期内未退出");
                if (report.pendingRequests() > 0) restart(id, "CLEANUP", "REQUESTS_STILL_ACTIVE", "仍有 SDK 请求订阅未结束：" + report.pendingRequests());
                clean &= report.complete();
            }
        } catch (Throwable failure) {
            clean = false;
            restart(id, "CLEANUP", "CLEANUP_FAILED", "清理未完成（" + PluginThrown.nameOf(failure) + "）");
            logs.failure(id, "CLEANUP_FAILED", failure);
        } finally {
            if (context != null) context.cutOff();
        }
        if (clean && wrapper != null) {
            // A call the revocation cancelled may still be running the plugin's code: its classes are not unloaded under it.
            int running = awaitUpstreamCalls(id, upstreamCallsDeadline);
            if (running > 0) {
                clean = false;
                restart(id, "UNLOAD", "UPSTREAM_CALLS_STILL_ACTIVE", "仍有插件上游调用未结束，类加载器未卸载：" + running);
            }
        }
        if (clean && wrapper != null) {
            track(id, "UNLOAD");
            try {
                if (!manager.unloadPlugin(id)) throw new IllegalStateException("Plugin unload failed");
            } catch (Throwable failure) {
                clean = false;
                restart(id, "UNLOAD", "UNLOAD_FAILED", "类加载器卸载失败（" + PluginThrown.nameOf(failure) + "）");
                logs.failure(id, "UNLOAD_FAILED", failure);
            }
        }
        if (clean && context != null) contexts.remove(id, context);
        if (clean) safePoint();
        return clean;
    }

    private void stopCallback(PluginWrapper wrapper, boolean partialStart) {
        if (partialStart && wrapper.getPluginState() != PluginState.STARTED) {
            byPlugin(() -> {
                wrapper.getPlugin().stop();
                return null;
            });
            wrapper.setPluginState(PluginState.STOPPED);
            return;
        }
        PluginState stopped = byPlugin(() -> manager.stopPlugin(wrapper.getPluginId()));
        if (stopped == PluginState.FAILED || stopped == PluginState.STARTED) {
            throw wrapper.getFailedException() == null ? new IllegalStateException("Plugin stop failed")
                : new PluginThrown(wrapper.getFailedException());
        }
    }

    /** What is left to do about a plugin that could not be stopped: it loses what the host gave it, and no request passes through it. */
    private void cutOff(String id) {
        var context = contexts.get(id);
        if (context != null) context.cutOff();
        revokePromptInjections(id);
        revokeUpstreams(id, true);
    }

    private void revokePromptInjections(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            // The empty owner is where a plugin that registered without naming itself is filed: not ours to drop here.
            return;
        }
        try {
            for (var registry : host.getBeansOfType(tech.starryapi.proxy.PromptInjectionRegistry.class).values()) {
                registry.revoke(pluginId);
            }
        } catch (RuntimeException failure) {
            logs.failure(pluginId, "INJECTION_REVOKE_FAILED", failure);
        }
    }

    /**
     * How many calls into the plugin's upstream are still open once they have had until {@code deadline} (a {@link System#nanoTime}
     * value) to end: a plugin's classes are not unloaded under code that is still running.
     */
    private int awaitUpstreamCalls(String pluginId, long deadline) {
        if (pluginId == null || pluginId.isBlank()) {
            return 0;
        }
        int open = 0;
        try {
            for (var hub : host.getBeansOfType(PluginUpstreamHub.class).values()) {
                if (!hub.awaitNoCalls(pluginId, Duration.ofNanos(Math.max(0, deadline - System.nanoTime())))) {
                    open += Math.max(1, hub.callsInFlight(pluginId));
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Math.max(1, open);
        } catch (RuntimeException failure) {
            logs.failure(pluginId, "UPSTREAM_DRAIN_FAILED", failure);
        }
        return open;
    }

    /**
     * The accounts a plugin serves fail as an unavailable service from here on, rather than reach code that is being unloaded.
     * {@code afterStop} is whether the plugin's stop callback has run (or is given up on): the revocation before it takes away what
     * the running plugin registered, as it is meant to, and one after it that still finds something is a plugin that registered
     * during its stop, or one that is stuck, which the host logs as a warning.
     */
    private void revokeUpstreams(String pluginId, boolean afterStop) {
        if (pluginId == null || pluginId.isBlank()) {
            return;
        }
        try {
            for (var registry : host.getBeansOfType(tech.starryapi.proxy.PluginUpstreamRegistry.class).values()) {
                if (registry instanceof PluginUpstreamHub hub) {
                    hub.revoke(pluginId, afterStop);
                } else {
                    registry.revoke(pluginId);
                }
            }
        } catch (RuntimeException failure) {
            logs.failure(pluginId, "UPSTREAM_REVOKE_FAILED", failure);
        }
    }

    /**
     * Stops every plugin, once developer mode is off and the database has it that none is to be started. From here on no request
     * passes through a plugin, and none has the SDK; each keeps its outgoing requests until its stop callback has run, for what it
     * has to finish. Each is stopped in an operation of its own. One whose turn does not come in time, behind code that does not
     * return, loses the outgoing requests too, and is stopped when its turn comes, whether anybody still waits for that or not.
     *
     * @return the plugins that are not stopped by the time the caller has to be told
     */
    public Mono<List<String>> stopAll() {
        return Mono.defer(() -> {
            Map<String, PluginHostContext> loaded = new TreeMap<>(contexts);
            loaded.forEach((id, context) -> {
                context.deactivate();
                revokePromptInjections(id);
                revokeUpstreams(id, false);
                states.put(id, "STOPPING");
            });
            Set<String> left = new ConcurrentSkipListSet<>(loaded.keySet());
            Set<String> waiting = new ConcurrentSkipListSet<>(loaded.keySet());
            Sinks.Empty<Void> done = Sinks.empty();
            // On its own: what is left of it goes on when the caller has been told, or is gone.
            Flux.fromIterable(loaded.entrySet()).concatMap(plugin -> stopWithMode(plugin.getKey(), plugin.getValue(), waiting)
                    .doOnNext(stopped -> { if (stopped) left.remove(plugin.getKey()); }))
                .doFinally(signal -> done.tryEmitEmpty()).subscribe(ignored -> {}, failure -> report("", "STOP_FAILED", Map.of(), failure));
            // The time of one that hangs, and some for those behind it.
            return done.asMono().timeout(operationTimeout.plus(cleanupGrace.multipliedBy(5)), Mono.fromRunnable(() -> waiting.forEach(id -> {
                fail(id, "STOP_FAILED", busyError("前面的插件操作还没有结束，轮到它时才会停止"));
                cutOff(id);
            }))).then(Mono.fromSupplier(() -> List.copyOf(left)));
        });
    }

    /** @param waiting the plugins whose turn has not come; this one is taken out when its has */
    private Mono<Boolean> stopWithMode(String id, PluginHostContext context, Set<String> waiting) {
        return operation(id, "STOP", () -> {
            waiting.remove(id);
            // Not one that has been started anew: developer mode may have been turned on again while this waited.
            if (contexts.getOrDefault(id, context) == context) halt(id, "developer-mode-off");
            return true;
        }, false).onErrorResume(failure -> {
            fail(id, "STOP_FAILED", failure);
            cutOff(id);
            return Mono.just(false);
        });
    }

    public Mono<String> configuration(String id) {
        return store.installed().filter(p -> p.id().equals(id)).next().map(PluginStore.Installed::config)
            .switchIfEmpty(Mono.error(PluginArchive.invalid("插件不存在")));
    }

    /** @return the names of the settings that are different now */
    public Mono<List<String>> configure(String id, String value) {
        return operation(id, "CONFIGURE", () -> {
            requireMode().block(DB_TIMEOUT);
            var plugin = find(id);
            validateJson(value, true);
            store.config(id, value).block(DB_TIMEOUT);
            logs.host(id, PluginContext.Level.INFO, "CONFIGURED", "", Map.of("by", "raw-json"));
            return PluginConfig.changed(PluginConfig.read(json, plugin.config()), PluginConfig.read(json, value));
        });
    }

    public Mono<PluginDtos.DebugResult> debug(String id, PluginDtos.Debug input) {
        return operation(id, "DEBUG", () -> command(id, "DEBUG", input.command(), input.json(), "调试结果必须为 JSON，最大 64 KiB"));
    }

    /**
     * A command from the plugin's own console panel, run the way {@link #debug} runs one — on the serialized lifecycle
     * worker, under the same timeout, with the same size limits and the same restart-required guard — except that it is
     * open to any administrator. The plugin's own answers to a bad request travel in the JSON it returns; an exception it
     * throws is reported by class only.
     */
    public Mono<PluginDtos.DebugResult> moduleCall(String id, String command, String json) {
        return Mono.defer(() -> {
            // The lifecycle worker and its 32 queue slots are shared with every start, stop and reload. A panel is open in
            // several tabs of several administrators and repeats its calls on a timer, so it may not use them all up: past a
            // few calls in flight it is told to wait, and Root can still stop a plugin.
            if (moduleCalls.incrementAndGet() > MODULE_CALL_LIMIT) {
                moduleCalls.decrementAndGet();
                return Mono.error(PluginSecurityService.error(HttpStatus.TOO_MANY_REQUESTS, "PLUGIN_RPC_BUSY",
                    "面板请求太多，请稍后再试"));
            }
            return operation(id, "MODULE_RPC", () -> command(id, "MODULE_RPC", command, json, "面板结果必须为 JSON，最大 64 KiB"))
                .doFinally(signal -> moduleCalls.decrementAndGet());
        });
    }

    /** Runs {@link StarryPlugin#debug} of a running plugin; {@code kind} names it in the log when it fails. */
    private PluginDtos.DebugResult command(String id, String kind, String command, String input, String badResult) {
        requireMode().block(DB_TIMEOUT);
        find(id);
        requireReloadable(id);
        if (!running(id)) throw PluginArchive.invalid("请先启动插件");
        validateJson(input, false);
        long start = System.nanoTime();
        try {
            track(id, kind);
            checkExecution();
            String result = byPlugin(() -> ((StarryPlugin) manager.getPlugin(id).getPlugin()).debug(command, input));
            checkExecution();
            if (result == null || result.length() > 65536) throw PluginArchive.invalid(badResult);
            validateJson(result, false);
            safePoint();
            return new PluginDtos.DebugResult(result, (System.nanoTime() - start) / 1_000_000);
        } catch (Throwable failure) {
            if (failure instanceof PluginThrown thrown && notImplemented(thrown.getCause())) {
                safePoint();
                throw PluginSecurityService.error(HttpStatus.BAD_REQUEST, "PLUGIN_COMMAND_UNSUPPORTED", "插件没有实现这个命令");
            }
            report(id, kind + "_FAILED", Map.of("command", command), failure);
            throw publicFailure(failure);
        }
    }

    /** Whether it is the plugin SDK that says so: the plugin has no commands, or hands those it does not know to its base class. */
    private static boolean notImplemented(Throwable thrown) {
        if (!(thrown instanceof UnsupportedOperationException)) return false;
        var frames = thrown.getStackTrace();
        return frames.length > 0 && frames[0].getClassName().equals(StarryPlugin.class.getName());
    }

    private PluginStore.Installed find(String id) {
        return store.installed().filter(p -> p.id().equals(id)).next()
            .switchIfEmpty(Mono.error(PluginArchive.invalid("插件不存在"))).block(DB_TIMEOUT);
    }

    private void validateJson(String value, boolean object) {
        try {
            var parsed = value == null || value.length() > 65536
                || value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536 ? null
                : json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
            if (parsed == null || (object && !parsed.isObject())) throw PluginArchive.invalid("需要有效的 JSON，配置必须为对象，最大 64 KiB");
        } catch (tools.jackson.core.JacksonException failure) {
            throw PluginArchive.invalid("JSON 格式无效");
        }
    }

    private Path artifact(PluginStore.Installed plugin) {
        if (!plugin.id().matches("[a-z][a-z0-9-]{1,79}") || !plugin.sha256().matches("[a-f0-9]{64}")) {
            throw PluginArchive.invalid("插件安装记录无效");
        }
        return root.resolve("packages").resolve(plugin.id() + "-" + plugin.sha256() + ".jar");
    }

    private <T> Mono<T> operation(String id, String name, Callable<T> action) {
        return operation(id, name, action, true);
    }

    /**
     * Runs {@code action} on the one thread all operations share. The time it may take counts from its turn on: what it waited for
     * those before it says nothing about its plugin.
     *
     * @param givesUp whether it is given up, without having run, when its turn has not come after the time an operation may take
     */
    private <T> Mono<T> operation(String id, String name, Callable<T> action, boolean givesUp) {
        return Mono.defer(() -> {
            var current = new Execution(id, name);
            Sinks.One<Boolean> turn = Sinks.one();
            var work = Mono.fromCallable(() -> {
                synchronized (current) {
                    if (current.cancelled) return new Ended<T>(null, timeoutError());
                    current.started = true;
                }
                turn.tryEmitValue(true);
                execution.set(current);
                try { return new Ended<>(action.call(), null); }
                // Reactor takes some of these for the end of the process and tells nobody: the caller would wait for nothing.
                catch (Error failure) { return new Ended<T>(null, new PluginThrown(failure)); }
                catch (Exception failure) { return new Ended<T>(null, failure); }
                finally { current.finished = true; execution.remove(); }
            }).subscribeOn(operations);
            // Mark cancellation before the timeout operator interrupts the worker.
            Mono<Boolean> tooLate = cutAfter(givesUp ? Mono.just(true) : Mono.never(), current, true);
            Mono<Boolean> tooLong = cutAfter(turn.asMono(), current, false);
            return work.timeout(Mono.firstWithValue(tooLate, tooLong),
                    Mono.fromSupplier(() -> new Ended<T>(null, current.started ? timeoutError() : busyError(BUSY))))
                .doOnCancel(() -> expire(current, "OPERATION_CANCELLED", false))
                .onErrorMap(RejectedExecutionException.class, full -> busyError(BUSY))
                .flatMap(ended -> ended.failure() == null ? Mono.justOrEmpty(ended.value()) : Mono.error(ended.failure()));
        });
    }

    /**
     * How an operation ended. A failure is a value, too: when the operation was cut off nobody is left to take it, and Reactor would
     * write it to the server log, with the message and the frames of the plugin.
     */
    private record Ended<T>(T value, Throwable failure) {
    }

    /** Emits when the operation is cut off, the time it may take after {@code begin}; never when it has ended by then. */
    private Mono<Boolean> cutAfter(Mono<Boolean> begin, Execution current, boolean waiting) {
        return begin.then(Mono.delay(operationTimeout)).flatMap(ignored -> expire(current, TIMEOUT, waiting) ? Mono.just(true) : Mono.never());
    }

    /**
     * @param waiting whether to leave it alone when its turn has come
     * @return whether the operation is cut off by this
     */
    private boolean expire(Execution current, String code, boolean waiting) {
        boolean unsafe;
        String id;
        String phase;
        boolean started;
        synchronized (current) {
            if (current.finished || current.cancelled || waiting && current.started) return false;
            current.cancelled = true;
            unsafe = current.started && current.touched;
            id = current.id;
            phase = current.phase;
            started = current.started;
        }
        logs.host(id, PluginContext.Level.WARN, code, "", Map.of("operation", current.name, "phase", phase, "started", started));
        if (unsafe) {
            restart(id, phase, code,
                "插件操作" + (code.equals(TIMEOUT) ? "超时" : "被取消") + "，无法确认已执行代码完全停止");
            cutOff(id);
            writeLater(store.autoStart(id, false));
        }
        return true;
    }

    private void track(String id, String phase) {
        var current = execution.get();
        if (current != null) {
            synchronized (current) { current.id = id; current.phase = phase; current.touched = true; }
        }
    }

    private void safePoint() {
        var current = execution.get();
        if (current != null) {
            synchronized (current) { current.touched = false; }
        }
    }

    private void checkExecution() {
        var current = execution.get();
        if (current != null && current.cancelled) throw timeoutError();
    }

    private void requireReloadable(String id) { if (blocked(id)) throw restartError(); }

    private static ApiException restartError() {
        return PluginSecurityService.error(HttpStatus.CONFLICT, "PLUGIN_RESTART_REQUIRED", "插件清理状态异常，已阻止重新加载；请检查重启原因和运行日志");
    }

    private static ApiException timeoutError() {
        return PluginSecurityService.error(HttpStatus.SERVICE_UNAVAILABLE, TIMEOUT_CODE, "插件操作超时或已取消；请刷新状态查看是否需要重启");
    }

    private static final String BUSY = "前面的插件操作还没有结束，这次操作没有执行；请稍后再试";

    private static ApiException busyError(String message) {
        return PluginSecurityService.error(HttpStatus.SERVICE_UNAVAILABLE, BUSY_CODE, message);
    }

    private void restart(String id, String operation, String code, String detail) {
        var reason = new PluginDtos.RestartReason(id, operation, code, detail, Instant.now());
        if (restartReasons.putIfAbsent(id + ":" + code, reason) == null) {
            logs.host(id, PluginContext.Level.ERROR, "RESTART_REQUIRED", detail, Map.of("operation", operation, "code", code));
        }
        states.put(id, "FAILED");
        // A plugin that needs a restart may be stuck in its own code, and a stop that never returns never reaches the
        // cleanup that follows it: what it put on the request path must not outlive that.
        var context = contexts.get(id);
        if (context != null) context.deactivate();
        revokePromptInjections(id);
        revokeUpstreams(id, true);
    }

    private void writeLater(Mono<Void> write) {
        write.timeout(DB_TIMEOUT).subscribe(ignored -> {}, failure -> logs.failure("", "PLUGIN_STATE_WRITE_FAILED", failure));
    }

    private static final class Execution {
        private volatile String id;
        private final String name;
        private volatile String phase;
        private volatile boolean started;
        private volatile boolean finished;
        private volatile boolean cancelled;
        private volatile boolean touched;

        private Execution(String id, String name) {
            this.id = id; this.name = name; this.phase = name;
        }
    }

    /**
     * A lifecycle step that failed. The list of plugins then says why: with the host's own reason as it is, and for an exception of
     * the plugin with its class, since a plugin can put anything into a message.
     */
    private void fail(String id, String event, Throwable failure) {
        Throwable origin = origin(failure);
        // One that runs on did not fail because something could not be done with it: the caller is told, and the log.
        if (!id.isEmpty() && !running(id)) {
            states.put(id, "FAILED");
            errors.put(id, origin instanceof ApiException refusal ? refusal.getMessage() : PluginThrown.nameOf(origin));
        }
        report(id, event, Map.of(), origin);
    }

    private void report(String id, String event, Map<String, ?> fields, Throwable failure) {
        Throwable origin = origin(failure);
        if (!(origin instanceof ApiException refusal)) {
            logs.failure(id, event, fields, origin);
            return;
        }
        // The host's own reason: its text says all there is, and its frames are the host's.
        Map<String, Object> known = new java.util.LinkedHashMap<>(fields);
        known.put("code", refusal.getCode());
        logs.host(id, PluginContext.Level.ERROR, event, refusal.getMessage(), known);
    }

    /** What {@link #publicFailure} was made from, when it was, and without what Reactor puts around an exception. */
    private static Throwable origin(Throwable failure) {
        return Exceptions.unwrap(failure instanceof ApiException && failure.getCause() != null ? failure.getCause() : failure);
    }

    /** What the caller is told: a reason of the host's own as it is, and of anything else the class, and whose it is. */
    private static ApiException publicFailure(Throwable failure) {
        if (failure instanceof ApiException reason) return reason;
        Throwable origin = origin(failure);
        // A class that can not be loaded or linked is the plugin's, too, wherever it comes up.
        boolean plugins = origin instanceof PluginThrown || origin instanceof Error || origin instanceof PluginRuntimeException;
        var error = plugins ? PluginSecurityService.error(HttpStatus.BAD_REQUEST, "PLUGIN_OPERATION_FAILED",
                "插件操作失败（" + PluginThrown.nameOf(origin) + "），请检查插件兼容性与运行日志")
            : PluginSecurityService.error(HttpStatus.INTERNAL_SERVER_ERROR, "PLUGIN_HOST_FAILED",
                "宿主没能完成这次插件操作（" + PluginThrown.nameOf(origin) + "），请检查数据库、磁盘与运行日志");
        error.initCause(origin);
        return error;
    }

    // ---- the plugins stop with the service ----

    @Override public void start() { serving = true; }
    @Override public boolean isRunning() { return serving && !shutdown.get(); }
    @Override public void stop() { shutdown(); }
    /** The plugins do not stop because the context is set aside for a while. */
    @Override public boolean isPauseable() { return false; }

    /**
     * After the web server, so that the requests it still answers have their plugins, and before the connections of the service are
     * closed (phase 0), so that a plugin can finish what it has under way.
     */
    @Override public int getPhase() { return 1; }

    /** Runs once: at the end of the phase above, or, in a context that never got to run, when this is destroyed. */
    @PreDestroy
    public void shutdown() {
        if (!shutdown.compareAndSet(false, true)) return;
        contexts.values().forEach(PluginHostContext::deactivate);
        try {
            Mono.fromRunnable(() -> {
                for (var plugin : List.copyOf(manager.getPlugins())) {
                    long begin = System.nanoTime();
                    if (tearDown(plugin.getPluginId(), false)) logStopped(plugin.getPluginId(), "service-stop", begin);
                }
            }).subscribeOn(operations).timeout(SHUTDOWN_TIMEOUT).block();
        } catch (Exception failure) {
            logs.failure("", "SHUTDOWN_CLEANUP_INCOMPLETE", failure);
            contexts.values().forEach(PluginHostContext::cutOff);
        }
        operations.dispose();
        // What was being started when the service was told to stop has done nothing wrong: it starts with the service the next time.
        for (String id : starting) {
            try { store.autoStart(id, true).block(DB_TIMEOUT.dividedBy(3)); }
            catch (Exception failure) { logs.failure(id, "PLUGIN_STATE_WRITE_FAILED", failure); }
        }
    }
}
