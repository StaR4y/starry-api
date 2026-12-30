package tech.starryapi.proxy;

import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * An HTTP request a plugin has the host send for it, over the route of one of the host's accounts.
 *
 * @param accountId the account whose outbound route is used: the proxy channel it is bound to, and never a direct
 *     connection when it is bound to one. Null to choose by {@code proxyChannelId} instead
 * @param proxyChannelId used when {@code accountId} is null: the proxy channel to send through. Both null means a direct
 *     connection
 * @param method the HTTP method
 * @param url an {@code http} or {@code https} URL; {@code plugin:} URLs are refused
 * @param headers the request headers, sent as they are except the ones that frame the message or belong to one connection
 *     ({@code Host}, {@code Content-Length}, {@code Transfer-Encoding}, {@code Connection}, ...), which the host sets
 * @param body the whole request body, or null for none
 */
public record PluginEgressRequest(
    String accountId,
    UUID proxyChannelId,
    String method,
    URI url,
    Map<String, List<String>> headers,
    byte[] body
) {

    public PluginEgressRequest {
        method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        Objects.requireNonNull(url, "url");
        headers = immutableCopy(headers);
        body = body == null ? new byte[0] : body.clone();
    }

    @Override
    public byte[] body() {
        return body.clone();
    }

    private static Map<String, List<String>> immutableCopy(Map<String, List<String>> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, List<String>> copy = new LinkedHashMap<>(source.size() * 2);
        source.forEach((name, values) -> {
            if (name != null && values != null) {
                copy.put(name, List.copyOf(values));
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof PluginEgressRequest request
            && Objects.equals(accountId, request.accountId)
            && Objects.equals(proxyChannelId, request.proxyChannelId)
            && method.equals(request.method)
            && url.equals(request.url)
            && headers.equals(request.headers)
            && java.util.Arrays.equals(body, request.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(accountId, proxyChannelId, method, url, headers) * 31 + java.util.Arrays.hashCode(body);
    }

    /** Without the headers and the body, which carry credentials and prompts; and a request ends up in logs. */
    @Override
    public String toString() {
        return "PluginEgressRequest[accountId=" + accountId + ", proxyChannelId=" + proxyChannelId + ", method=" + method
            + ", host=" + url.getHost() + ", bodyLength=" + body.length + "]";
    }
}
