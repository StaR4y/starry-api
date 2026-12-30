package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

class PluginApiRoutesTest {
    @RestController
    static class Accounts {
        @GetMapping("/admin/accounts") public String list() { return ""; }
        @GetMapping("/admin/accounts/{accountId}") public String one() { return ""; }
        @GetMapping("/admin/accounts/export") public String export() { return ""; }
        @DeleteMapping("/admin/accounts/{accountId}") public String remove() { return ""; }
        @PostMapping({"/v1/messages", "/messages"}) public String messages() { return ""; }
        @RequestMapping("/any/{rest:.+}") public String any() { return ""; }
    }

    private final PluginApiRoutes routes = routes();

    @SuppressWarnings("unchecked")
    private static PluginApiRoutes routes() {
        var context = new StaticApplicationContext();
        context.registerSingleton("accounts", Accounts.class);
        context.refresh();
        var mapping = new RequestMappingHandlerMapping();
        mapping.setApplicationContext(context);
        mapping.afterPropertiesSet();
        ObjectProvider<RequestMappingHandlerMapping> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mapping);
        return new PluginApiRoutes(provider);
    }

    @ParameterizedTest
    @CsvSource(delimiterString = " -> ", value = {
        "GET /admin/accounts -> GET /admin/accounts", "get /admin/accounts/42 -> GET /admin/accounts/{accountId}",
        "HEAD /admin/accounts/42 -> HEAD /admin/accounts/{accountId}", "DELETE /admin/accounts/42 -> DELETE /admin/accounts/{accountId}",
        "GET /admin/accounts/export -> GET /admin/accounts/export", "POST /admin/accounts/42 -> POST *", "GET /nothing/here -> GET *",
        "POST /messages -> POST /messages", "PATCH /any/thing -> PATCH /any/{rest:.+}", "STEAL /admin/accounts -> OTHER *",
        "GET //evil -> GET *", "GET \\bad -> GET *", "GET %zz -> GET *"
    })
    void aPathIsNamedByTheRouteThatAnswersIt(String call, String name) {
        String[] parts = call.split(" ", 2);
        assertThat(routes.of(parts[0], parts[1])).isEqualTo(name);
    }

    @Test void whatIsNoPathOrNoMethodHasANameToo() {
        assertThat(routes.of(null, "/admin/accounts")).isEqualTo("OTHER *");
        assertThat(routes.of("GET", null)).isEqualTo("GET *");
        assertThat(routes.of("GET", "")).isEqualTo("GET *");
        assertThat(PluginTestSupport.routes().of("GET", "/admin/accounts")).as("before the routes are known").isEqualTo("GET *");
    }
}
