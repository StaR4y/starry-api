package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.netty.channel.AbortedException;
import tech.starryapi.admin.AdminPrincipal;
import tech.starryapi.common.ApiException;
import tech.starryapi.plugin.PluginAuditEntry.Action;
import tech.starryapi.plugin.PluginAuditEntry.Outcome;

class PluginApiCallTest {
    private static final AdminPrincipal ROOT = new AdminPrincipal("root-id", "root", "ADMIN", null, false);

    private static MockServerWebExchange exchange(String forwarded, String socket) {
        var request = MockServerHttpRequest.post("/admin/plugins/sample/actions/start?token=private-query");
        if (forwarded != null) request.header("X-Forwarded-For", forwarded);
        if (socket != null) request.remoteAddress(new InetSocketAddress(socket, 50000));
        return MockServerWebExchange.from(request);
    }

    private static PluginAuditEntry entry(MockServerWebExchange exchange) {
        return PluginApiCall.of(exchange, Action.START, "sample", ROOT, null).succeeded();
    }

    @Test void itIsNamedByTheRouteThatWasMatched() {
        var exchange = exchange(null, "192.0.2.1");
        assertThat(entry(exchange).operation()).as("before a route is known, the path without its query").isEqualTo("POST /admin/plugins/sample/actions/start");
        exchange.getAttributes().put(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, new PathPatternParser().parse("/admin/plugins/{id}/actions/{action}"));
        assertThat(entry(exchange).operation()).isEqualTo("POST /admin/plugins/{id}/actions/{action}");
        assertThat(entry(exchange).toString()).doesNotContain("private-query");
    }

    /** The header can be forged, so the address of the connection is there as well; what is no address is left out. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "-, 192.0.2.1, 192.0.2.1", "203.0.113.7, 10.0.0.1, 203.0.113.7 via 10.0.0.1", "'203.0.113.7, 198.51.100.2', 10.0.0.1, 203.0.113.7 via 10.0.0.1",
        "2001:db8::1, 10.0.0.1, 2001:db8::1 via 10.0.0.1", "192.0.2.1, 192.0.2.1, 192.0.2.1", "'', 10.0.0.1, 10.0.0.1",
        "<script>, 10.0.0.1, 10.0.0.1", "a b, 10.0.0.1, 10.0.0.1", "203.0.113.7, -, 203.0.113.7", "-, -, ''"
    })
    void itSaysWhereItCameFrom(String forwarded, String socket, String address) {
        assertThat(entry(exchange(forwarded, socket)).clientAddress()).isEqualTo(address);
    }

    @Test void aPluginIsNamedInsteadOfRoot() {
        var own = PluginApiCall.of(exchange(null, null), Action.START, "sample", ROOT, null).requested();
        assertThat(own.actor()).isEqualTo("root-id");
        assertThat(own.actorName()).isEqualTo("root");
        var plugins = PluginApiCall.of(exchange(null, null), Action.START, "sample", ROOT, "ops-sentinel").requested();
        assertThat(plugins.actor()).isEqualTo("plugin:ops-sentinel");
        assertThat(plugins.actorName()).isEqualTo("ops-sentinel");
        assertThat(plugins.source()).as("it called the management API all the same").isEqualTo(PluginAuditEntry.Source.MANAGEMENT);
    }

    @Test void aFailureIsReadAsTheCallerIsTold() {
        var expected = Map.<Throwable, Object[]>of(
            new ApiException(HttpStatus.UNAUTHORIZED, "A", ""), new Object[] {Outcome.DENIED, 401, "A"},
            new ApiException(HttpStatus.FORBIDDEN, "B", ""), new Object[] {Outcome.DENIED, 403, "B"},
            new ApiException(HttpStatus.TOO_MANY_REQUESTS, "C", ""), new Object[] {Outcome.DENIED, 429, "C"},
            new ApiException(HttpStatus.NOT_FOUND, "D", ""), new Object[] {Outcome.FAILED, 404, "D"},
            new ApiException(HttpStatus.GATEWAY_TIMEOUT, PluginRuntime.TIMEOUT_CODE, ""), new Object[] {Outcome.TIMEOUT, 504, PluginRuntime.TIMEOUT_CODE},
            new ServerWebInputException("private-reason"), new Object[] {Outcome.FAILED, 400, null},
            new DataBufferLimitException("private-reason"), new Object[] {Outcome.FAILED, 413, "PAYLOAD_TOO_LARGE"},
            new AbortedException("Connection has been closed"), new Object[] {Outcome.CANCELLED, null, "REQUEST_INCOMPLETE"},
            new IllegalStateException("private-reason"), new Object[] {Outcome.FAILED, 500, "INTERNAL_ERROR"});
        expected.forEach((failure, parts) -> {
            var row = PluginTestSupport.call().result(PluginApiCall.Result.of(failure));
            assertThat(row.outcome()).as(failure.toString()).isEqualTo(parts[0]);
            assertThat(row.status()).as(failure.toString()).isEqualTo(parts[1]);
            if (parts[2] != null) assertThat(row.errorCode()).as(failure.toString()).isEqualTo(parts[2]);
            assertThat(row.toString()).doesNotContain("private-reason");
        });
    }

    /** How a reset connection is reported on each system; a disk that is full is a failure of this service. */
    @Test void aRequestThatBreaksOffDidNotRunAndIsNoFailure() {
        for (var reset : List.of(new SocketException("Connection reset"), new IOException("Connection reset by peer"),
            new IOException("recvAddress(..) failed with error(-104): Connection reset by peer"))) {
            assertThat(PluginApiCall.Result.of(reset)).as(reset.toString())
                .isEqualTo(new PluginApiCall.Result(Outcome.CANCELLED, null, "REQUEST_INCOMPLETE", ""));
        }
        for (var failure : List.of(new IOException("No space left on device"), new IOException())) {
            assertThat(PluginApiCall.Result.of(failure)).isEqualTo(new PluginApiCall.Result(Outcome.FAILED, 500, "INTERNAL_ERROR", "IOException"));
        }
    }

    /** What somebody who is no administrator can make up is not in the row: another plugin or address each time would be another row. */
    @Test void aRefusedCallerIsNamedWithoutWhatTheyCanMakeUp() {
        var user = new AdminPrincipal("user-7", "someone", "USER", null, false);
        var row = PluginApiCall.refused(exchange("203.0.113.7", "192.0.2.1"), Action.START, user, null).requested();
        assertThat(row.actor()).isEqualTo("user-7");
        assertThat(row.operation()).isEqualTo("POST /admin/plugins/sample/actions/start");
        assertThat(row.pluginId()).isEmpty();
        assertThat(row.clientAddress()).isEqualTo("192.0.2.1");
    }

    @Test void whatIsNotedIsReadableAndHasNoCredentials() {
        var call = PluginTestSupport.call().note("file", "my plugin.jar").note("nothing", null).note("header", "token=private-value").note("n", 3);
        assertThat(call.requested().detail()).isEqualTo("file=\"my plugin.jar\" header=\"token=[REDACTED]\" n=3");
        assertThat(call.result(PluginApiCall.Result.of(new IllegalStateException())).detail()).endsWith("n=3 exception=IllegalStateException");
    }

    /** A row can always be written: its texts fit their columns whatever came from outside. */
    @Test void everyTextFitsItsColumn() {
        String text = "x".repeat(5000);
        var row = new PluginAuditEntry(PluginAuditEntry.Source.PLUGIN, null, text, text, text, text, Action.EGRESS, text, text, Outcome.FAILED, null, text, text,
            -5, -1, -1, null, null);
        assertThat(new int[] {row.pluginId().length(), row.actor().length(), row.actorName().length(), row.clientAddress().length(), row.operation().length(),
            row.target().length(), row.errorCode().length(), row.detail().length()}).containsExactly(80, 100, 100, 128, 200, 500, 100, 2000);
        assertThat(row.calls()).isEqualTo(1);
        assertThat(row.durationMs()).isZero();
        assertThat(row.at()).isNotNull().isEqualTo(row.firstAt());
        String emoji = "y".repeat(79) + "😀";
        assertThat(new PluginAuditEntry(PluginAuditEntry.Source.PLUGIN, null, emoji, null, null, null, Action.EGRESS, null, null, Outcome.FAILED, null, null, null,
            1, 0, 0, null, null).pluginId()).isEqualTo("y".repeat(79));
        assertThat(new PluginAuditEntry(PluginAuditEntry.Source.PLUGIN, null, "a", "b", "c", "d", Action.EGRESS, "line\nbreak\0", "/x?token=private-value", Outcome.FAILED,
            null, "", "", 1, 0, 0, null, null).toString()).doesNotContain("\n", "\0", "private-value");
    }
}
