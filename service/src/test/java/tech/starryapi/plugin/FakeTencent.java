package tech.starryapi.plugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for the Tencent WorkBuddy / CodeBuddy service on an ephemeral loopback port: the device-code login (state, token,
 * account), the token refresh (which rotates the refresh token, as the real one does), the model catalogs, the balance and the
 * chat endpoint, which answers with a script the test hands it. Every request is recorded with its headers and body.
 *
 * <p>The tokens are real in the one way that matters here: a request carries the access token of an {@link Identity} or it is
 * refused with a 401, and a refresh token that has been rotated away is refused with the "session not found" answer of the real
 * service, so a plugin that keeps using a token it should have replaced is caught. Every response closes its connection, so a
 * test that stops the server meets a refused connection and not a pooled one.
 */
final class FakeTencent implements AutoCloseable {

    static final String STATE_PATH = "/v2/plugin/auth/state";
    static final String TOKEN_PATH = "/v2/plugin/auth/token";
    static final String ACCOUNT_PATH = "/v2/plugin/login/account";
    static final String REFRESH_PATH = "/v2/plugin/auth/token/refresh";
    static final String CONFIG_PATH = "/v3/config";
    static final String PERSONAL_PATH = "/console/enterprises/personal/models";
    static final String BALANCE_PATH = "/v2/billing/meter/get-user-resource";
    static final String CHAT_PATH = "/v2/chat/completions";

    /** One request as the server received it. Header names are lower case. */
    record Call(String method, String path, String query, Map<String, List<String>> headers, byte[] body, int clientPort) {

        String header(String name) {
            List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
            return values == null || values.isEmpty() ? null : values.getFirst();
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** Whether {@code secret} appears in the request line, a header or the body. */
        boolean mentions(String secret) {
            if (path.contains(secret) || (query != null && query.contains(secret)) || text().contains(secret)) {
                return true;
            }
            return headers.values().stream().flatMap(List::stream).anyMatch(value -> value.contains(secret));
        }
    }

    /** Somebody with an account at the service: the tokens it holds now and the models its menu offers. */
    static final class Identity {
        final String uid;
        final String nickname;
        final String domain;
        /** The enterprise the account belongs to; blank for a personal account. */
        volatile String enterpriseId = "";
        volatile List<String> menu;
        /** In the platform catalog but in no menu: calling one of these is what the client menu rule keeps users from. */
        volatile List<String> hidden = List.of();
        volatile long creditsRemaining = 80;
        volatile long creditsTotal = 100;
        private volatile int generation;
        private volatile String accessToken = "";
        private volatile String refreshToken = "";
        /** Every token ever issued to this identity, the old ones too. */
        final List<String> issued = new CopyOnWriteArrayList<>();

        Identity(String uid, String nickname, String domain, List<String> menu) {
            this.uid = uid;
            this.nickname = nickname;
            this.domain = domain;
            this.menu = List.copyOf(menu);
        }

        String accessToken() {
            return accessToken;
        }

        String refreshToken() {
            return refreshToken;
        }

        int generation() {
            return generation;
        }

        synchronized void rotate() {
            generation++;
            accessToken = "AT-SECRET-" + uid + "-g" + generation;
            refreshToken = "RT-SECRET-" + uid + "-g" + generation;
            issued.add(accessToken);
            issued.add(refreshToken);
        }

        /** The identity holds a static API key (such as {@code ck_...}) and no refresh token: there is nothing to refresh. */
        synchronized Identity staticKey(String key) {
            generation++;
            accessToken = key;
            refreshToken = "";
            issued.add(key);
            return this;
        }

        /** The identity holds an access token and no refresh token, as an exported credential of a session that cannot be renewed. */
        synchronized Identity withoutRefreshToken() {
            rotate();
            refreshToken = "";
            return this;
        }
    }

    /** What the chat endpoint does with a request: a script, one per test. */
    @FunctionalInterface
    interface ChatScript {
        void answer(Chat chat) throws Exception;
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final AtomicInteger states = new AtomicInteger();
    final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<String, Identity> identities = new LinkedHashMap<>();
    private final Map<String, Identity> approvals = new LinkedHashMap<>();
    private final List<String> stateIds = new CopyOnWriteArrayList<>();
    final List<String> stateSecrets = new CopyOnWriteArrayList<>();

    /** The chat endpoint's script. */
    volatile ChatScript chat = answering(frames("Hello from the fake WorkBuddy."));
    /** A chat request without the access token of an identity is refused with a 401 before the script sees it. */
    volatile boolean chatRequiresToken = true;
    /**
     * What the refresh endpoint does. {@code rotate}: the real answer, a new pair of tokens, the old refresh token being refused from
     * then on. The refusals that say a session is gone: {@code dead} (401, business code 12153, "Offline user session not found"),
     * {@code invalid-grant} (400) and {@code invalid-token} (401, "Invalid refresh token"). The answers that prove nothing about the
     * session: {@code http500}, {@code limited} (429), {@code forbidden-11140} (403 with that business code), {@code bad-11101} (400
     * with that business code), {@code waf-page} (403, a page and no business envelope), {@code gateway-401} (401, no envelope) and
     * {@code empty-data} (200, code 0, and no access token).
     */
    volatile String refreshMode = "rotate";
    /** How long the refresh endpoint takes to answer, so that the requests that need a token pile up behind the one that asks. */
    volatile long refreshDelayMillis;
    /** The balance endpoint answers 500: the catalog may still work. */
    volatile boolean balanceDown;
    /** Both catalog endpoints answer 500. */
    volatile boolean catalogDown;
    /** Answers leave their connection open for the next request, as a real server's do (the default closes after each). */
    volatile boolean keepAlive;
    /** How many chat requests currently run in the server. */
    final AtomicInteger chatsRunning = new AtomicInteger();
    /** The most chat requests that ran in the server at the same moment. */
    final AtomicInteger peakChats = new AtomicInteger();
    /** How many connections a script saw go away while it was writing ({@link Chat#pingUntilGone}). */
    final AtomicInteger clientsGone = new AtomicInteger();

    FakeTencent() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "fake-tencent");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::dispatch);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    String base() {
        return "http://127.0.0.1:" + port();
    }

    Identity identity(String uid, String nickname, String... menu) {
        Identity identity = new Identity(uid, nickname, "www.codebuddy.cn", List.of(menu));
        synchronized (identities) {
            identities.put(uid, identity);
        }
        return identity;
    }

    /** The user finishes the browser login of the latest state the plugin asked for. */
    void approve(Identity identity) {
        synchronized (approvals) {
            approvals.put(stateIds.getLast(), identity);
        }
    }

    List<Call> callsTo(String path) {
        return calls.stream().filter(call -> call.path().equals(path)).toList();
    }

    /** Closes the listening socket: what the plugin meets from here on is a refused connection. */
    void stop() {
        server.stop(0);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ routing

    private void dispatch(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        Map<String, List<String>> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), List.copyOf(values)));
        Call call = new Call(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), exchange.getRequestURI().getRawQuery(),
            headers, body, exchange.getRemoteAddress().getPort());
        calls.add(call);
        String path = call.path();
        if (path.equals(CHAT_PATH) && call.method().equals("POST")) {
            chat(exchange, call);
            return;
        }
        String answer;
        int status = 200;
        switch (path) {
            case STATE_PATH -> answer = state(call);
            case TOKEN_PATH -> answer = token(call);
            case ACCOUNT_PATH -> {
                Identity who = identityOfBearer(call);
                answer = who == null ? null : envelope(0, "OK", "{\"uid\":" + quote(who.uid) + ",\"enterpriseId\":" + quote(who.enterpriseId)
                    + ",\"nickname\":" + quote(who.nickname) + "}");
            }
            case REFRESH_PATH -> {
                long delay = refreshDelayMillis;
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
                String[] refreshed = refresh(call);
                status = Integer.parseInt(refreshed[0]);
                answer = refreshed[1];
            }
            case CONFIG_PATH, PERSONAL_PATH -> {
                if (catalogDown) {
                    answer = "{\"code\":10000,\"msg\":\"catalog is down\"}";
                    status = 500;
                } else {
                    Identity who = identityOfBearer(call);
                    answer = who == null ? null : path.equals(CONFIG_PATH) ? config(who) : personal(who);
                }
            }
            case BALANCE_PATH -> {
                if (balanceDown) {
                    answer = "{\"code\":10000,\"msg\":\"balance is down\"}";
                    status = 500;
                } else {
                    Identity who = identityOfBearer(call);
                    answer = who == null ? null : balance(who);
                }
            }
            default -> {
                answer = "{\"code\":404,\"msg\":\"no such route in the fake\"}";
                status = 404;
            }
        }
        if (answer == null) {
            // The access token is not the one of any identity: a refused credential, the way a gateway words it.
            send(exchange, 401, "{\"error\":\"unauthorized\"}");
        } else {
            send(exchange, status, answer);
        }
    }

    private String state(Call call) {
        String state = "STATE-SECRET-" + states.incrementAndGet();
        stateIds.add(state);
        stateSecrets.add(state);
        return envelope(0, "OK", "{\"state\":" + quote(state) + ",\"authUrl\":" + quote(base() + "/login?state=" + state) + "}");
    }

    private String token(Call call) {
        String state = queryParameter(call, "state");
        Identity who;
        synchronized (approvals) {
            who = approvals.get(state);
        }
        if (who == null) {
            return envelope(11217, "login ing...", null);
        }
        who.rotate();
        return envelope(0, "OK", "{\"accessToken\":" + quote(who.accessToken()) + ",\"refreshToken\":" + quote(who.refreshToken())
            + ",\"expiresIn\":5184000,\"domain\":" + quote(who.domain) + "}");
    }

    /** @return the status and the body */
    private String[] refresh(Call call) {
        switch (refreshMode) {
            case "http500" -> {
                return new String[] {"500", "<html>refresh is broken</html>"};
            }
            case "limited" -> {
                return new String[] {"429", "{\"code\":6999,\"msg\":\"too many requests\"}"};
            }
            case "forbidden-11140" -> {
                return new String[] {"403", "{\"code\":11140,\"msg\":\"request illegal\"}"};
            }
            case "bad-11101" -> {
                return new String[] {"400", "{\"code\":11101,\"msg\":\"unmarshal chat params failed\"}"};
            }
            case "waf-page" -> {
                return new String[] {"403", "<html><body>Access denied by the WAF</body></html>"};
            }
            case "gateway-401" -> {
                return new String[] {"401", "{\"error\":\"unauthorized\"}"};
            }
            case "empty-data" -> {
                return new String[] {"200", envelope(0, "OK", "{}")};
            }
            case "dead" -> {
                return new String[] {"401", "{\"code\":12153,\"msg\":\"Offline user session not found\"}"};
            }
            case "invalid-grant" -> {
                return new String[] {"400", "{\"code\":400,\"msg\":\"invalid_grant\"}"};
            }
            case "invalid-token" -> {
                return new String[] {"401", "{\"code\":401,\"msg\":\"Invalid refresh token\"}"};
            }
            default -> {
                // rotate: the answer of the real service, below
            }
        }
        String presented = call.header("x-refresh-token");
        Identity owner = null;
        synchronized (identities) {
            for (Identity identity : identities.values()) {
                if (identity.refreshToken().equals(presented)) {
                    owner = identity;
                }
            }
        }
        if (owner == null || refreshMode.equals("dead")) {
            return new String[] {"401", "{\"code\":12153,\"msg\":\"Offline user session not found\"}"};
        }
        owner.rotate();
        return new String[] {"200", envelope(0, "OK", "{\"accessToken\":" + quote(owner.accessToken()) + ",\"refreshToken\":"
            + quote(owner.refreshToken()) + ",\"expiresIn\":5184000,\"domain\":" + quote(owner.domain) + "}")};
    }

    private Identity identityOfBearer(Call call) {
        String authorization = call.header("authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        String token = authorization.substring("Bearer ".length());
        synchronized (identities) {
            for (Identity identity : identities.values()) {
                if (identity.accessToken().equals(token)) {
                    return identity;
                }
            }
        }
        return null;
    }

    private static String queryParameter(Call call, String name) {
        if (call.query() == null) {
            return "";
        }
        for (String pair : call.query().split("&")) {
            int equals = pair.indexOf('=');
            if (equals > 0 && pair.substring(0, equals).equals(name)) {
                return URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    // ------------------------------------------------------------------ catalogs and balance

    static String displayName(String id) {
        StringBuilder name = new StringBuilder();
        for (String part : id.split("-")) {
            if (!name.isEmpty()) {
                name.append(' ');
            }
            name.append(part.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
        }
        return name.toString();
    }

    private static String model(String id) {
        return "{\"id\":" + quote(id) + ",\"name\":" + quote(displayName(id)) + ",\"maxInputTokens\":200000,\"maxOutputTokens\":64000,"
            + "\"supportsToolCall\":true,\"supportsImages\":false,\"supportsReasoning\":true,\"credits\":\"x0.29\","
            + "\"reasoning\":{\"supportedEfforts\":[\"low\",\"high\"],\"defaultEffort\":\"high\"}}";
    }

    private static String quoted(List<String> ids) {
        List<String> parts = new ArrayList<>();
        ids.forEach(id -> parts.add(quote(id)));
        return "[" + String.join(",", parts) + "]";
    }

    /** {@code GET /v3/config}: the whole platform catalog, and the default agent whose list is the client's menu. */
    private static String config(Identity who) {
        List<String> models = new ArrayList<>();
        who.menu.forEach(id -> models.add(model(id)));
        who.hidden.forEach(id -> models.add(model(id)));
        return envelope(0, "OK", "{\"models\":[" + String.join(",", models) + "],\"agents\":[{\"name\":\"cli\",\"tags\":[\"default\"],"
            + "\"models\":" + quoted(who.menu) + "}]}");
    }

    /** The personal model list of the domestic site: the models of the agent named cli. */
    private static String personal(Identity who) {
        List<String> models = new ArrayList<>();
        who.menu.forEach(id -> models.add(model(id)));
        return envelope(0, "OK", "{\"models\":[" + String.join(",", models) + "],\"agents\":[{\"name\":\"cli\",\"models\":"
            + quoted(who.menu) + "}]}");
    }

    private static String balance(Identity who) {
        long used = who.creditsTotal - who.creditsRemaining;
        return envelope(0, "OK", "{\"Response\":{\"Data\":{\"TotalDosage\":" + who.creditsTotal + ",\"Accounts\":[{\"PackageCode\":\"free\","
            + "\"CapacitySize\":" + who.creditsTotal + ",\"CapacityRemain\":" + who.creditsRemaining + ",\"CapacityUsed\":" + used
            + "}]}}}");
    }

    // ------------------------------------------------------------------ chat

    private void chat(HttpExchange exchange, Call call) throws IOException {
        peakChats.accumulateAndGet(chatsRunning.incrementAndGet(), Math::max);
        try {
            Chat chat = new Chat(exchange, call, identityOfBearer(call));
            if (chatRequiresToken && chat.identity == null) {
                chat.json(401, "{\"error\":\"unauthorized\"}");
                return;
            }
            try {
                this.chat.answer(chat);
            } catch (IOException aborted) {
                throw aborted;
            } catch (Exception failure) {
                throw new IOException("the script failed", failure);
            }
            chat.finish();
        } finally {
            chatsRunning.decrementAndGet();
        }
    }

    /** One chat request, as a script answers it. */
    final class Chat {
        final Call call;
        /** Who the bearer token belongs to; null for a token that is nobody's. */
        final Identity identity;
        private final HttpExchange exchange;
        private boolean answered;
        private boolean streaming;

        private Chat(HttpExchange exchange, Call call, Identity identity) {
            this.exchange = exchange;
            this.call = call;
            this.identity = identity;
        }

        /** A complete answer with a JSON body. */
        void json(int status, String body) throws IOException {
            complete(status, "application/json", body, Map.of());
        }

        /** A complete answer with a JSON body and extra headers. */
        void json(int status, String body, Map<String, String> headers) throws IOException {
            complete(status, "application/json", body, headers);
        }

        void html(int status, String body) throws IOException {
            complete(status, "text/html", body, Map.of());
        }

        private void complete(int status, String type, String body, Map<String, String> headers) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            closeAfterwards(exchange);
            headers.forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
            answered = true;
        }

        /** The head of an event stream; the frames follow with {@link #write}. */
        void sseHead() throws IOException {
            if (streaming) {
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            closeAfterwards(exchange);
            exchange.sendResponseHeaders(200, 0);
            streaming = true;
            answered = true;
        }

        /** Raw bytes of the body, flushed at once so the plugin reads them as they come. */
        void write(String text) throws IOException {
            sseHead();
            exchange.getResponseBody().write(text.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        }

        /** Raw bytes of the body, flushed at once. */
        void writeBytes(byte[] bytes) throws IOException {
            sseHead();
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
        }

        void frame(String json) throws IOException {
            write("data: " + json + "\n\n");
        }

        void done() throws IOException {
            write("data: [DONE]\n\n");
        }

        /**
         * Keeps the stream open with comment lines until the plugin goes away, and says whether it did within {@code within}: a
         * write to a connection the other side has closed is what fails.
         */
        boolean pingUntilGone(Duration within) {
            long end = System.nanoTime() + within.toNanos();
            while (System.nanoTime() < end) {
                try {
                    write(": ping\n\n");
                    Thread.sleep(40);
                } catch (IOException gone) {
                    clientsGone.incrementAndGet();
                    return true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }

        /** Throw what this returns to drop the connection as it is: no terminating chunk, no answer. */
        IOException abort() {
            return new IOException("the fake drops the connection");
        }

        private void finish() throws IOException {
            if (!answered) {
                // A script that said nothing: an empty answer, not a hung connection.
                json(200, "");
            }
            exchange.close();
        }
    }

    // ------------------------------------------------------------------ scripts and frames

    /** The default script: an event stream of the given frames, then {@code [DONE]}. */
    static ChatScript answering(String... frames) {
        return chat -> {
            chat.sseHead();
            for (String frame : frames) {
                chat.frame(frame);
            }
            chat.done();
        };
    }

    /** Like {@link #answering}, but every frame goes out in two writes cut in the middle: the network has no respect for frames. */
    static ChatScript answeringInPieces(String... frames) {
        return chat -> {
            chat.sseHead();
            for (String frame : frames) {
                String line = "data: " + frame + "\n\n";
                int cut = line.length() / 2;
                chat.write(line.substring(0, cut));
                Thread.sleep(5);
                chat.write(line.substring(cut));
            }
            chat.done();
        };
    }

    /**
     * Like {@link #answering}, but the writer stops in the middle of every character of more than one byte, after each of its first
     * bytes, so that such a character reaches the plugin in several parts. The runs of one-byte characters between go out whole.
     */
    static ChatScript answeringSplitInsideCharacters(String... frames) {
        return chat -> {
            chat.sseHead();
            StringBuilder all = new StringBuilder();
            for (String frame : frames) {
                all.append("data: ").append(frame).append("\n\n");
            }
            all.append("data: [DONE]\n\n");
            byte[] bytes = all.toString().getBytes(StandardCharsets.UTF_8);
            int start = 0;
            for (int index = 0; index < bytes.length; index++) {
                boolean insideCharacter = index + 1 < bytes.length && (bytes[index + 1] & 0xC0) == 0x80;
                if (insideCharacter || index == bytes.length - 1) {
                    chat.writeBytes(java.util.Arrays.copyOfRange(bytes, start, index + 1));
                    start = index + 1;
                    if (insideCharacter) {
                        Thread.sleep(30);
                    }
                }
            }
        };
    }

    /** An answer with this HTTP status and JSON body. */
    static ChatScript failing(int status, String body) {
        return chat -> chat.json(status, body);
    }

    /** An answer with this HTTP status and JSON body, and these headers. */
    static ChatScript failing(int status, String body, Map<String, String> headers) {
        return chat -> chat.json(status, body, headers);
    }

    /** Frames of a plain answer: the role, the text in pieces, the finish and the usage. */
    static String[] frames(String... pieces) {
        List<String> frames = new ArrayList<>();
        frames.add(delta("{\"role\":\"assistant\",\"content\":\"\"}", null));
        for (String piece : pieces) {
            frames.add(delta("{\"content\":" + quote(piece) + "}", null));
        }
        frames.add(delta("{}", "stop"));
        frames.add(usage(10, 3));
        return frames.toArray(new String[0]);
    }

    static String delta(String delta, String finish) {
        return "{\"id\":\"cmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"glm-5.2\",\"choices\":"
            + "[{\"index\":0,\"delta\":" + delta + ",\"finish_reason\":" + (finish == null ? "null" : quote(finish)) + "}]}";
    }

    static String usage(int prompt, int completion) {
        return "{\"id\":\"cmpl-fake\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"glm-5.2\",\"choices\":[],"
            + "\"usage\":{\"prompt_tokens\":" + prompt + ",\"completion_tokens\":" + completion + ",\"total_tokens\":"
            + (prompt + completion) + ",\"credit\":0.25}}";
    }

    // ------------------------------------------------------------------ plumbing

    /** The answer says it closes its connection, unless the test wants the connection kept for the next request. */
    private void closeAfterwards(HttpExchange exchange) {
        if (!keepAlive) {
            exchange.getResponseHeaders().set("Connection", "close");
        }
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", body.startsWith("<") ? "text/html" : "application/json");
        closeAfterwards(exchange);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static String envelope(long code, String msg, String dataJson) {
        return "{\"code\":" + code + ",\"msg\":" + quote(msg) + (dataJson == null ? "" : ",\"data\":" + dataJson) + "}";
    }

    static String quote(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
