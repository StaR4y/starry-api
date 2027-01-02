package tech.starryapi.apikey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import tech.starryapi.admin.SystemMaintenanceTaskGate;

class BillingMaintenanceServiceTest {

    @Test
    void skipsAutoResolveWhenDisabled() {
        DatabaseClient db = mock(DatabaseClient.class);
        BillingProperties props = new BillingProperties();
        props.setAutoResolveEnabled(false);

        BillingMaintenanceService service = new BillingMaintenanceService(
            db,
            SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction(),
            props
        );

        assertThat(service.autoResolveReviewsOnce().block()).isEqualTo(0);
        verifyNoInteractions(db);
    }

    @Test
    void skipsAutoResolveWhenThresholdsAreInvalidOrZeroWaiveBudget() {
        DatabaseClient db = mock(DatabaseClient.class);
        SystemMaintenanceTaskGate gate = SystemMaintenanceTaskGate.alwaysOperationalForDirectConstruction();

        BillingProperties negativeAge = new BillingProperties();
        negativeAge.setAutoResolveAfter(Duration.ofSeconds(-1));
        assertThat(new BillingMaintenanceService(db, gate, negativeAge).autoResolveReviewsOnce().block()).isEqualTo(0);

        BillingProperties hugeAge = new BillingProperties();
        hugeAge.setAutoResolveAfter(Duration.ofDays(366));
        assertThat(new BillingMaintenanceService(db, gate, hugeAge).autoResolveReviewsOnce().block()).isEqualTo(0);

        BillingProperties negativeCap = new BillingProperties();
        negativeCap.setAutoResolveMaxReservedCredits(new BigDecimal("-0.01"));
        assertThat(new BillingMaintenanceService(db, gate, negativeCap).autoResolveReviewsOnce().block()).isEqualTo(0);

        BillingProperties zeroWaiveBudget = new BillingProperties();
        zeroWaiveBudget.setAutoResolveMaxDailyCountPerUser(0);
        assertThat(new BillingMaintenanceService(db, gate, zeroWaiveBudget).autoResolveReviewsOnce().block()).isEqualTo(0);

        BillingProperties negativeDailyCredits = new BillingProperties();
        negativeDailyCredits.setAutoResolveMaxDailyCreditsPerUser(new BigDecimal("-1"));
        assertThat(new BillingMaintenanceService(db, gate, negativeDailyCredits).autoResolveReviewsOnce().block()).isEqualTo(0);

        verifyNoInteractions(db);
    }

    @Test
    void propertiesExposeSafeDefaults() {
        BillingProperties props = new BillingProperties();
        assertThat(props.isAutoResolveEnabled()).isTrue();
        assertThat(props.getAutoResolveAfter()).isEqualTo(Duration.ofMinutes(15));
        assertThat(props.getAutoResolveAction()).isEqualTo(BillingProperties.AutoResolveAction.WAIVE);
        assertThat(props.getAutoResolveMaxReservedCredits()).isEqualByComparingTo("2.000000");
        assertThat(props.getAutoResolveMaxDailyCountPerUser()).isEqualTo(20);
        assertThat(props.getAutoResolveMaxDailyCreditsPerUser()).isEqualByComparingTo("10.000000");
    }
}
