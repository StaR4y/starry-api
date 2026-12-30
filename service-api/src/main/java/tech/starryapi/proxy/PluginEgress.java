package tech.starryapi.proxy;

import reactor.core.publisher.Flux;

/**
 * How a plugin reaches a remote server: through the host, over the outbound route of one of the host's accounts, so that
 * a plugin-served account goes out through the proxy channel the administrator bound it to (a plugin has no route of its
 * own). A plugin obtains this bean through the plugin SDK ({@code context().service(PluginEgress.class)}).
 */
public interface PluginEgress {

    /**
     * One HTTP round trip: the answer's {@link PluginWireEvent.Head}, then its body as {@link PluginWireEvent.Data}
     * chunks as they arrive (the body is not buffered whole). Cancelling the subscription, at the Head as well as in the body,
     * releases the connection. Redirects are not followed.
     *
     * <p>Every failure is the stream's error, and the one thing to read from it is whether the request may have been sent:
     * <ul>
     *   <li>before the Head it is a {@link PluginEgressException}. Its {@link PluginEgressException#requestMayHaveBeenSent()
     *       flag} is {@code false} only for the failures that prove the request did not leave: a refused connection, a host that
     *       did not resolve, no route to the host, a connect timeout, no connection to be had from the pool, a proxy that
     *       could not be connected to, an SSL handshake exception or a handshake timeout, and a failure of the account's own
     *       outbound route that says nothing was written. It is {@code true} for everything else: a timeout while waiting for
     *       the answer, a connection that was reset or closed, a TLS failure that is not a handshake exception, a handshake
     *       that broke off by a reset. Those are reported as "may have been sent" even when the request had in fact not
     *       gone out, because the host cannot tell; the rule is the one the host applies to its own requests. Its message is a
     *       fixed text; the cause, for diagnostics, can name a host and must not be logged or put into an answer;
     *   <li>an {@link IllegalArgumentException} when the request itself is refused (a URL that is not {@code http} or
     *       {@code https}, a URL without a host, an account that does not exist): nothing was attempted;
     *   <li>after the Head the answer was cut short, so the request was sent: the error is the transport's own.
     * </ul>
     *
     * <p>A status such as 402, 429 or 5xx is an answer, not a failure: it comes as a Head.
     */
    Flux<PluginWireEvent> exchange(PluginEgressRequest request);
}
