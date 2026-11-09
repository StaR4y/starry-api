package tech.starryapi.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class LegalAgreementsTest {
    private final LegalAgreements agreements = new LegalAgreements();

    @Test
    void bothAgreementsShipInBothLanguagesWithOneVersionAndTheDigestOfTheirText() throws IOException {
        for (var kind : LegalAgreements.Kind.values()) {
            var chinese = agreements.get(kind, "zh-CN");
            var english = agreements.get(kind, "en-US");
            assertThat(chinese.version()).matches("\\d+\\.\\d+").isEqualTo(english.version());
            assertThat(chinese.locale()).isEqualTo("zh-CN");
            assertThat(english.locale()).isEqualTo("en-US");
            assertThat(chinese.sha256()).hasSize(64).isNotEqualTo(english.sha256());
            // What the console shows is docs/legal byte for byte.
            String file = kind == LegalAgreements.Kind.DEPLOYMENT ? "DEPLOYMENT_AGREEMENT" : "PLUGIN_AGREEMENT";
            assertThat(chinese.markdown()).isEqualTo(read("../docs/legal/" + file + ".md"));
            assertThat(english.markdown()).isEqualTo(read("../docs/legal/" + file + ".en.md"));
        }
        assertThat(agreements.get(LegalAgreements.Kind.DEPLOYMENT, "zh-CN").title()).isEqualTo("Starry API 部署与运营协议");
        assertThat(agreements.get(LegalAgreements.Kind.PLUGIN, "en-US").title())
            .isEqualTo("Starry API Plugin License and Use Agreement");
    }

    @Test
    void anyEnglishLocaleGetsTheEnglishTextAndEverythingElseTheChinese() {
        assertThat(agreements.get(LegalAgreements.Kind.DEPLOYMENT, "en").locale()).isEqualTo("en-US");
        assertThat(agreements.get(LegalAgreements.Kind.DEPLOYMENT, "EN-gb").locale()).isEqualTo("en-US");
        assertThat(agreements.get(LegalAgreements.Kind.DEPLOYMENT, null).locale()).isEqualTo("zh-CN");
        assertThat(agreements.get(LegalAgreements.Kind.DEPLOYMENT, "fr").locale()).isEqualTo("zh-CN");
        assertThat(LegalAgreements.Kind.of("plugin")).isEqualTo(LegalAgreements.Kind.PLUGIN);
        assertThat(LegalAgreements.Kind.of("license")).isNull();
    }

    @Test
    void theAgreementsPutTheResponsibilityOnTheDeployerAndLeaveTheOpenSourceLicenceAsItIs() {
        var deployment = agreements.get(LegalAgreements.Kind.DEPLOYMENT, "zh-CN").markdown();
        assertThat(deployment)
            .contains("**你是你的部署及其全部服务的唯一运营者和责任主体。")
            .contains("均由你自行承担，与项目方无关。**")
            .contains("本协议不对上述许可证授予的权利附加任何限制；本协议与这些许可证冲突时，以许可证为准。")
            .contains("法律规定不得排除或者限制的责任，不受前款影响。")
            .contains("两者不一致时以中文版本为准");
        var plugin = agreements.get(LegalAgreements.Kind.PLUGIN, "zh-CN").markdown();
        assertThat(plugin)
            .contains("**项目方不审查、不签名、不分发、不推荐、不担保任何第三方插件。**")
            .contains("均由你自行承担，与项目方无关。**")
            .contains("附加许可以 NOTICE 第 2 节的英文原文为准");
        var english = agreements.get(LegalAgreements.Kind.DEPLOYMENT, "en-US").markdown();
        assertThat(english)
            .contains("is borne by you alone and not by the project.**")
            .contains("It places no restriction on the rights those licenses grant; where it conflicts with them, the licenses prevail.")
            .contains("Where the two differ, the Chinese version prevails.");
    }

    private static String read(String path) throws IOException {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }
}
