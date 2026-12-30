package tech.starryapi.plugin;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.pattern.PathPattern;

/**
 * Names a path by the route of this service that answers it: {@code GET /admin/accounts/42} is a call of
 * {@code GET /admin/accounts/{accountId}}. The audit counts calls by route, so that a plugin that walks over a thousand accounts
 * shows as one API it calls and not as a thousand.
 */
@Component
class PluginApiRoutes {
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "TRACE");

    private record Route(Set<String> methods, PathPattern pattern) {}

    private final ObjectProvider<RequestMappingHandlerMapping> mapping;
    private volatile List<Route> routes;

    @Autowired
    PluginApiRoutes(@Qualifier("requestMappingHandlerMapping") ObjectProvider<RequestMappingHandlerMapping> mapping) {
        this.mapping = mapping;
    }

    /** {@code METHOD /route/{id}}, or {@code METHOD *} for a path no route answers. */
    String of(String method, String path) {
        String verb = verb(method);
        PathPattern best = null;
        PathContainer parsed = parse(path);
        if (parsed != null) {
            for (Route route : routes()) {
                if (!route.methods().isEmpty() && !route.methods().contains(verb.equals("HEAD") ? "GET" : verb)) continue;
                if (route.pattern().matches(parsed)
                    && (best == null || PathPattern.SPECIFICITY_COMPARATOR.compare(route.pattern(), best) < 0)) best = route.pattern();
            }
        }
        return verb + " " + (best == null ? "*" : best.getPatternString());
    }

    /** Null for what is no path ({@code /%zz}): the call will be refused, and is still to be named. */
    private static PathContainer parse(String path) {
        try {
            return path == null ? null : PathContainer.parsePath(path);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    /** The method in capital letters; one that HTTP does not know is OTHER, so that what a plugin makes up is not taken for an API. */
    static String verb(String method) {
        String verb = method == null ? "" : method.toUpperCase(Locale.ROOT);
        return METHODS.contains(verb) ? verb : "OTHER";
    }

    private List<Route> routes() {
        List<Route> known = routes;
        if (known != null) return known;
        // The routes are the controllers' and do not change once the service is up.
        RequestMappingHandlerMapping handlers = mapping.getIfAvailable();
        known = handlers == null ? List.of() : handlers.getHandlerMethods().keySet().stream()
            .flatMap(info -> info.getPatternsCondition().getPatterns().stream().map(pattern -> new Route(
                info.getMethodsCondition().getMethods().stream().map(Enum::name).collect(Collectors.toUnmodifiableSet()), pattern)))
            .toList();
        return routes = known;
    }
}
