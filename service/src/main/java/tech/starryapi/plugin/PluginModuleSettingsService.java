package tech.starryapi.plugin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tech.starryapi.common.ApiException;
import tech.starryapi.model.ModelCatalogProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class PluginModuleSettingsService {
    private static final int MAX_MODELS = 400;

    private final PluginRuntime runtime;
    private final ObjectMapper json;
    private final ModelCatalogProvider catalog;

    public PluginModuleSettingsService(PluginRuntime runtime, ObjectMapper json, ModelCatalogProvider catalog) {
        this.runtime = runtime;
        this.json = json;
        this.catalog = catalog;
    }

    public List<PluginDtos.SettingPage> pages() {
        return runtime.settingPages();
    }

    /**
     * The settings page and the values of the fields it declares. The rest of the configuration is not for this page: any
     * administrator can open it, and only Root can read a plugin's configuration as a whole.
     */
    public Mono<PluginDtos.ModuleSettings> view(String pluginId) {
        PluginDtos.SettingSpec spec = requireSpec(pluginId);
        return runtime.configuration(pluginId).map(raw -> view(pluginId, spec, raw));
    }

    private PluginDtos.ModuleSettings view(String pluginId, PluginDtos.SettingSpec spec, String raw) {
        return new PluginDtos.ModuleSettings(pluginId, spec.title(), spec.hint() == null ? "" : spec.hint(), spec.fields(),
            declared(spec, raw), modelChoices(spec), spec.view());
    }

    /**
     * Runs a command of the plugin's own console panel. Only the commands the plugin listed in {@code web/settings.json}
     * are let through, so an administrator can not reach the plugin's other debug commands from here.
     *
     * @param call the call of the management API this is for; it is told when the plugin's answer is a refusal
     */
    public Mono<PluginDtos.DebugResult> rpc(String pluginId, PluginDtos.ModuleRpc command, PluginApiCall call) {
        PluginDtos.SettingSpec spec = requireSpec(pluginId);
        if (!spec.rpc().writes(command.command()) && !spec.rpc().reads(command.command())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "PLUGIN_RPC_FORBIDDEN", "插件没有声明这个面板命令");
        }
        // The console polls these commands, so a tab that is closed or a request that times out in the browser is normal. A
        // cancelled lifecycle operation is treated as one that may have left the plugin half-way (see PluginRuntime), which
        // would mark the plugin restart-required for nothing: cache() lets the call run to its end whatever the caller does.
        return runtime.moduleCall(pluginId, command.command(), command.json())
            .doOnNext(result -> { if (refused(result.json())) call.note("answer", "ok=false"); })
            .cache();
    }

    /** Fails when the plugin does not run, or has nothing here to be changed. */
    Mono<Void> requirePage(String pluginId) {
        return Mono.fromRunnable(() -> requireSpec(pluginId));
    }

    /** Whether the plugin declared {@code command} as one that changes something. */
    boolean writes(String pluginId, String command) {
        PluginDtos.SettingSpec spec = runtime.settingSpec(pluginId);
        return spec != null && spec.rpc().writes(command);
    }

    /** A plugin says no to a panel command inside its answer: {@code {"ok":false,"message":…}}. */
    private boolean refused(String answer) {
        try {
            JsonNode ok = json.readTree(answer).path("ok");
            return ok.isBoolean() && !ok.booleanValue();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    /**
     * Stores the values of the fields the page declares, and leaves the rest of the configuration as it is: what Root has
     * written into it that is on no page can neither be read nor changed from here. A field that is null goes back to its
     * default.
     *
     * @param call the call of the management API this is for; it is told which fields changed, and no value
     */
    public Mono<PluginDtos.ModuleSettings> save(String pluginId, JsonNode body, PluginApiCall call) {
        PluginDtos.SettingSpec spec = requireSpec(pluginId);
        if (body == null || !body.isObject()) {
            throw invalid("设置必须是 JSON 对象");
        }
        Map<String, PluginDtos.SettingField> fields = new LinkedHashMap<>();
        spec.fields().forEach(field -> fields.put(field.key(), field));
        body.properties().forEach(entry -> {
            PluginDtos.SettingField field = fields.get(entry.getKey());
            if (field == null) {
                throw invalid("插件的设置页没有这一项：" + PluginLogText.clean(entry.getKey(), 64));
            }
            check(field, entry.getValue());
        });
        // What is answered is made from what was stored: the plugin can have been stopped since, and the settings are saved all the same.
        return runtime.saveModuleConfig(pluginId, stored -> {
            ObjectNode config = PluginConfig.read(json, stored);
            List<String> changed = new ArrayList<>();
            body.properties().forEach(entry -> {
                if (PluginConfig.same(config.get(entry.getKey()), entry.getValue())) return;
                changed.add(entry.getKey());
                if (entry.getValue().isNull()) config.remove(entry.getKey());
                else config.set(entry.getKey(), entry.getValue());
            });
            call.note("changed", PluginConfig.names(changed));
            return changed.isEmpty() ? stored : json.writeValueAsString(config);
        }).map(config -> view(pluginId, spec, config));
    }

    /** Whether {@code value} is one the page's own control for {@code field} can give. */
    private static void check(PluginDtos.SettingField field, JsonNode value) {
        if (value.isNull()) return;
        String name = field.label() == null || field.label().isBlank() ? field.key() : field.label();
        switch (field.type() == null ? "" : field.type()) {
            case "switch" -> {
                if (!value.isBoolean()) throw invalid(name + "：需要 true 或 false");
            }
            case "number", "slider" -> {
                if (!value.isNumber()) throw invalid(name + "：需要数字");
                double number = value.doubleValue();
                // JSON can write a number that is none here (1e999), and it would be stored as a word.
                if (!Double.isFinite(number) || field.min() != null && number < field.min() || field.max() != null && number > field.max()) {
                    throw invalid(name + "：超出允许范围");
                }
            }
            case "select" -> {
                if (!value.isString() || !field.options().isEmpty() && !field.options().contains(value.stringValue())) {
                    throw invalid(name + "：不是可选的值");
                }
            }
            case "models" -> {
                if (!value.isArray() || value.size() > MAX_MODELS) throw invalid(name + "：需要模型 ID 列表，最多 " + MAX_MODELS + " 个");
                value.forEach(model -> {
                    if (!model.isString() || model.stringValue().length() > 256) throw invalid(name + "：模型 ID 无效");
                });
            }
            default -> {
                int max = field.max() == null ? 8000 : field.max();
                if (!value.isString() || value.stringValue().length() > max) throw invalid(name + "：需要不超过 " + max + " 字的文本");
            }
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "PLUGIN_SETTINGS_INVALID", message);
    }

    private PluginDtos.SettingSpec requireSpec(String pluginId) {
        if (!runtime.moduleSettingsAvailable(pluginId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PLUGIN_SETTINGS_UNAVAILABLE", "插件未启动或没有设置页");
        }
        return runtime.settingSpec(pluginId);
    }

    private Map<String, Object> declared(PluginDtos.SettingSpec spec, String raw) {
        ObjectNode config = PluginConfig.read(json, raw);
        Map<String, Object> values = new LinkedHashMap<>();
        for (PluginDtos.SettingField field : spec.fields()) {
            JsonNode value = config.get(field.key());
            // A null is a value that is not set: the page shows the default.
            if (value != null && !value.isNull()) values.put(field.key(), json.convertValue(value, Object.class));
        }
        return values;
    }

    private List<PluginDtos.ModelChoice> modelChoices(PluginDtos.SettingSpec spec) {
        // A panel of the console's own has no fields to look at, and the models are what it offers for a choice.
        boolean needsModels = !spec.view().isBlank() || spec.fields().stream()
            .anyMatch(field -> "model".equals(field.type()) || "models".equals(field.type()));
        if (!needsModels) {
            return List.of();
        }
        return catalog.models().stream()
            .map(model -> new PluginDtos.ModelChoice(model.id(), model.name(), model.provider()))
            .limit(MAX_MODELS)
            .toList();
    }
}
