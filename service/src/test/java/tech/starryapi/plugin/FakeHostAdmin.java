package tech.starryapi.plugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import tech.starryapi.account.AccountPlatforms;
import tech.starryapi.admin.AdminSessionService;
import tech.starryapi.common.ApiException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The administration API of the host, as far as the WorkBuddy plugin uses it, on an ephemeral loopback port: {@code /admin/models}
 * and {@code /admin/accounts}. The rules are the ones of the real services ({@code ModelCatalogManagementService} and
 * {@code AccountPoolService}), read from their code:
 *
 * <ul>
 *   <li>every call needs the session token the plugin context creates for Root, checked by the real {@link AdminSessionService};
 *   <li>a model upsert replaces the whole entry; a vendor with no model yet needs a badge color, one that has models gives its color
 *       to a model sent without one, and every upsert writes its color on all the models of the vendor (the "sync vendor color" of
 *       the host); at most {@value #LIMIT} customizations, a customized built-in model counting as one;
 *   <li>an account whose id exists is not an error: the host takes a random id and creates another account, and returns that one;
 *       an email that exists (any case) is 409 {@code ACCOUNT_EMAIL_EXISTS}; a suspended account says why, and {@code reset} lifts it.
 * </ul>
 *
 * <p>The answers are the {@code ApiResponse} envelope: {@code {success, data, error, timestamp}}.
 */
final class FakeHostAdmin implements AutoCloseable {

    /** The most customizations of the model catalog the host takes. */
    static final int LIMIT = 500;

    private static final Pattern COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Pattern MODEL_ID = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._:/-]{0,254}$");
    /** What the host does not ask a badge color for ({@code ModelCatalogManagementService.isFirstClassProvider}). */
    private static final Set<String> FIRST_CLASS = Set.of("openai", "openai-compatible", "openaicompatibility", "google", "gemini",
        "anthropic", "claude", "deepseek", "codex", "builderid", "builder_id", "kiro");

    /** One call as the host saw it. {@code authenticated} is whether the real session service took the token. */
    record Call(String method, String path, JsonNode body, int status, boolean authenticated) {}

    private final ObjectMapper mapper;
    private final AdminSessionService sessions;
    private final HttpServer server;
    private final ExecutorService executor;
    final List<Call> calls = new CopyOnWriteArrayList<>();

    private final Map<String, ObjectNode> models = new LinkedHashMap<>();
    private final Set<String> customizedBuiltIns = new LinkedHashSet<>();
    private final Map<String, ObjectNode> accounts = new LinkedHashMap<>();
    /** The token each account was created with: the placeholder the plugin put there. Never in a response, like in the host. */
    private final Map<String, String> tokens = new HashMap<>();
    private final Set<String> pricedModels = new LinkedHashSet<>();
    private int rekeyed;
    /** The next {@code count} calls answer with this status and code instead of what they would. */
    private volatile int failNext;
    private volatile int failStatus = 500;
    private volatile String failCode = "INTERNAL_ERROR";

    FakeHostAdmin(ObjectMapper mapper, AdminSessionService sessions) throws IOException {
        this.mapper = mapper;
        this.sessions = sessions;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "fake-host-admin");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        addBuiltIn("gpt-4o", "OpenAI");
        addBuiltIn("claude-sonnet-4", "Anthropic");
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ what a test can arrange

    synchronized void addBuiltIn(String id, String provider) {
        ObjectNode model = mapper.createObjectNode();
        model.put("id", id).put("name", id).put("provider", provider).put("enabled", true).put("builtIn", true);
        models.put(key(id), model);
    }

    /** A custom model of some other vendor: it counts toward the limit, and is none of the plugin's. */
    synchronized void addCustom(String id, String provider, String color) {
        ObjectNode model = mapper.createObjectNode();
        model.put("id", id).put("name", id).put("provider", provider).put("enabled", true).put("builtIn", false)
            .put("badgeColor", color);
        models.put(key(id), model);
    }

    /** An administrator has changed a built-in model: it counts toward the limit and the plugin cannot see it. */
    synchronized void customizeBuiltIn(String id) {
        customizedBuiltIns.add(key(id));
    }

    /** The official price list knows this model. */
    synchronized void price(String id) {
        pricedModels.add(key(id));
    }

    synchronized void setEnabled(String id, boolean enabled) {
        models.get(key(id)).put("enabled", enabled);
    }

    synchronized void deleteModel(String id) {
        models.remove(key(id));
    }

    /** An administrator edits the display name of a model in the console. */
    synchronized void rename(String id, String name) {
        models.get(key(id)).put("name", name);
    }

    /** An administrator edits the color of a vendor in the console: the same rewrite of all its models the host does on an upsert. */
    synchronized void recolor(String provider, String color) {
        syncVendorColor(provider, color);
    }

    synchronized ObjectNode model(String id) {
        ObjectNode model = models.get(key(id));
        return model == null ? null : model.deepCopy();
    }

    /** The models of a vendor, as the host lists them. */
    synchronized List<ObjectNode> modelsOf(String provider) {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode model : models.values()) {
            if (provider.equalsIgnoreCase(model.path("provider").asString(""))) {
                out.add(model.deepCopy());
            }
        }
        return out;
    }

    synchronized int customizationCount() {
        return (int) models.values().stream().filter(model -> !model.path("builtIn").asBoolean(false)).count() + customizedBuiltIns.size();
    }

    synchronized ObjectNode account(String accountId) {
        ObjectNode account = accounts.get(accountId);
        return account == null ? null : account.deepCopy();
    }

    synchronized List<ObjectNode> accounts() {
        List<ObjectNode> out = new ArrayList<>();
        accounts.values().forEach(account -> out.add(account.deepCopy()));
        return out;
    }

    /** The token the account was created with. */
    synchronized String placeholderOf(String accountId) {
        return tokens.get(accountId);
    }

    synchronized List<String> placeholders() {
        return new ArrayList<>(tokens.values());
    }

    /** An account of the plugin that is already in the host (made by an earlier run of the plugin, whose data is gone). */
    synchronized void seedAccount(String accountId, String email, String upstreamAccountId) {
        ObjectNode account = mapper.createObjectNode();
        account.put("accountId", accountId);
        account.put("email", email);
        account.put("region", "cn");
        account.put("authMethod", "api-key");
        account.put("provider", "WorkBuddy");
        account.put("baseUrl", "plugin://workbuddy/" + accountId + "/v1");
        account.put("upstreamAccountId", upstreamAccountId);
        account.put("enabled", true);
        account.putNull("suspendReason");
        account.putNull("suspendedAt");
        account.put("badgeColor", "#2F6FED");
        accounts.put(accountId, account);
        tokens.put(accountId, "seeded-placeholder-" + accountId);
    }

    /** The host suspends an account the way it does after a permanent credential failure: {@code AUTH_FAILED}. */
    synchronized void suspend(String accountId, String reason) {
        ObjectNode account = accounts.get(accountId);
        account.put("enabled", false).put("suspendReason", reason).put("suspendedAt", Instant.now().toString());
    }

    /** An administrator removes an account in the console. */
    synchronized void deleteAccount(String accountId) {
        accounts.remove(accountId);
        tokens.remove(accountId);
    }

    /** The next calls fail with this HTTP status and error code. */
    void failNext(int count, int status, String code) {
        failStatus = status;
        failCode = code;
        failNext = count;
    }

    List<Call> callsTo(String method, String pathPrefix) {
        return calls.stream().filter(call -> call.method().equals(method) && call.path().startsWith(pathPrefix)).toList();
    }

    // ------------------------------------------------------------------ http

    private record Reply(int status, Object data, String code, String message) {
        static Reply ok(Object data) {
            return new Reply(200, data, null, null);
        }

        static Reply error(int status, String code, String message) {
            return new Reply(status, null, code, message);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        String method = exchange.getRequestMethod();
        String rawPath = exchange.getRequestURI().getRawPath();
        String path = exchange.getRequestURI().getPath();
        boolean authenticated = false;
        Reply reply;
        JsonNode body = null;
        try {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                reply = Reply.error(401, "ADMIN_UNAUTHORIZED", "Invalid or expired admin session");
            } else {
                try {
                    sessions.verify(authorization.substring("Bearer ".length()));
                    authenticated = true;
                    reply = null;
                } catch (ApiException refused) {
                    reply = Reply.error(401, "ADMIN_UNAUTHORIZED", "Invalid or expired admin session");
                }
            }
            if (reply == null && raw.length > 0) {
                String type = exchange.getRequestHeaders().getFirst("Content-Type");
                body = type != null && type.toLowerCase(Locale.ROOT).startsWith("application/json") ? mapper.readTree(raw) : null;
                if (body == null) {
                    reply = Reply.error(415, "UNSUPPORTED_MEDIA_TYPE", "Content type is not supported");
                }
            }
            if (reply == null && failNext > 0) {
                failNext--;
                reply = Reply.error(failStatus, failCode, "injected failure");
            }
            if (reply == null) {
                reply = route(method, rawPath, body);
            }
        } catch (RuntimeException failure) {
            reply = Reply.error(500, "INTERNAL_ERROR", failure.getClass().getSimpleName());
        }
        calls.add(new Call(method, path, body, reply.status(), authenticated));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("success", reply.code() == null);
        envelope.put("data", reply.data());
        envelope.put("error", reply.code() == null ? null : Map.of("code", reply.code(), "message", reply.message()));
        envelope.put("timestamp", Instant.now().toString());
        byte[] bytes = mapper.writeValueAsBytes(envelope);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private synchronized Reply route(String method, String rawPath, JsonNode body) {
        if (rawPath.equals("/admin/models")) {
            return switch (method) {
                case "GET" -> Reply.ok(listModels());
                case "PUT" -> upsertModel(body);
                default -> Reply.error(405, "METHOD_NOT_ALLOWED", method);
            };
        }
        if (rawPath.equals("/admin/accounts")) {
            return switch (method) {
                case "GET" -> Reply.ok(new ArrayList<>(accounts.values()));
                case "POST" -> createAccount(body);
                default -> Reply.error(405, "METHOD_NOT_ALLOWED", method);
            };
        }
        String prefix = "/admin/accounts/";
        if (rawPath.startsWith(prefix)) {
            String rest = rawPath.substring(prefix.length());
            int slash = rest.indexOf('/');
            String id = URLDecoder.decode(slash < 0 ? rest : rest.substring(0, slash), StandardCharsets.UTF_8);
            String action = slash < 0 ? "" : rest.substring(slash + 1);
            ObjectNode account = accounts.get(id);
            if (account == null) {
                return Reply.error(404, "ACCOUNT_NOT_FOUND", "Account not found");
            }
            if (action.isEmpty() && method.equals("DELETE")) {
                accounts.remove(id);
                tokens.remove(id);
                return Reply.ok(null);
            }
            if (action.isEmpty() && method.equals("PATCH")) {
                if (body != null && body.has("enabled")) {
                    account.put("enabled", body.path("enabled").asBoolean(true));
                }
                if (body != null && body.has("email")) {
                    account.put("email", body.path("email").asString("").toLowerCase(Locale.ROOT));
                }
                return Reply.ok(account);
            }
            if (action.equals("reset") && method.equals("POST")) {
                account.put("enabled", true);
                account.putNull("suspendReason");
                account.putNull("suspendedAt");
                return Reply.ok(account);
            }
        }
        return Reply.error(404, "NOT_FOUND", "No such route in the fake host");
    }

    // ------------------------------------------------------------------ models

    private List<ObjectNode> listModels() {
        List<ObjectNode> out = new ArrayList<>();
        for (ObjectNode model : models.values()) {
            ObjectNode view = model.deepCopy();
            boolean priced = pricedModels.contains(key(model.path("id").asString("")));
            view.putObject("pricing").put("billingMode", priced || model.path("builtIn").asBoolean(false) ? "total" : "unavailable");
            out.add(view);
        }
        return out;
    }

    private Reply upsertModel(JsonNode body) {
        if (body == null) {
            return Reply.error(400, "MODEL_REQUIRED", "Model configuration is required");
        }
        String id = text(body, "id");
        String name = text(body, "name");
        String requestFormat = text(body, "requestFormat");
        String endpoint = text(body, "endpoint");
        if (blank(id) || id.length() > 255 || blank(name) || name.length() > 128 || blank(requestFormat) || requestFormat.length() > 64
            || blank(endpoint) || endpoint.length() > 2048 || length(body, "icon") > 512 || length(body, "provider") > 64
            || length(body, "family") > 128 || length(body, "targetModelId") > 255 || length(body, "description") > 1024
            || length(body, "badgeColor") > 16) {
            return Reply.error(400, "VALIDATION_ERROR", "Validation failed");
        }
        if (body.has("contextWindow") && !body.path("contextWindow").isNull()) {
            long window = body.path("contextWindow").asLong(0);
            if (window < 1 || window > 10_000_000) {
                return Reply.error(400, "VALIDATION_ERROR", "Validation failed");
            }
        }
        String normalizedId = id.trim();
        if (!MODEL_ID.matcher(normalizedId).matches()) {
            return Reply.error(400, "MODEL_ID_INVALID", "Model ID may contain letters, numbers, '.', '_', ':', '/', and '-'");
        }
        if (!"OPENAI_CHAT_COMPLETIONS".equals(requestFormat.trim().toUpperCase(Locale.ROOT))) {
            return Reply.error(400, "MODEL_REQUEST_FORMAT_UNSUPPORTED", "Only OpenAI Chat Completions request format is supported");
        }
        String provider = blank(text(body, "provider")) ? "Custom" : text(body, "provider").trim();
        String color = blank(text(body, "badgeColor")) ? null : text(body, "badgeColor").trim();
        if (color != null && !COLOR.matcher(color).matches()) {
            return Reply.error(400, "MODEL_BADGE_COLOR_INVALID", "Model vendor color must be a 6-digit hex value such as #4D6BFE");
        }
        if (color == null) {
            color = inheritedColor(provider);
        }
        ObjectNode existing = models.get(key(normalizedId));
        boolean builtIn = existing != null && existing.path("builtIn").asBoolean(false);
        if (color == null && !builtIn && !FIRST_CLASS.contains(provider.toLowerCase(Locale.ROOT))) {
            return Reply.error(400, "MODEL_BADGE_COLOR_REQUIRED", "Custom model vendors require a badge color");
        }
        if (existing == null || builtIn) {
            // A new model, or an edit of a built-in one: either is a customization, and the catalog holds LIMIT of them.
            boolean customized = existing != null && customizedBuiltIns.contains(key(normalizedId));
            if (!customized && customizationCount() >= LIMIT) {
                return Reply.error(400, "MODEL_CATALOG_LIMIT_EXCEEDED", "Managed model customizations must not exceed " + LIMIT);
            }
        }
        ObjectNode model = mapper.createObjectNode();
        model.put("id", normalizedId);
        model.put("name", name.trim());
        putText(model, "icon", text(body, "icon"));
        model.put("provider", provider);
        model.put("family", blank(text(body, "family")) ? "Custom" : text(body, "family").trim());
        model.put("targetModelId", blank(text(body, "targetModelId")) ? normalizedId : text(body, "targetModelId").trim());
        model.put("requestFormat", "OPENAI_CHAT_COMPLETIONS");
        model.put("endpoint", endpoint.trim());
        if (body.has("contextWindow") && !body.path("contextWindow").isNull()) {
            model.put("contextWindow", body.path("contextWindow").asInt());
        } else {
            model.put("contextWindow", 128_000);
        }
        putText(model, "description", text(body, "description"));
        model.put("enabled", !body.has("enabled") || body.path("enabled").isNull() || body.path("enabled").asBoolean(true));
        model.put("builtIn", builtIn);
        if (color == null) {
            model.putNull("badgeColor");
        } else {
            model.put("badgeColor", color);
        }
        if (builtIn) {
            customizedBuiltIns.add(key(normalizedId));
        }
        models.put(key(normalizedId), model);
        if (color != null) {
            syncVendorColor(provider, color);
        }
        return Reply.ok(model);
    }

    private String inheritedColor(String provider) {
        for (ObjectNode model : models.values()) {
            if (provider.equalsIgnoreCase(model.path("provider").asString("")) && model.hasNonNull("badgeColor")) {
                return model.path("badgeColor").asString("");
            }
        }
        return null;
    }

    private void syncVendorColor(String provider, String color) {
        for (ObjectNode model : models.values()) {
            if (provider.trim().equalsIgnoreCase(model.path("provider").asString("").trim())) {
                model.put("badgeColor", color);
            }
        }
    }

    // ------------------------------------------------------------------ accounts

    private Reply createAccount(JsonNode body) {
        if (body == null || blank(text(body, "accessToken"))) {
            return Reply.error(400, "VALIDATION_ERROR", "Validation failed");
        }
        String authMethod = AccountPlatforms.normalizeAuthMethod(text(body, "authMethod"), text(body, "provider"));
        String provider = AccountPlatforms.normalizeProvider(text(body, "provider"), authMethod);
        String baseUrl = AccountPlatforms.defaultBaseUrl(provider, authMethod, text(body, "baseUrl"));
        if (AccountPlatforms.requiresExplicitBaseUrl(provider, authMethod) && AccountPlatforms.clean(baseUrl) == null) {
            return Reply.error(400, "ACCOUNT_BASE_URL_REQUIRED", "OpenAI-compatible accounts require a Base URL");
        }
        String email = blank(text(body, "email")) ? null : text(body, "email").trim().toLowerCase(Locale.ROOT);
        if (email != null) {
            for (ObjectNode other : accounts.values()) {
                if (email.equals(other.path("email").asString(null))) {
                    return Reply.error(409, "ACCOUNT_EMAIL_EXISTS", "Account email already exists");
                }
            }
        }
        String requested = blank(text(body, "accountId")) ? null : text(body, "accountId").trim();
        String id = requested == null ? "ac" + String.format("%06x", ++rekeyed) : requested;
        if (accounts.containsKey(id)) {
            // A primary key that exists: the host does not say so, it takes another id and creates another account.
            id = "rk" + String.format("%06x", ++rekeyed);
        }
        ObjectNode account = mapper.createObjectNode();
        account.put("accountId", id);
        putText(account, "email", email);
        account.put("region", blank(text(body, "region")) ? null : text(body, "region"));
        account.put("authMethod", authMethod);
        account.put("provider", provider);
        account.put("baseUrl", baseUrl);
        putText(account, "upstreamAccountId", text(body, "upstreamAccountId"));
        account.put("poolTier", "standard");
        account.put("poolWeight", 1);
        account.put("enabled", true);
        account.put("requestCount", 0);
        account.put("errorCount", 0);
        account.putNull("suspendReason");
        account.putNull("suspendedAt");
        if (AccountPlatforms.isCustomOpenAiCompatibleProvider(provider, authMethod)) {
            account.put("badgeColor", AccountPlatforms.normalizeBadgeColor(text(body, "badgeColor")));
        } else {
            account.putNull("badgeColor");
        }
        accounts.put(id, account);
        tokens.put(id, text(body, "accessToken"));
        return Reply.ok(account);
    }

    // ------------------------------------------------------------------ small things

    private static String key(String id) {
        return id.trim().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode body, String field) {
        JsonNode node = body.path(field);
        return node.isMissingNode() || node.isNull() ? null : node.asString("");
    }

    private static int length(JsonNode body, String field) {
        String text = text(body, field);
        return text == null ? 0 : text.length();
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static void putText(ObjectNode node, String field, String value) {
        if (value == null || value.isBlank()) {
            node.putNull(field);
        } else {
            node.put(field, value.trim());
        }
    }
}
