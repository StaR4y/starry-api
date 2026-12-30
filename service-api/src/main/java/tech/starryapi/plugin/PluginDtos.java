package tech.starryapi.plugin;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class PluginDtos {
    private PluginDtos() {}

    /** @param apiVersion the manifest's Starry-Plugin-Api; @param sdkVersion the SDK this host implements */
    public record Status(boolean root, boolean developerMode, boolean runtimeDisabled,
                         boolean restartRequired, String rootEmail, String apiVersion,
                         List<PluginInfo> plugins, List<RestartReason> restartReasons, String sdkVersion) {}
    public record RestartReason(String pluginId, String operation, String code, String detail, Instant at) {}
    /**
     * @param error why the plugin failed, for people; empty when it did not
     * @param startedAt when the running plugin was started, null when it is not running
     * @param provides what the running plugin adds to the service: SETTINGS_PAGE, PANEL_COMMANDS, WIDGET, ASSISTANT, UPSTREAM,
     *     PROMPT_INJECTION
     */
    public record PluginInfo(String id, String version, String provider, String description,
                             String sha256, long size, boolean autoStart, String state,
                             String error, Instant installedAt, Instant startedAt, List<String> provides) {
        public PluginInfo {
            provides = provides == null ? List.of() : List.copyOf(provides);
        }
    }
    public record SendCode(@NotBlank @Size(max = 256) String password) {
        @Override public String toString() { return "SendCode[REDACTED]"; }
    }
    public record Challenge(String id, String email, Instant expiresAt, int resendAfterSeconds) {}
    /**
     * Turning on developer mode: Root's password and the emailed code, and the Plugin License and Use Agreement accepted
     * ({@code acceptRisk}), quoting the version, language and SHA-256 of the text that was shown (GET
     * /auth/legal-agreements/plugin).
     */
    public record Enable(@NotBlank @Size(max = 256) String password,
                         @NotBlank @Size(max = 64) String challengeId,
                         @NotBlank @Pattern(regexp = "[0-9]{6}") String code, boolean acceptRisk,
                         @Size(max = 16) String agreementVersion,
                         @Size(max = 16) String agreementLocale,
                         @Pattern(regexp = "[0-9a-fA-F]{64}") String agreementSha256) {
        @Override public String toString() { return "Enable[REDACTED]"; }
    }
    public record Configure(@NotBlank @Size(max = 65536) String json) {
        @Override public String toString() { return "Configure[REDACTED]"; }
    }
    public record Debug(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{1,64}") String command,
                        @NotBlank @Size(max = 65536) String json) {
        @Override public String toString() { return "Debug[REDACTED]"; }
    }
    public record DebugResult(String json, long durationMs) {}
    /**
     * One line of the plugin audit: a call at the host's API boundary, or several identical ones counted together.
     *
     * @param at when the call ended; the last one of several
     * @param actor who called: a user id, or {@code plugin:<id>}
     * @param action what kind of call it was, for example START or HTTP_REQUEST
     * @param outcome REQUESTED (written before a call runs; only listed when no result followed), SUCCEEDED, DENIED, FAILED,
     *     TIMEOUT or CANCELLED; rows of source LEGACY have others
     * @param detail what else is known, as {@code name=value} pairs; never configuration, bodies, queries or credentials
     * @param source MANAGEMENT for a call of the plugin management API, PLUGIN for a call a plugin made to the host API, LEGACY
     *     for a row written before the audit recorded API calls
     * @param callId shared by the row written before a call ran and the one with its result; null for calls counted together
     * @param operation the API that was called: a route such as {@code PUT /admin/accounts/{accountId}}, or an SDK method
     * @param target what it was called on: a path without its query, a host, a service type; {@code *} for many
     * @param status the HTTP status of the answer, null when there was none
     * @param calls how many calls the line stands for, from {@code firstAt} to {@code at}
     * @param durationMs how long they took together, {@code maxDurationMs} the longest
     * @param running only for the outcome REQUESTED: whether the call is still running; otherwise the service went down in the
     *     middle of it
     */
    public record Audit(long id, Instant at, String pluginId, String actor, String action,
                        String outcome, String detail, String source, String callId, String actorName, String clientAddress,
                        String operation, String target, Integer status, String errorCode, long calls, long durationMs,
                        long maxDurationMs, Instant firstAt, @JsonInclude(JsonInclude.Include.NON_NULL) Boolean running) {
        public Audit withRunning(boolean running) {
            return new Audit(id, at, pluginId, actor, action, outcome, detail, source, callId, actorName, clientAddress, operation, target,
                status, errorCode, calls, durationMs, maxDurationMs, firstAt, running);
        }
    }
    /** How often the plugin API was called since {@code since}: {@code failed} counts failures and timeouts, {@code denied} refusals. */
    public record AuditSummary(Instant since, ApiUsage management, ApiUsage plugin, List<PluginUsage> plugins) {}
    public record ApiUsage(long calls, long denied, long failed) {}
    public record PluginUsage(String pluginId, long calls, long denied, long failed) {}
    /**
     * One entry of the runtime log.
     *
     * @param sequence grows with every entry and across restarts of the service: ask for what came after the last one seen
     * @param source HOST for what the host did with the plugin, API for a call of the plugin to the host API, PLUGIN for what
     *     the plugin wrote itself
     * @param event what happened, in capital letters, digits and underscores; MESSAGE for a line of plain text
     * @param message text for people; may be empty when the event and the fields say it all
     */
    public record Log(long sequence, Instant at, String pluginId, String level, String message, String source, String event,
                      @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> fields,
                      @JsonInclude(JsonInclude.Include.NON_NULL) LogError error) {
        public Log {
            fields = fields == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(fields));
        }
    }
    /** An exception in the runtime log: its class, the classes of its causes and its first stack frames, never a message. */
    public record LogError(String type, List<String> causes, List<String> frames) {
        public LogError {
            causes = causes == null ? List.of() : List.copyOf(causes);
            frames = frames == null ? List.of() : List.copyOf(frames);
        }
    }
    public record Widget(String pluginId, String title, String imageUrl, String scriptUrl) {}
    public record SettingPage(String pluginId, String title, String group) {}
    public record SettingField(String key, String type, String label, Integer min, Integer max, Double step,
                               Integer rows, @JsonProperty("default") Object defaultValue,
                               @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> options) {
        public SettingField {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }
    /**
     * The commands a plugin's own console panel may send it through {@code POST /admin/plugin-modules/{id}/rpc}: the
     * plugin names them in {@code web/settings.json}, and a command that is not listed is refused. A {@code write} command
     * changes something, and each one is audited by name; of the {@code read} commands only those that fail are.
     */
    public record SettingRpc(List<String> read, List<String> write) {
        public SettingRpc {
            read = read == null ? List.of() : List.copyOf(read);
            write = write == null ? List.of() : List.copyOf(write);
        }
        public boolean reads(String command) { return read.contains(command); }
        public boolean writes(String command) { return write.contains(command); }
    }
    /**
     * @param view the name of a panel the console ships for this plugin (for example {@code prompt-injection}); the
     *     console shows that panel instead of the form generated from {@code fields} when it knows the name
     * @param rpc the panel commands the plugin accepts
     */
    public record SettingSpec(String title, String group, String hint, boolean assistant, List<SettingField> fields,
                              String view, SettingRpc rpc) {
        public SettingSpec {
            fields = fields == null ? List.of() : List.copyOf(fields);
            view = view == null ? "" : view.trim();
            rpc = rpc == null ? new SettingRpc(null, null) : rpc;
        }
        public SettingSpec(String title, String group, String hint, boolean assistant, List<SettingField> fields) {
            this(title, group, hint, assistant, fields, "", null);
        }
    }
    public record ModelChoice(String id, String name, String provider) {}
    public record ModuleSettings(String pluginId, String title, String hint, List<SettingField> fields,
                                 Map<String, Object> config, List<ModelChoice> models,
                                 @JsonInclude(JsonInclude.Include.NON_EMPTY) String view) {
        public ModuleSettings {
            fields = fields == null ? List.of() : List.copyOf(fields);
            config = config == null ? Map.of() : Map.copyOf(config);
            models = models == null ? List.of() : List.copyOf(models);
            view = view == null ? "" : view;
        }
        public ModuleSettings(String pluginId, String title, String hint, List<SettingField> fields,
                              Map<String, Object> config, List<ModelChoice> models) {
            this(pluginId, title, hint, fields, config, models, "");
        }
    }
    /** A command from a plugin's own console panel; same shape and limits as {@link Debug}. */
    public record ModuleRpc(@NotBlank @Pattern(regexp = "[A-Za-z0-9_.-]{1,64}") String command,
                            @NotBlank @Size(max = 65536) String json) {
        @Override public String toString() { return "ModuleRpc[REDACTED]"; }
    }
}
