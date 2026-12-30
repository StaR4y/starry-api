package tech.starryapi.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.codec.autoconfigure.CodecsAutoConfiguration;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import tech.starryapi.account.ProxyAccountEntity;
import tech.starryapi.egress.AccountEgressTransport;
import tech.starryapi.egress.EgressProperties;
import tech.starryapi.plugin.PluginUpstreamHub;
import tech.starryapi.plugin.PluginUpstreamTransport;
import tech.starryapi.proxy.PluginUpstream;
import tech.starryapi.proxy.PluginUpstreamRequest;
import tech.starryapi.proxy.PluginWireEvent;

/**
 * The shared upstream client with a plugin transport in it: it answers {@code plugin://} requests before the account egress
 * filter sees them, and leaves every other request to the rest of the chain. Without such a transport (every deployment that
 * has no plugin-served account) the client is the one it always was.
 */
class HttpClientConfigPluginTransportTest {

    private static ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class, CodecsAutoConfiguration.class))
            .withUserConfiguration(JacksonConfig.class, HttpClientConfig.class)
            .withBean(ProxyProperties.class, ProxyProperties::new)
            // A transport with no database behind it: a request that carries an account attribute fails in it.
            .withBean(AccountEgressTransport.class, () -> new AccountEgressTransport(
                null, null, new EgressProperties(), new ProxyProperties(), null));
    }

    private static ProxyAccountEntity account() {
        ProxyAccountEntity account = new ProxyAccountEntity();
        account.setAccountId("wb-1");
        account.setProvider("WorkBuddy");
        account.setAuthMethod("api-key");
        account.setBaseUrl("plugin://workbuddy/wb-1/v1");
        return account;
    }

    private static PluginUpstream answering(List<PluginUpstreamRequest> received) {
        return new PluginUpstream() {
            @Override
            public Flux<PluginWireEvent> handle(PluginUpstreamRequest request) {
                received.add(request);
                return Flux.just(
                    new PluginWireEvent.Head(200, java.util.Map.of("content-type", List.of("text/plain"))),
                    new PluginWireEvent.Data("from the plugin".getBytes(StandardCharsets.UTF_8)));
            }
        };
    }

    @Test
    void aPluginRequestThatCarriesAnAccountIsAnsweredByThePluginAndNeverReachesTheEgressFilter() {
        List<PluginUpstreamRequest> received = new CopyOnWriteArrayList<>();
        runner().withBean(PluginUpstreamHub.class).withBean(PluginUpstreamTransport.class).run(context -> {
            assertThat(context).hasNotFailed();
            context.getBean(PluginUpstreamHub.class).register("workbuddy", "WorkBuddy", answering(received));
            WebClient client = context.getBean("upstreamWebClient", WebClient.class);

            String body = client.post().uri("plugin://workbuddy/wb-1/v1/chat/completions")
                .attribute(AccountEgressTransport.ACCOUNT, account())
                .bodyValue("{}")
                .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));

            assertThat(body).isEqualTo("from the plugin");
            assertThat(received).singleElement().satisfies(request -> {
                assertThat(request.accountId()).isEqualTo("wb-1");
                assertThat(request.path()).isEqualTo("/v1/chat/completions");
            });
        });
    }

    @Test
    void withoutAPluginTransportTheSameRequestIsLeftToTheEgressFilterAndTheClientIsAsItWas() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(PluginUpstreamTransport.class);
            WebClient client = context.getBean("upstreamWebClient", WebClient.class);

            // The egress filter has no database here, so a request carrying an account fails in it.
            assertThatThrownBy(() -> client.post().uri("plugin://workbuddy/wb-1/v1/chat/completions")
                .attribute(AccountEgressTransport.ACCOUNT, account())
                .bodyValue("{}")
                .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30)))
                .isInstanceOf(RuntimeException.class);
        });
    }

    @Test
    void otherRequestsStillGoToTheNetworkWithThePluginTransportInTheChain() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hello", exchange -> {
            byte[] body = "from the network".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            runner().withBean(PluginUpstreamHub.class).withBean(PluginUpstreamTransport.class).run(context -> {
                WebClient client = context.getBean("upstreamWebClient", WebClient.class);

                String body = client.get().uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hello"))
                    .retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));

                assertThat(body).isEqualTo("from the network");
            });
        } finally {
            server.stop(0);
        }
    }
}
