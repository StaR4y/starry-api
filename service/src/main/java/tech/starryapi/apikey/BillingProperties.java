package tech.starryapi.apikey;

import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "starry.billing")
public class BillingProperties {

    public enum AutoResolveAction {
        WAIVE,
        SETTLE_RESERVED
    }

    static final BigDecimal DEFAULT_MAX_RESERVED_CREDITS = new BigDecimal("2.000000");
    static final int DEFAULT_MAX_DAILY_COUNT_PER_USER = 20;
    static final BigDecimal DEFAULT_MAX_DAILY_CREDITS_PER_USER = new BigDecimal("10.000000");

    private long recoveryDelayMs = 60_000L;
    private boolean autoResolveEnabled = true;
    private Duration autoResolveAfter = Duration.ofMinutes(15);
    private AutoResolveAction autoResolveAction = AutoResolveAction.WAIVE;
    private BigDecimal autoResolveMaxReservedCredits = DEFAULT_MAX_RESERVED_CREDITS;
    private int autoResolveMaxDailyCountPerUser = DEFAULT_MAX_DAILY_COUNT_PER_USER;
    private BigDecimal autoResolveMaxDailyCreditsPerUser = DEFAULT_MAX_DAILY_CREDITS_PER_USER;

    public long getRecoveryDelayMs() {
        return recoveryDelayMs;
    }

    public void setRecoveryDelayMs(long recoveryDelayMs) {
        this.recoveryDelayMs = recoveryDelayMs;
    }

    public boolean isAutoResolveEnabled() {
        return autoResolveEnabled;
    }

    public void setAutoResolveEnabled(boolean autoResolveEnabled) {
        this.autoResolveEnabled = autoResolveEnabled;
    }

    public Duration getAutoResolveAfter() {
        return autoResolveAfter == null ? Duration.ofMinutes(15) : autoResolveAfter;
    }

    public void setAutoResolveAfter(Duration autoResolveAfter) {
        this.autoResolveAfter = autoResolveAfter;
    }

    public AutoResolveAction getAutoResolveAction() {
        return autoResolveAction == null ? AutoResolveAction.WAIVE : autoResolveAction;
    }

    public void setAutoResolveAction(AutoResolveAction autoResolveAction) {
        this.autoResolveAction = autoResolveAction;
    }

    public BigDecimal getAutoResolveMaxReservedCredits() {
        return autoResolveMaxReservedCredits == null ? DEFAULT_MAX_RESERVED_CREDITS : autoResolveMaxReservedCredits;
    }

    public void setAutoResolveMaxReservedCredits(BigDecimal autoResolveMaxReservedCredits) {
        this.autoResolveMaxReservedCredits = autoResolveMaxReservedCredits;
    }

    public int getAutoResolveMaxDailyCountPerUser() {
        return autoResolveMaxDailyCountPerUser;
    }

    public void setAutoResolveMaxDailyCountPerUser(int autoResolveMaxDailyCountPerUser) {
        this.autoResolveMaxDailyCountPerUser = autoResolveMaxDailyCountPerUser;
    }

    public BigDecimal getAutoResolveMaxDailyCreditsPerUser() {
        return autoResolveMaxDailyCreditsPerUser == null
            ? DEFAULT_MAX_DAILY_CREDITS_PER_USER
            : autoResolveMaxDailyCreditsPerUser;
    }

    public void setAutoResolveMaxDailyCreditsPerUser(BigDecimal autoResolveMaxDailyCreditsPerUser) {
        this.autoResolveMaxDailyCreditsPerUser = autoResolveMaxDailyCreditsPerUser;
    }
}
