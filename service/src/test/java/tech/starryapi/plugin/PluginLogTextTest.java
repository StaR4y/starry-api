package tech.starryapi.plugin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PluginLogTextTest {
    @ParameterizedTest
    @CsvSource(delimiterString = " => ", quoteCharacter = '`', value = {
        "Authorization: Bearer abc.def-ghi_jkl => Authorization: Bearer [REDACTED]",
        "authorization=Basic dXNlcjpwYXNz next => authorization=Basic [REDACTED] next",
        "{\"Authorization\":\"Bearer secretvalue\",\"x\":1} => {\"Authorization\":\"Bearer [REDACTED]\",\"x\":1}",
        "Proxy-Authorization: Basic Zm9vOmJhcg== => Proxy-Authorization: Basic [REDACTED]",
        "{authorization=[Bearer abcdef], accept=[*/*]} => {authorization=[Bearer [REDACTED]], accept=[*/*]}",
        "{Authorization=[abcdef]} => {Authorization=[[REDACTED]]}",
        "{\"authorization\":[\"Bearer abcdef\"]} => {\"authorization\":[\"Bearer [REDACTED]\"]}",
        "[Authorization:\"Bearer abcdef\", Accept:\"*/*\"] => [Authorization:\"Bearer [REDACTED]\", Accept:\"*/*\"]",
        "Authorization: ApiKey abcdef, Authorization: Other abcdefgh1 => Authorization: ApiKey [REDACTED], Authorization: Other [REDACTED]",
        "Authorization: Digest username=\"a\", response=\"6629fae4\" => Authorization: Digest [REDACTED]",
        "authorization: AWS4-HMAC-SHA256 Credential=A/b, Signature=fe5f => authorization: AWS4-HMAC-SHA256 [REDACTED]",
        "sent basic dXNlcjpwYXNzd29yZA== to it => sent basic [REDACTED] to it",
        "sent bearer abcdefgh12345 to it => sent bearer [REDACTED] to it",
        "password=hidden token:secretvalue => password=[REDACTED] token:[REDACTED]",
        "{\"password\": \"with space, and comma\", \"a\": 1} => {\"password\": [REDACTED], \"a\": 1}",
        "db_password='x y' client-secret=abc refresh_token=def => db_password=[REDACTED] client-secret=[REDACTED] refresh_token=[REDACTED]",
        "apiKey=k1 api_key: k2 access-key=k3 private_key=k4 => apiKey=[REDACTED] api_key: [REDACTED] access-key=[REDACTED] private_key=[REDACTED]",
        "{\"accessToken\":\"abc\",\"refreshToken\":\"def\",\"clientSecret\":\"g h\"} => {\"accessToken\":[REDACTED],\"refreshToken\":[REDACTED],\"clientSecret\":[REDACTED]}",
        "{\\\"password\\\":\\\"abc def\\\",\\\"n\\\":1} => {\\\"password\\\":[REDACTED],\\\"n\\\":1}",
        "{\"password\":\"ab\\\"cd, ef\",\"n\":1} => {\"password\":[REDACTED],\"n\":1}",
        "{\\\"password\\\":\\\"ab\\\\\\\"cd, ef\\\",\\\"n\\\":1} => {\\\"password\\\":[REDACTED],\\\"n\\\":1}",
        "password=\"not closed, cut here => password=[REDACTED]",
        "password=ab;cd,ef)gh next => password=[REDACTED] next",
        "{password=ab,cd, user=bob, smtp_pass=x} => {password=[REDACTED], user=bob, smtp_pass=[REDACTED]}",
        "{x-api-key=[one, two], a=[b]} => {x-api-key=[REDACTED], a=[b]}",
        "credentials={user=a, key=b} done => credentials=[REDACTED] done",
        "run --password hunter2 --token \"a b\" -x => run --password [REDACTED] --token [REDACTED] -x",
        "x-api-key: abc db.password=def => x-api-key: [REDACTED] db.password=[REDACTED]",
        "sessionid=1234 session_id: 5 => sessionid=[REDACTED] session_id: [REDACTED]",
        "Cookie: a=b; c=d; e and Set-Cookie: sid=1; Path=/ => Cookie: [REDACTED] and Set-Cookie: [REDACTED]",
        "{\"cookie\":\"a=b; c=d\",\"n\":1} => {\"cookie\":[REDACTED],\"n\":1}",
        "{set-cookie=[a=b; Path=/, c=d; Path=/], n=[1]} => {set-cookie=[REDACTED], n=[1]}",
        "https://user:pa55@proxy.test:8080/x => https://[REDACTED]@proxy.test:8080/x",
        "GET https://a.test/cb?code=4/0AfJohXk9&state=af0ifjsldkj7&page=2 => GET https://a.test/cb?code=[REDACTED]&state=[REDACTED]&page=2",
        "/login?pass=hunter2&api_key=k&x=1 => /login?pass=[REDACTED]&api_key=[REDACTED]&x=1",
        "https://a.test/?next=https%3A%2F%2Fb.test%2F%3Faccess_token%3Dabc => https://a.test/?next=https%3A%2F%2Fb.test%2F%3Faccess_token%3D[REDACTED]",
        "https://hooks.slack.com/services/T0/B0/zzz ok => https://hooks.slack.com/services/[REDACTED] ok",
        "https://hooks.slack.com/triggers/T0/1/zzz => https://hooks.slack.com/triggers/[REDACTED]",
        "https://open.feishu.cn/open-apis/bot/v2/hook/abc-def => https://open.feishu.cn/open-apis/bot/v2/hook/[REDACTED]",
        "https://open.feishu.cn/open-apis/bot/hook/abc-def => https://open.feishu.cn/open-apis/bot/hook/[REDACTED]",
        "https://discord.com/api/webhooks/1/abc => https://discord.com/api/webhooks/[REDACTED]",
        "https://discord.com/api/v10/webhooks/1/abc => https://discord.com/api/v10/webhooks/[REDACTED]",
        "https://a.webhook.office.com/webhookb2/a@b/IncomingWebhook/c => https://a.webhook.office.com/[REDACTED]",
        "https://outlook.office.com/webhook/a@b/c => https://outlook.office.com/webhook/[REDACTED]",
        "https://hooks.zapier.com/hooks/catch/1/abc => https://hooks.zapier.com/hooks/[REDACTED]",
        "https://api.day.app/AbCd/title => https://api.day.app/[REDACTED]",
        "https://sctapi.ftqq.com/SCT1.send https://9.push.ft07.com/send/k.send => https://sctapi.ftqq.com/[REDACTED] https://9.push.ft07.com/send/[REDACTED]",
        "https://ntfy.sh/topic => https://ntfy.sh/[REDACTED]",
        "https://api.telegram.org/bot123:ABC/sendMessage => https://api.telegram.org/bot[REDACTED]",
        "bot 123456789:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA ok => bot [REDACTED] ok",
        "code: 123456 and verification_code=654321, otp=111111 => code: [REDACTED] and verification_code=[REDACTED], otp=[REDACTED]",
        "Your verification code is 123456. => Your verification code is [REDACTED].",
        "login code: 1234, OTP 87654321, the code is 123456 => login code: [REDACTED], OTP [REDACTED], the code is [REDACTED]",
        "123456 is your example.test verification code => [REDACTED] is your example.test verification code",
        "123456 是您的验证码 => [REDACTED] 是您的验证码",
        "123456为你的登录验证码 => [REDACTED]为你的登录验证码",
        "验证码是 123456 => 验证码是 [REDACTED]",
        "验证码 1234，动态码为：998877 => 验证码 [REDACTED]，动态码为：[REDACTED]",
        "密码：hunter => 密码：[REDACTED]",
        // The signs, quotes and brackets of a Chinese keyboard.
        "登录失败，密码：“Hunter2-xyz” => 登录失败，密码：“[REDACTED]”",
        "{\"密码\":\"Hunter2-xyz\",\"用户\":\"bob\"} => {\"密码\":\"[REDACTED]\",\"用户\":\"bob\"}",
        "验证码：【123456】，验证码（1234） => 验证码：【[REDACTED]】，验证码（[REDACTED]）",
        "password：Hunter2 token：abc apiKey＝k1 => password：[REDACTED] token：[REDACTED] apiKey＝[REDACTED]",
        "凭证：abcd1234 授权码: abcd1234 私钥是abcd1234 => 凭证：[REDACTED] 授权码: [REDACTED] 私钥是[REDACTED]",
        // Names in words, and with nothing but a space before the value.
        "API Key: abc, Access key = def, session id: 5 => API Key: [REDACTED], Access key = [REDACTED], session id: [REDACTED]",
        "login of bob with password Hunter2-xyz failed => login of bob with password [REDACTED] failed",
        "the password is hunter2x, passcode 123456 => the password is [REDACTED], passcode [REDACTED]",
        "token abcdefgh12345678xyz was refused, secret abcdefgh12345678xyz too => token [REDACTED] was refused, secret [REDACTED] too",
        "<Password>hunter2</Password><Name>bob</Name> => <Password>[REDACTED]</Password><Name>bob</Name>",
        "cookies: {session=abc, csrf=def}, n=1 => cookies: [REDACTED], n=1",
        "{\"device_code\":\"abc\",\"authorizationCode\":\"def\"} code_verifier=ghi => {\"device_code\":[REDACTED],\"authorizationCode\":[REDACTED]} code_verifier=[REDACTED]",
        // The account of a proxy, in the ways people write it.
        "bob:Hunter2@proxy.test:8080 failed => [REDACTED]@proxy.test:8080 failed",
        "proxy 192.0.2.1:8080:bob:Hunter2, proxy.test:1080:bob:x => proxy 192.0.2.1:8080:[REDACTED], proxy.test:1080:[REDACTED]",
        "口令 a1b2c3 => 口令 [REDACTED]",
        "令牌 abcdefgh12345678xyz => 令牌 [REDACTED]",
        "adm-0123456789abcdef and sk-proj-0123456789 => [REDACTED] and [REDACTED]",
        "ghp_0123456789abcdef xoxb-1234567890-abc AIzaSyA0123456789 => [REDACTED] [REDACTED] [REDACTED]",
        "SG.abcdefghijklmnopqrstuv.abcdefghijklmnopqrstuvwxyz => [REDACTED]",
        "AKIAIOSFODNN7EXAMPLE => [REDACTED]",
        "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl => [REDACTED]",
    })
    void hidesCredentials(String text, String expected) {
        assertThat(PluginLogText.clean(text)).isEqualTo(expected);
        assertThat(PluginLogText.clean(PluginLogText.clean(text))).as("doing it twice changes nothing").isEqualTo(expected);
    }

    /** What a log is read for: it must still be there. */
    @ParameterizedTest
    @ValueSource(strings = {
        "status code: 200", "code=500 after 3 tries", "code: 12345", "code=1234567", "error code PLUGIN_BUSY", "error_code=100001",
        "cookies accepted: 3", "monkey=1", "key=value", "keyboard: us", "session started",
        "GET /admin/accounts/42?page=2&size=50", "token count is 1234", "tokens=1234", "max_tokens: 4096", "input_tokens=12",
        "the password was wrong", "secretary=alice", "passwordless login", "sk-short", "compass: north",
        "https://example.test/path?x=1#part", "mailto:someone@example.test", "2026-12-23T10:00:00Z",
        "at tech.starryapi.plugin.PluginRuntime.start(PluginRuntime.java:120)", "验证码已发送", "密码错误", "令牌 expired",
        "bearer of news", "bearer authentication required", "basic authentication-method",
        // How it is with a credential, and not the credential.
        "cookie: none", "credential=missing", "token: expired", "{password=null, user=bob}", "{\"token\":null}", "secret: unset",
        "authorization: missing", "令牌是 invalid", "密码为空",
        // Other codes, and other things that are said of a token.
        "error code: 500123", "status code: 200123", "the code is 2000", "GET /x?state=running&key=model_prefix&code=404",
        "令牌 2024 年过期", "密码 2024 年", "已刷新令牌 acc-12345678", "bypass=true",
        // They begin like a credential, and are the name of a plugin, a model or a file.
        "npm_config_registry", "hf_transformers_cache", "xai-grok-4-relay", "xai-oauth-v2", "sk-relay-v2-plus", "adm-tools-2026", "pplx-search-v2",
        "plugin:xai-grok-4-relay", "file=sk-plugin-1.0.0.jar", "model xai-grok-4-fast-reasoning-20260115",
        // The next field, or the rest of the sentence, and not a value.
        "rejected=password attempt=3", "changed=token,secret version=1.2.3", "password changed at 2026-12-23", "token for account 42 refreshed",
        "the secret of grok-4-fast-reasoning", "API key rotated", "session id missing", "密码 是 空的", "凭证已保存",
        // An address, a time or a line of a file with numbers after it.
        "192.0.2.1:8080: connection refused", "proxy.test:8080:1080", "2026.12.23:10:00:00", "PluginRuntime.java:120: error: x", "someone@example.test:25"
    })
    void leavesOrdinaryTextAlone(String text) {
        assertThat(PluginLogText.clean(text)).isEqualTo(text);
    }

    /** Each rule runs only on a text that has one of its hints in it, so each thing it knows has to have one. */
    @Test void knowsEveryNameAndEveryBeginning() {
        for (String name : List.of("password", "passwd", "pwd", "passphrase", "passcode", "pass", "secret", "token", "credential", "credentials", "cookie",
            "apiKey", "access_key", "private-key", "secretKey", "encryptionKey", "signing_key", "signKey", "masterKey", "authKey", "app_key", "aesKey",
            "hmac_key", "clientKey", "licenseKey", "webhook_key", "sessionKey", "session_id", "sessionid")) {
            for (String full : List.of(name, "my_" + name, name.toUpperCase(Locale.ROOT))) {
                assertThat(PluginLogText.clean("a " + full + "=xyz b")).isEqualTo("a " + full + "=[REDACTED] b");
                assertThat(PluginLogText.clean("/p?" + full + "=xyz&b=1")).isEqualTo("/p?" + full + "=[REDACTED]&b=1");
                assertThat(PluginLogText.field(full, "xyz")).as(full).isEqualTo("[REDACTED]");
            }
        }
        for (String start : List.of("adm-", "sk-", "sk_live_", "sk_test_", "rk_live_", "rk_test_", "whsec_", "pk-lf-", "glpat-", "npm_", "hf_", "ghp_", "gho_",
            "ghu_", "ghs_", "ghr_", "github_pat_", "xoxa-", "xoxb-", "xoxp-", "xapp-", "xai-", "gsk_", "pplx-", "nvapi-", "r8_", "GOCSPX-", "dop_v1_", "shpat_",
            "AIza", "ya29.", "AKIA", "ASIA", "eyJ")) {
            assertThat(PluginLogText.clean("got " + start + "ABCDEFGH12345678 now")).as(start).isEqualTo("got [REDACTED] now");
        }
        for (String kind : List.of("code", "state", "sign", "signature", "sig", "key", "ticket", "auth", "nonce")) {
            assertThat(PluginLogText.clean("/p?a=1&" + kind + "=abc12345")).isEqualTo("/p?a=1&" + kind + "=[REDACTED]");
        }
    }

    @Test void hidesAPrivateKeyAlsoWithoutItsEnd() {
        String key = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow\nIBAAKC\n-----END RSA PRIVATE KEY-----";
        assertThat(PluginLogText.clean("a " + key + " b")).isEqualTo("a [REDACTED] b");
        assertThat(PluginLogText.clean("a -----BEGIN PRIVATE KEY-----\nMIIEow\nIBAAKC")).isEqualTo("a [REDACTED]");
    }

    /** Cut first and hidden after, the beginning of a credential at the cut would be left as an ordinary word. */
    @Test void aCredentialAtTheCutIsHiddenWhole() {
        String text = PluginLogText.clean("x".repeat(1990) + " token=abcdefghijklmnopqrstuvwxyz");
        assertThat(text).hasSize(2000).endsWith(" token=[RE").doesNotContain("abc");
    }

    @Test void controlCharactersBecomeSpacesSoAnEntryIsOneLine() {
        assertThat(PluginLogText.clean("a\r\nb\tc\0d\33[31me" + (char) 0x2028 + "f" + (char) 0x2029 + "g" + (char) 0x85 + "h" + (char) 0x202E + "i"))
            .isEqualTo("a  b c d [31me f g h i");
        assertThat(PluginLogText.clean(null)).isEmpty();
    }

    @Test void aFieldNamedAfterACredentialIsHiddenAltogether() {
        for (String name : new String[] {"password", "accessToken", "access_token", "Authorization", "api-key", "db.password", "set-cookie"}) {
            assertThat(PluginLogText.field(name, "any words at all")).as(name).isEqualTo("[REDACTED]");
        }
        assertThat(PluginLogText.field("tokens", "12")).isEqualTo("12");
        assertThat(PluginLogText.field("author", "a name")).isEqualTo("a name");
        assertThat(PluginLogText.field("password", "")).isEmpty();
        assertThat(PluginLogText.field("verification_code", "123456")).isEqualTo("[REDACTED]");
        assertThat(PluginLogText.field("code", "PLUGIN_BUSY")).isEqualTo("PLUGIN_BUSY");
        assertThat(PluginLogText.field("token", "expired")).as("how it is with the token").isEqualTo("expired");
        assertThat(PluginLogText.field("token", "expired-abc")).isEqualTo("[REDACTED]");
    }

    @Test void theNameOfAFieldCanBeACredentialToo() {
        assertThat(PluginLogText.fieldName("sk-ABCDEFGH12345678")).isEqualTo("redacted");
        assertThat(PluginLogText.fieldName("Bearer abcdefgh1234")).isEqualTo("Bearer_redacted");
        assertThat(PluginLogText.fieldName(" the name ")).isEqualTo("the_name");
        assertThat(PluginLogText.fieldName("x".repeat(60))).hasSize(40);
    }

    /** The text can come from outside: nothing in it may take the rules a long time, nor their stack. */
    @Test @Timeout(60) void noTextTakesLongOrRunsOutOfStack() throws Exception {
        String[] starts = {"", "password", "token=", "token=\"", "token=\\\"", "token=[", "token={", "--token ", "authorization", "authorization: bearer",
            "authorization: digest ", "authorization: a", "cookie: a", "密码", "验证码", "code", "code:", "code is ", "123456 is your ", "bearer", "basic ", "http://",
            "?", "?code=", "https://ntfy.sh/", "-----BEGIN ", "-----BEGIN PRIVATE KEY-----", "eyJaaaaaaaa", "sk-", "SG.", "123456789:",
            "password ", "password is ", "token：", "密码：“", "<token>", "proxy.test:8080:", "cookies: {"};
        String[] pieces = {"a", " ", "-", "_", ".", "/", ":", "=", "\\", "\"", "'", ";", "a-", "a_", "a=", "a;", "; a", "a.", "a:", "\\\"", "token", "token=", "token ", "密码", "密码 ",
            "eyJ", "://", "http://a:", "?code", "&a=", "&token=", "bearer ", "authorization: ", "cookie: ", "-----BEGIN PRIVATE KEY-----", "A ", "1", "1 ", "code ", "123456 is your ",
            "--token ", "token=\"", "token='", "token=[", "token=,", "%3D", "[", "{", ",", "sk-", "SG.", "hook/", "：", "“", "@", "a@", "a:a@", "a.b:80:", "a1-", "key", "key ", "<token>", "password "};
        var problem = new java.util.concurrent.atomic.AtomicReference<String>();
        // Less than a thread of the server has.
        var search = new Thread(null, () -> {
            for (String start : starts) {
                for (String piece : pieces) {
                    String text = start + piece.repeat(20_000 / piece.length());
                    long begin = System.nanoTime();
                    try {
                        PluginLogText.clean(text);
                    } catch (StackOverflowError deep) {
                        problem.compareAndSet(null, "out of stack: " + start + " + " + piece);
                    }
                    if (Duration.ofNanos(System.nanoTime() - begin).toMillis() > 500) problem.compareAndSet(null, "slow: " + start + " + " + piece);
                }
            }
        }, "small stack", 256 * 1024);
        search.start();
        search.join();
        assertThat(problem.get()).isNull();
    }
}
