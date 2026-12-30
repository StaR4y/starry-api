package tech.starryapi.proxy;

/**
 * The failure of one {@link PluginEgress#exchange} before the remote server gave an answer: the request did not go out, the
 * connection broke, or the answer did not come in time. It carries the one thing a plugin must know to decide what to do
 * next, which is whether the request may have reached the remote server.
 *
 * <ul>
 *   <li>{@link #requestMayHaveBeenSent()} is {@code false}: the failure proves that nothing was sent. Exactly these failures
 *       do: a refused connection, a host that did not resolve, no route to the host, a connect timeout, no connection to be
 *       had from the pool, a proxy that could not be connected to, an SSL handshake exception or a handshake timeout, and a
 *       failure of the account's own outbound route that says it wrote nothing. The request can go to another account and
 *       nobody has generated or been billed for anything.
 *   <li>{@code true}: the request was written, or the host cannot prove it was not, so the remote server may be working on
 *       it, or have finished: a timeout after the write, a connection reset while waiting, and any failure not listed above,
 *       such as a TLS failure that is not a handshake exception or a handshake that was cut off by a reset. Whatever the host
 *       cannot prove was not sent is reported as "may have been sent", although some of those requests never went out.
 *       Doing the same request again, on this account or another, may generate and bill it twice.
 * </ul>
 *
 * <p>A plugin that serves an account ({@link PluginUpstream#handle}) lets the exception of its egress call go out of its
 * flux as it is, or fails the flux with one of its own for a failure that is its own (its timeout while waiting for the
 * remote server, an answer that broke off): the host then treats the request exactly as it treats the failures of its own
 * outbound route, looking for this exception in the cause chain of the flux's error. Any other failure of a plugin is read as
 * "may have been sent", so only a plugin that knows better, and says so with {@code false}, lets the request go to another
 * account. The message is a fixed text that names neither a host nor a credential; the cause, kept for diagnostics, can name
 * both, so it must not be logged or put into an answer.
 */
public final class PluginEgressException extends RuntimeException {

    private final boolean requestMayHaveBeenSent;

    public PluginEgressException(String message, boolean requestMayHaveBeenSent, Throwable cause) {
        super(message, cause);
        this.requestMayHaveBeenSent = requestMayHaveBeenSent;
    }

    /** Whether the request may have reached the remote server; see the class comment for what each answer means. */
    public boolean requestMayHaveBeenSent() {
        return requestMayHaveBeenSent;
    }

    /** The first {@code PluginEgressException} in the cause chain of {@code error} (at most 32 levels), or null. */
    public static PluginEgressException find(Throwable error) {
        for (int depth = 0; error != null && depth < 32; depth++, error = error.getCause()) {
            if (error instanceof PluginEgressException found) {
                return found;
            }
        }
        return null;
    }
}
