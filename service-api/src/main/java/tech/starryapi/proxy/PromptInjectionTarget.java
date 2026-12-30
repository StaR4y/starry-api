package tech.starryapi.proxy;

/**
 * What a provider may know about one request, and nothing more: no message content, no credentials, no headers. The
 * last three components are facts about the request that a provider can not otherwise see; they are booleans and a client
 * label, never text of the conversation.
 *
 * @param protocol {@code openai}, {@code anthropic} or {@code gemini} — the endpoint the caller spoke, not the upstream
 * @param model the model id as the caller wrote it, before model mapping; it may still carry a source-pool suffix such as
 *     {@code claude-sonnet-4.5@l2}, which the gateway takes off only after the providers have been asked
 * @param apiKeyId the API key that made the request; empty for callers without one
 * @param path the request path, so a provider can tell tiers or suffixes apart
 * @param streaming whether the caller asked for a streamed response
 * @param userAgent the {@code User-Agent} of the caller (control characters removed, at most 200 characters), which tells
 *     one client application from another; empty when the caller sent none
 * @param hasTools whether the request carries tool definitions, which is what tells an agent from a plain chat
 * @param hasSystem whether the caller sent instructions of its own: a non-blank {@code system} or {@code developer} message
 */
public record PromptInjectionTarget(
    String protocol,
    String model,
    String apiKeyId,
    String path,
    boolean streaming,
    String userAgent,
    boolean hasTools,
    boolean hasSystem
) {

    public PromptInjectionTarget {
        protocol = protocol == null ? "" : protocol;
        model = model == null ? "" : model;
        apiKeyId = apiKeyId == null ? "" : apiKeyId;
        path = path == null ? "" : path;
        userAgent = userAgent == null ? "" : userAgent;
    }

    /** The facts every release of the extension point has had; the rest are unknown (empty, false). */
    public PromptInjectionTarget(String protocol, String model, String apiKeyId, String path, boolean streaming) {
        this(protocol, model, apiKeyId, path, streaming, "", false, false);
    }
}
