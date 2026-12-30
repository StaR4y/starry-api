package tech.starryapi.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * A request the host hands to a plugin instead of sending it over the network: the Base URL of an account is
 * {@code plugin://<owner>/<accountId>/...}, and the plugin registered under {@code <owner>} answers it
 * ({@link PluginUpstream#handle}).
 *
 * <p>The Base URL {@code plugin://workbuddy/wb-42/v1} of a chat request arrives as {@code accountId "wb-42"}, {@code path
 * "/v1/chat/completions"}.
 *
 * @param accountId the first path segment after the owner, URL-decoded: the host account the request is made for. It arrives
 *     as the Base URL spells it once the web client has expanded that URL as a URI template, which re-encodes a {@code %} (an
 *     administrator's {@code a%20b} arrives as the text {@code a%20b}, not as {@code a b}); a URI built by code instead of by
 *     the template reaches the plugin decoded once ({@code a%2Fb} as {@code a/b}). The host passes on any text, so a plugin
 *     must validate the id before it uses it in a path, a file name or a query, and should keep its own account ids to
 *     {@code [A-Za-z0-9_-]}, which no encoding changes
 * @param method the HTTP method, upper case
 * @param path what follows the account id, starting with {@code /} ({@code "/"} when nothing does); as it was written,
 *     not decoded
 * @param query the raw query string, or null when there is none
 * @param headers the request headers with lower-case names, as the host sent them. They include the credential of the
 *     account ({@code authorization: Bearer <access token>}); a plugin must not pass them on to a remote server as they are
 * @param body the whole request body; empty for a request without one
 */
public record PluginUpstreamRequest(
    String accountId,
    String method,
    String path,
    String query,
    Map<String, List<String>> headers,
    byte[] body
) {

    public PluginUpstreamRequest {
        Objects.requireNonNull(accountId, "accountId");
        method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        path = path == null || path.isEmpty() ? "/" : path;
        headers = lowerCased(headers);
        body = body == null ? new byte[0] : body.clone();
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    private static Map<String, List<String>> lowerCased(Map<String, List<String>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> merged = new LinkedHashMap<>(source.size() * 2);
        source.forEach((name, values) -> {
            if (name == null || values == null) {
                return;
            }
            merged.computeIfAbsent(name.toLowerCase(Locale.ROOT), key -> new ArrayList<>()).addAll(values);
        });
        merged.replaceAll((name, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(merged);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PluginUpstreamRequest request
            && accountId.equals(request.accountId)
            && method.equals(request.method)
            && path.equals(request.path)
            && Objects.equals(query, request.query)
            && headers.equals(request.headers)
            && java.util.Arrays.equals(body, request.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(accountId, method, path, query, headers) * 31 + java.util.Arrays.hashCode(body);
    }

    /** Without the headers and the body: they carry the credential of the account and the prompt of the caller, and a request ends up in logs. */
    @Override
    public String toString() {
        return "PluginUpstreamRequest[accountId=" + accountId + ", method=" + method + ", path=" + path
            + ", query=" + query + ", bodyLength=" + body.length + "]";
    }
}
