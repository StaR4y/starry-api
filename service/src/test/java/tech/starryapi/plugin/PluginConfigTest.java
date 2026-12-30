package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tech.starryapi.config.JacksonConfig;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Reading a plugin's configuration and writing it again must not change what nobody touched. */
class PluginConfigTest {
    private final ObjectMapper json = JacksonConfig.newMapper();

    private JsonNode node(String text) { return PluginConfig.read(json, "{\"v\":" + text + "}").get("v"); }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"rate\":0.70,\"exact\":0.12345678901234567890123,\"big\":123456789012345678901234567890,\"n\":1.0,\"e\":-0.0001}",
        "{\"text\":\"中文 \\\" \\\\ \\n\",\"list\":[1,2.50,null,true,{\"a\":[]}],\"nothing\":null,\"empty\":{}}",
        "{\"b\":1,\"a\":2}"
    })
    void whatIsReadIsWrittenAsItWas(String stored) {
        assertThat(json.writeValueAsString(PluginConfig.read(json, stored))).isEqualTo(stored);
    }

    @Test void aNumberWithAnExponentKeepsItsValue() {
        for (String number : new String[] {"1E+3", "1.5e10", "2E-7"}) {
            String written = json.writeValueAsString(node(number));
            assertThat(new java.math.BigDecimal(written)).as(number).isEqualByComparingTo(new java.math.BigDecimal(number));
        }
    }

    @Test void whatIsNoObjectHoldsNoSettings() {
        for (String stored : new String[] {null, "", " ", "[]", "1", "null", "{"}) {
            assertThat(PluginConfig.read(json, stored).size()).as(stored).isZero();
        }
    }

    @Test void settingsAreComparedByWhatTheySay() {
        assertThat(PluginConfig.same(node("1"), node("1.0"))).isTrue();
        assertThat(PluginConfig.same(node("0.70"), node("0.7"))).isTrue();
        assertThat(PluginConfig.same(node("[1,{\"a\":2.0}]"), node("[1.0,{\"a\":2}]"))).isTrue();
        assertThat(PluginConfig.same(node("{\"a\":1,\"b\":2}"), node("{\"b\":2,\"a\":1}"))).isTrue();
        assertThat(PluginConfig.same(null, node("null"))).as("neither is set").isTrue();
        assertThat(PluginConfig.same(null, null)).isTrue();

        assertThat(PluginConfig.same(node("1"), node("1.0000000000000001"))).isFalse();
        assertThat(PluginConfig.same(node("1"), node("\"1\""))).isFalse();
        assertThat(PluginConfig.same(node("true"), node("1"))).isFalse();
        assertThat(PluginConfig.same(node("[1,2]"), node("[2,1]"))).isFalse();
        assertThat(PluginConfig.same(node("0"), null)).isFalse();
        assertThat(PluginConfig.same(null, node("\"\""))).as("an empty text is one").isFalse();
        assertThat(PluginConfig.same(node("{\"a\":1}"), node("{\"a\":1,\"b\":null}"))).isFalse();
    }

    @Test void whatChangedIsNamedAndNeverShown() {
        var before = PluginConfig.read(json, "{\"kept\":1.0,\"changed\":\"private-old\",\"gone\":true,\"unset\":null}");
        var after = PluginConfig.read(json, "{\"kept\":1,\"changed\":\"private-new\",\"added\":[],\"nothing\":null}");
        assertThat(PluginConfig.changed(before, after)).containsExactly("changed", "added", "gone");
        assertThat(PluginConfig.names(PluginConfig.changed(before, after))).isEqualTo("changed,added,gone");
        assertThat(PluginConfig.names(PluginConfig.changed(before, before))).isEqualTo("nothing");
    }
}
