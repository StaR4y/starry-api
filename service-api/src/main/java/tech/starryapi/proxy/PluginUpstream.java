package tech.starryapi.proxy;

import reactor.core.publisher.Flux;

/**
 * What a plugin offers the host as the upstream of accounts whose Base URL is {@code plugin://<owner>/<accountId>/...}.
 * Such an account is an ordinary account of a custom vendor to everything else in the host (its limits, its tests, its
 * statistics, its billing); only the last step differs: the request is not sent over the network but handed to
 * {@link #handle}, and the answer is read from the events it returns. Register it with {@link PluginUpstreamRegistry}.
 */
public interface PluginUpstream {

    /**
     * Answers one request: a {@link PluginWireEvent.Head} (the HTTP status and headers) first, then the body as
     * {@link PluginWireEvent.Data} chunks. A stream that completes is a complete answer.
     *
     * <p>Failure is the flux's error, and the host reads one thing from it: whether the request may have been served. Every
     * failure on the plugin's side is read as "it may have been": an exception, a timeout, a flux that completes without a Head,
     * a Head the host cannot use, an error before the Head as well as one after it. The host then does not send the request to
     * another account, since the work may have been done (and billed). The only error that says otherwise is a
     * {@link PluginEgressException} whose {@link PluginEgressException#requestMayHaveBeenSent()} is false, in the error or
     * anywhere in its cause chain, raised before the Head: a plugin that talks to a remote server through {@link PluginEgress}
     * lets the exception of that call go out of its flux as it is (or fails with one of its own, for a failure it can prove
     * left nothing behind), and the host then treats the request as it treats a failure of its own outbound route, and tries
     * another account. After the Head the request is always read as sent.
     *
     * <p>Report an answer that is a failure of the remote service as a Head with its HTTP status: only an answered Head such
     * as 402 for an account out of credit, 429 with {@code retry-after} for a limit, 401 or 403 for a refused credential, 5xx
     * for a failing service, and an OpenAI error body, is classified and failed over like any upstream's answer. Do not put
     * the remote service's own words, a token, or the caller's prompt into an exception message.
     *
     * <p>The host ends the call, by cancelling the returned flux and failing the request, when the plugin is stopped,
     * reloaded or removed while it runs; a flux that is cancelled should stop its work and release what it holds.
     *
     * <p>The host subscribes to the returned flux on a thread that may block, but a plugin should not rely on that: it
     * should do its work reactively. The flux is cancelled when the caller goes away.
     */
    Flux<PluginWireEvent> handle(PluginUpstreamRequest request);

    /**
     * Whether the account can serve the model. {@code model} is the model name the host routes by, lower-case and as
     * the caller wrote it: the plugin knows its own spellings (the host knows no more than the prefix it declared), so a plugin that names its models
     * {@code workbuddy-<id>} must accept that spelling, the bare {@code <id>}, and {@code openai/<id>}, here and in the
     * {@code model} of the request body of {@link #handle} (an account test uses the bare id).
     *
     * <p>The model need not be one the catalog offers: the host routes to the plugin every model of its vendor, those the catalog
     * lists switched off or no longer lists, and those that no provider lists (not synced yet, mistyped) whose id starts with the
     * prefix the plugin declared when it registered ({@link PluginUpstreamRegistry#register(String, String, String, PluginUpstream)}).
     * A model the plugin does not know is for the plugin to refuse, with an answer or by not serving it here: the request then
     * ends in the plugin's pool and never in another provider's account.
     *
     * <p>It is asked on the hot path of choosing an account, for every account of the vendor: it must be cheap and must
     * not block. The default serves everything.
     */
    default boolean serves(String accountId, String model) {
        return true;
    }
}
