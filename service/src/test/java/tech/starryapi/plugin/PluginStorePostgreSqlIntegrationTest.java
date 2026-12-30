package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import tech.starryapi.postgresql.PostgreSqlIntegrationTestSupport;

/** What the database makes sure of when several things happen to the plugins at once. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
    "spring.main.lazy-initialization=true", "spring.jmx.enabled=false", "starry.stats.aggregation-enabled=false"
})
class PluginStorePostgreSqlIntegrationTest extends PostgreSqlIntegrationTestSupport {
    private static final String ID = "store-test";
    @Autowired PluginStore store;

    @BeforeEach void install() {
        store.save(new PluginStore.Installed(ID, "1.0.0", "", "", "0".repeat(64), 1, false, "{}", Instant.now())).block();
        store.mode(true).block();
    }

    @AfterEach void remove() {
        store.mode(false).block();
        store.remove(ID).block();
    }

    private boolean startsWithTheService() {
        return store.installed().filter(plugin -> plugin.id().equals(ID)).map(PluginStore.Installed::autoStart).blockFirst();
    }

    @Test void aPluginIsNotedToStartWithTheServiceOnlyWhileDeveloperModeIsOn() {
        store.autoStart(ID, true).block();
        assertThat(startsWithTheService()).isTrue();
        store.autoStart(ID, false).block();
        assertThat(startsWithTheService()).isFalse();
        store.mode(false).block();
        store.autoStart(ID, true).block();
        assertThat(startsWithTheService()).isFalse();
    }

    /** The note of a plugin that is just starting waits for the change of the mode, and is then too late. */
    @Test void aPluginThatStartsWhileTheModeIsTurnedOffIsNotNoted() {
        Sinks.One<Boolean> locked = Sinks.one(), goOn = Sinks.one();
        var off = store.locked(state -> {
            locked.tryEmitValue(true);
            return goOn.asMono().then(store.mode(false)).then(store.stopAll()).thenReturn(true);
        }).toFuture();
        assertThat(locked.asMono().block(Duration.ofSeconds(10))).isTrue();
        var noted = store.autoStart(ID, true).thenReturn(true).toFuture();
        assertThatThrownBy(() -> Mono.fromFuture(noted, true).block(Duration.ofMillis(300))).as("it waits").isInstanceOf(IllegalStateException.class);
        goOn.tryEmitValue(true);
        assertThat(off).succeedsWithin(Duration.ofSeconds(10));
        assertThat(noted).succeedsWithin(Duration.ofSeconds(10));
        assertThat(startsWithTheService()).isFalse();
    }
}
