package tech.starryapi.plugin;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What free text goes through before it is kept: credentials are hidden and control characters become spaces, so an entry is one
 * line and can not pretend to be two. Hiding works by recognising the shapes of credentials. It is a safety net for a slip, not a
 * promise: a secret that looks like an ordinary word passes.
 */
final class PluginLogText {
    static final String HIDDEN = "[REDACTED]";
    static final int MAX_LENGTH = 2000;
    /** More than is kept, so that a credential at the cut is still recognised whole, and little enough to search. */
    private static final int MAX_SEARCHED = 8000;

    private static final String PASSWORD = endingWith("password", "passwd", "pwd", "passphrase", "passcode");
    /**
     * How the name of a credential ends: {@code db_password}, {@code accessToken}, {@code X-Api-Key}, {@code API key}, {@code smtp_pass}.
     * {@code tokens} is a count, and {@code bypass} no password.
     */
    private static final String SECRET_ENDING = "(?:" + PASSWORD + "|" + endingWith("secret", "token", "credential", "credentials", "cookie",
        "(?:api|access|private|secret|encryption|encrypt|signing|sign|master|auth|app|aes|hmac|client|license|webhook|session)[ _-]?key",
        "session[ _-]?id", "(?:device|authorization)[_-]?code", "code[_-]?verifier", "(?<!by|com|sur|tres)pass") + ")";
    private static final String CHINESE = "验证码|校验码|动态码|密码|口令|令牌|密钥|秘钥|私钥|凭证|凭据|授权码|兑换码|激活码|邀请码";
    /**
     * Between a name and its value, also inside JSON that was written into a string ({@code \"name\": \"value\"}) and in an address
     * that is the parameter of another one.
     */
    private static final String IS = "\\\\*[\"']?\\s*+(?:[:=：＝]|%3D)\\s*+";
    /** What a value can stand in. */
    private static final String OPENED = "[\\\\\"'“‘「『【\\[(（]*+";
    /** Between a name and its value when there is no sign: a space, or a word. What comes then is not the name of the next field. */
    private static final String SAYS = "(?:\\s++(?:(?:is|was)\\s++|[是为]\\s*+)?+|[是为]\\s*+)" + OPENED + "(?![a-z][a-z0-9_.-]{0,60}+=[^=\\s])";
    /** What stands where a credential could and says how it is with it: that one is missing is what a log is read for. */
    private static final String STATE = "(?:none|null|nil|undefined|missing|empty|absent|unset|set|present|required|optional|invalid|valid|expired"
        + "|revoked|refreshed|unknown|true|false|yes|no|ok|n/a)(?![^\\s,;.)\\]}\"'])";
    /** Already hidden, or nothing to hide. */
    private static final String NOT_YET = "(?!\\[?REDACTED|" + STATE + ")";
    /** Too long, or too mixed, for a word. */
    private static final String RANDOM = "(?:(?=[^\\s,;&#\"'\\d]*+\\d)[^\\s,;&#\"']{8,}|[^\\s,;&#\"']{20,})";
    /**
     * Words and small numbers with a sign between them ({@code grok-4-fast}, {@code relay-v2}, {@code tools_2026}) are a name: of a model,
     * a plugin or a file. A credential is not made of these.
     */
    private static final String PART = "(?:[a-z]{1,16}\\d{0,2}|(?:19|20)\\d{6}|\\d{1,4}[a-z]{0,2}|[a-z]\\d{1,3}[a-z])";
    private static final String NOT_A_NAME = "(?!(?:" + PART + "[._-]){0,12}" + PART + "(?!\\.?[A-Za-z0-9_-]))";

    /** What a text has in it, in small letters, when it has the name of a credential in it. */
    private static final String NAMES = "pass pwd secret token credential cookie key session device verifier authorization";

    /** @param hints a text without any of these, in small letters, has nothing for this rule; most texts are done with that */
    private record Rule(String[] hints, Pattern pattern, String replacement) {}

    /**
     * The text can come from outside and is searched on request threads. So no rule may take long on a text made to be slow, nor
     * recurse with its length: what repeats is a single class of characters, or gives nothing back ({@code ++}, {@code *+}), and what
     * looks ahead from many places in a word looks a limited way.
     */
    private static final List<Rule> RULES = List.of(
        // A private key, also one whose end was cut off.
        hide("private key-----", "-----BEGIN [A-Z0-9 ]{0,40}PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]{0,40}PRIVATE KEY-----|$)"),
        // Authorization: Digest username="…", response="…": a scheme with parameters, hidden with all of them.
        hideAfter("authorization", "(?i)\\b((?:proxy-)?authorization" + IS + "[\\\\\"'\\[]*+"
            + "(?:digest|oauth|signature|hawk|aws4-[a-z0-9-]{1,20})\\s++)(?!\\[?REDACTED)[^\\]}]++"),
        // Authorization: Bearer xxx, also as a map of headers prints it ([Bearer xxx]), with the scheme kept.
        hideAfter("authorization", "(?i)\\b((?:proxy-)?authorization" + IS + "[\\\\\"'\\[]*+"
            + "(?:(?:bearer|basic|token|negotiate|ntlm|api[_-]?key|key|jwt|dpop|mac|hmac)\\s++"
            + "|[a-z][a-z0-9_-]{1,30}\\s++(?=" + RANDOM + "|\\[REDACTED))?+)" + NOT_YET + "[^\\s,;\"'}\\]]+"),
        hideAfter("bearer", "(?i)\\b(bearer(?:\\s++|\\s*+[:：]\\s*+))(?!\\[REDACTED)"
            + "(?:(?=[a-z._~+/=-]*+\\d)[a-z0-9._~+/=-]{8,}|[a-z0-9._~+/=-]{20,})"),
        hideAfter("basic", "(?i)\\b(basic\\s++)(?=[a-z+/]*+[0-9=])[a-z0-9+/]{12,}={0,2}"),
        // Every pair of a cookie header.
        hideAfter("cookie", "(?i)(?<![a-z0-9])((?:set-)?cookie" + IS + "\\\\*[\"']?)"
            + "[^\\s;,\"'=&\\[\\]]++=[^\\s;,\"']*+(?:;\\s*+[^\\s;,\"']++)*+"),
        hideAfter("cookies", "(?i)(?<![a-z0-9])(cookies" + IS + ")(?!\\[REDACTED)(?:\\{[^}]*+\\}?|\\[[^\\]]*+\\]?)"),
        // user:password@ in an address, also in one of a proxy without its scheme, and the other way to write that one: host:port:user:password.
        hideAfter("://", "(?i)([a-z][a-z0-9+.-]{0,15}://)[^\\s/@\"']+(?=@)"),
        hide("@", "(?i)(?<![^\\s\"'=,;\\[({])[^\\s:@/\"'=,;\\[({]{1,64}:[^\\s:@/\"'=,;]{1,128}(?=@[a-z0-9.-]{1,253}:\\d{2,5}(?!\\d))"),
        hideAfter(":", "(?i)(?<![\\w.:-])((?:\\d{1,3}(?:\\.\\d{1,3}){3}|[a-z0-9-]{1,63}(?:\\.[a-z0-9-]{1,63}){1,5}):\\d{2,5}:)(?!\\[REDACTED|[\\d:.]++(?![^\\s,;)\\]}\"']))"
            + "[^\\s:,;\"'/]{1,64}:[^\\s:,;\"'/]++(?![:/])"),
        // The parameters of an address that carry credentials, and those that can: a state can also be "running".
        hideAfter(NAMES, "(?i)([?&][a-z0-9_-]{2,}+" + SECRET_ENDING + "=)" + NOT_YET + "[^\\s&#\"']+"),
        hideAfter("code= state= sign= signature= sig= key= ticket= auth= nonce=",
            "(?i)([?&](?:code|state|sign|signature|sig|key|ticket|auth|nonce)=)(?!\\[REDACTED)" + RANDOM),
        // Webhook addresses are credentials: whoever has one can post.
        hideAfter("hook api.telegram.org api.day.app ftqq.com push.ft07.com ntfy.sh", "(?i)(hooks\\.slack(?:-gov)?\\.com/[a-z]{1,20}/"
            + "|/bot/(?:v\\d/)?hook/|/api/(?:v\\d{1,2}/)?webhooks/|api\\.telegram\\.org/(?:file/)?bot|\\.webhook\\.office\\.com/"
            + "|outlook\\.office(?:365)?\\.com/webhook/|hooks\\.zapier\\.com/hooks/|api\\.day\\.app/|(?:sctapi|sc)\\.ftqq\\.com/"
            + "|\\.push\\.ft07\\.com/send/|ntfy\\.sh/)[^\\s\"']+"),
        // name=value and "name": "value", for the names of credentials. The value ends where it was begun: at the same quote (with as
        // many backslashes), at the bracket, or at a space. What is not closed hides the rest.
        hideAfter(NAMES, "(?i)(?<![a-z0-9_-])([a-z0-9_-]{2,}+" + SECRET_ENDING + IS + ")(?!\\[REDACTED)"
            + "(?:(\\\\*+)\"(?:.*?(?<!\\\\)\\2\"|.*+)|(\\\\*+)'(?:.*?(?<!\\\\)\\3'|.*+)|\\[[^\\]]*+\\]?|\\{[^}]*+\\}?"
            + "|" + NOT_YET + "[^\\s\"']*[^\\s\"',;)\\]}])"),
        // <Name>value</Name>
        hideAfter(NAMES, "(?i)(<[a-z0-9_:-]{2,}+" + SECRET_ENDING + ">)(?!\\[REDACTED)[^<]++"),
        // --password value
        hideAfter(NAMES, "(?i)(?<![a-z0-9_-])(--?[a-z][a-z0-9_-]*+" + SECRET_ENDING + "\\s++)(?!-)" + NOT_YET
            + "(?:\"[^\"]*+\"?|'[^']*+'?|[^\\s\"']++)"),
        // A one-time code. Six digits after "code" are one, unless it is said to be the code of something else.
        hideAfter("code otp", "(?i)(?<![a-z0-9_-])((?:(?:verification|verify|authentication|auth|login|sms|email|security|one-time|2fa|mfa)"
            + "[_ -]?code|otp)(?:" + IS + "\\\\*[\"']?|\\s++(?:is|was)\\s*+:?\\s*+|\\s++))\\d{4,8}(?!\\d)"),
        hideAfter("code", "(?i)(?<![a-z0-9_-])(?<!\\b(?:error|err|status|exit|result|response|return|reason|http|fault|zip|postal|area"
            + "|country|region|product|item) )(code(?:" + IS + "\\\\*[\"']?|\\s++is\\s*+:?\\s*+))\\d{6}(?!\\d)"),
        hide("code 码", "(?i)(?<!\\d)\\d{4,8}(?=\\s++is\\s++your\\s.{0,60}?\\bcode\\b"
            + "|\\s*+[是为（(【\\[][^\\s,，。）)】\\]]{0,8}(?:验证码|校验码|动态码))"),
        hideAfter("码", "((?:验证码|校验码|动态码|动态密码|一次性密码)[”’\"']?\\s*+(?:[是为]\\s*+[:：=＝]?+|[:：=＝])?+\\s*+" + OPENED + ")\\d{4,8}(?!\\d)"),
        hideAfter("码 口令 令牌 钥 凭", "((?:" + CHINESE + ")\\\\*[\"'”’」』】]?\\s*+(?:[是为]\\s*+[:：=＝]?+|[:：=＝])\\s*+" + OPENED + ")" + NOT_YET
            + "[A-Za-z0-9._~+/=!@#$%^&*-]{4,}"),
        // With no sign between the two, a word is the rest of a sentence, and something mixed with digits is the credential: a
        // password can be short, a token is long.
        hideAfter("密码 口令", "((?:密码|口令)\\s*+" + OPENED + ")"
            + "(?:(?=[A-Za-z]*+\\d)(?=\\d*+[A-Za-z])[A-Za-z0-9._~+/=!@#$%^&*-]{4,}|\\d{6,})"),
        hideAfter("令牌 钥 凭 授权码", "((?:令牌|密钥|秘钥|私钥|凭证|凭据|授权码)\\s*+" + OPENED + ")" + NOT_A_NAME
            + "(?=[A-Za-z._~+/=-]*+\\d)[A-Za-z0-9._~+/=-]{16,}"),
        hideAfter("pass pwd", "(?i)(?<![a-z0-9_-])([a-z0-9_-]{3,}+" + PASSWORD + SAYS + ")(?!\\d{4}-\\d\\d-\\d\\d)"
            + "(?:(?=[a-z._~+/=!@#$%^&*-]*+\\d)(?=[0-9._~+/=!@#$%^&*-]*+[a-z])[a-z0-9._~+/=!@#$%^&*-]{6,}|\\d{6,})"),
        hideAfter(NAMES, "(?i)(?<![a-z0-9_-])([a-z0-9_-]{2,}+" + SECRET_ENDING + SAYS + ")" + NOT_A_NAME
            + "(?=[a-z._~+/=-]*+\\d)[a-z0-9._~+/=-]{16,}"),
        // Credentials that are known by how they begin.
        hide("adm- sk- sk_ rk_ whsec_ pk-lf- glpat- npm_ hf_ ghp_ gho_ ghu_ ghs_ ghr_ github_pat_ xox xapp- xai- gsk_ pplx- nvapi- r8_"
            + " gocspx- dop_v1_ shpat_ aiza ya29. sess- tvly- 1//0", "\\b(?:adm-|sk-|sk_|rk_live_|rk_test_|whsec_|pk-lf-|glpat-"
            + "|npm_|hf_|gh[pousr]_|github_pat_|xox[abeoprs]-|xapp-|xai-|gsk_|pplx-|nvapi-|r8_|GOCSPX-|dop_v1_|shpat_|AIza|ya29\\.|sess-|tvly-"
            + "|1//0)" + NOT_A_NAME + "(?:(?=[A-Za-z_.-]{0,80}+\\d)[A-Za-z0-9_.-]{8,}|[A-Za-z0-9]{20,})"),
        hide("sg.", "\\bSG\\.[A-Za-z0-9_-]{16,}\\.[A-Za-z0-9_-]{16,}"),
        hide(":", "(?<![\\d:])\\d{8,10}:[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])"),
        hide("akia asia", "\\bA(?:KIA|SIA)[A-Z0-9]{12,}"),
        hide("eyj", "\\beyJ[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]*+){0,4}")
    );

    private static final Pattern SECRET_FIELD = Pattern.compile("(?i)(?:[a-z0-9_.-]*authorization|[a-z0-9_.-]*+" + SECRET_ENDING
        + "|(?:[a-z0-9_.-]*[_.-])?(?:(?:verification|verify|auth|login|sms|email|security)[_-]?code|otp))");
    private static final Pattern STATE_ONLY = Pattern.compile("(?i)" + STATE);
    /** What ends a line or changes how one is shown, and half a character (text cut in the middle of an emoji), which JSON can not carry. */
    private static final Pattern UNPRINTABLE = Pattern.compile("[\\p{Cc}\\p{Cs}\\u2028\\u2029\\u202A-\\u202E\\u2066-\\u2069]");
    private static final Pattern NO_NAME = Pattern.compile("[^A-Za-z0-9_.-]+");
    private static final Pattern EVENT = Pattern.compile("[A-Z][A-Z0-9_]{1,63}");

    private PluginLogText() {}

    /**
     * That one of {@code words} has just been read. The last letter is looked at first, since most words are done with that, and
     * each has a look back of its own: a common one tries all of them at every length there is.
     */
    private static String endingWith(String... words) {
        return "(?<=[delnrsty])(?:(?<=" + String.join(")|(?<=", words) + "))";
    }

    /** Hides what {@code pattern} finds. */
    private static Rule hide(String hints, String pattern) {
        return new Rule(hints.split(" "), Pattern.compile(pattern), HIDDEN);
    }

    /** Hides what {@code pattern} finds, and keeps its first group, which says what it was. */
    private static Rule hideAfter(String hints, String pattern) {
        return new Rule(hints.split(" "), Pattern.compile(pattern), "$1" + HIDDEN);
    }

    /** One clean line of at most {@link #MAX_LENGTH} characters. */
    static String clean(String text) {
        return clean(text, MAX_LENGTH);
    }

    static String clean(String text, int length) {
        if (text == null || text.isEmpty()) return "";
        String value = text.length() > MAX_SEARCHED ? text.substring(0, MAX_SEARCHED) : text;
        value = UNPRINTABLE.matcher(value).replaceAll(" ");
        String small = value.toLowerCase(Locale.ROOT);
        for (Rule rule : RULES) {
            for (String hint : rule.hints()) {
                if (!small.contains(hint)) continue;
                value = rule.pattern().matcher(value).replaceAll(rule.replacement());
                break;
            }
        }
        if (value.length() <= length) return value;
        int end = Character.isHighSurrogate(value.charAt(length - 1)) ? length - 1 : length;
        return value.substring(0, end);
    }

    /** The value of a field: hidden altogether when the field is named after a credential, unless it only says how it is with it. */
    static String field(String name, String value) {
        boolean secret = value != null && !value.isEmpty() && SECRET_FIELD.matcher(name).matches() && !STATE_ONLY.matcher(value).matches();
        return secret ? HIDDEN : clean(value, 300);
    }

    /** The name of a field, of at most 40 letters, digits and {@code _ . -}. It can be a credential, too: a map of tokens has them as its keys. */
    static String fieldName(String name) {
        String clean = NO_NAME.matcher(clean(name, 200).replace(HIDDEN, "redacted").strip()).replaceAll("_");
        return clean.length() > 40 ? clean.substring(0, 40) : clean;
    }

    static boolean isEvent(String word) {
        return EVENT.matcher(word).matches();
    }

    /** An event code whatever was given: capital letters, digits and underscores, or {@code fallback} when nothing is left. */
    static String event(String value, String fallback) {
        if (value == null) return fallback;
        String code = value.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (code.isEmpty()) return fallback;
        if (!Character.isLetter(code.charAt(0))) code = "E_" + code;
        return code.length() > 64 ? code.substring(0, 64) : code;
    }
}
