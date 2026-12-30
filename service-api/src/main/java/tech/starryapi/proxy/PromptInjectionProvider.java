package tech.starryapi.proxy;

import java.util.List;

/**
 * A source of prompt sections that the gateway splices into the caller's request before dispatch.
 *
 * <p>Implementations are registered through {@link PromptInjectionRegistry}; a request that no provider answers is left
 * untouched. A provider decides <em>whether</em> a request matches (model, protocol, key, client, streaming, tools) and
 * returns the text; the gateway owns the wire mechanics, so a provider never has to know how OpenAI, Anthropic and Gemini
 * bodies differ.
 */
public interface PromptInjectionProvider {

    /** Sections to add to one request; return an empty list to leave the request as the client sent it. */
    List<PromptInjectionSection> sections(PromptInjectionTarget target);

    /**
     * Told, after the gateway has merged all providers' sections into the request, what became of this provider's
     * sections: one outcome per section it returned, in the order it returned them. The default does nothing.
     *
     * <p>It runs on the request thread right after {@link #sections}, so it must be as cheap and as non-blocking; it is
     * best effort (an exception is logged and dropped) and it is not called when {@code sections} returned nothing.
     */
    default void outcomes(PromptInjectionTarget target, List<PromptInjectionOutcome> outcomes) {
    }
}
