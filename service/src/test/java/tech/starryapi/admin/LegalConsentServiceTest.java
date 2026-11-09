package tech.starryapi.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;
import tech.starryapi.common.ApiException;

class LegalConsentServiceTest {
    private AdminUserService users;
    private SystemSettingRepository settings;
    private LegalConsentService consent;
    private final LegalAgreements agreements = new LegalAgreements();
    private final AdminPrincipal principal = new AdminPrincipal("root-1", "admin", "ADMIN", null, false);

    @BeforeEach
    void setUp() {
        users = mock(AdminUserService.class);
        settings = mock(SystemSettingRepository.class);
        consent = new LegalConsentService(users, settings, agreements);
        when(settings.getOrCreateSetting(anyString(), anyString()))
            .thenAnswer(invocation -> Mono.just(invocation.<String>getArgument(1)));
    }

    @Test
    void rootOfANewDeploymentIsAskedUntilAConsentIsStoredAndNobodyElseIsAsked() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true)));
        when(settings.findById(LegalConsentService.REQUIRED)).thenReturn(Mono.just(new SystemSettingEntity()));
        when(settings.findById(LegalConsentService.ACCEPTED_AT)).thenReturn(Mono.empty());
        assertThat(consent.permissions(principal).block()).isEqualTo(new AdminDtos.AdminPermissions(true, true));

        when(settings.findById(LegalConsentService.ACCEPTED_AT)).thenReturn(Mono.just(new SystemSettingEntity()));
        assertThat(consent.permissions(principal).block()).isEqualTo(new AdminDtos.AdminPermissions(true, false));

        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(false)));
        when(settings.findById(LegalConsentService.ACCEPTED_AT)).thenReturn(Mono.empty());
        assertThat(consent.permissions(principal).block()).isEqualTo(new AdminDtos.AdminPermissions(false, false));
    }

    @Test
    void aDeploymentWhoseRootExistedBeforeIsNeverAsked() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true)));
        when(settings.findById(LegalConsentService.REQUIRED)).thenReturn(Mono.empty());
        when(settings.findById(LegalConsentService.ACCEPTED_AT)).thenReturn(Mono.empty());
        assertThat(consent.permissions(principal).block()).isEqualTo(new AdminDtos.AdminPermissions(true, false));
    }

    @Test
    void rootsConsentIsStoredOnceWithWhenWhoAndWhichText() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true)));
        Instant before = Instant.now();
        var english = agreements.get(LegalAgreements.Kind.DEPLOYMENT, "en-US");

        assertThat(consent.accept(principal, shown(english)).block()).isEqualTo(new AdminDtos.AdminPermissions(true, false));

        // getOrCreateSetting keeps a value already stored, so the first consent is the one that stays.
        ArgumentCaptor<String> when = ArgumentCaptor.forClass(String.class);
        verify(settings).getOrCreateSetting(eq(LegalConsentService.ACCEPTED_AT), when.capture());
        assertThat(Instant.parse(when.getValue())).isBetween(before, Instant.now());
        verify(settings).getOrCreateSetting(LegalConsentService.ACCEPTED_BY, "root-1");
        verify(settings).getOrCreateSetting(LegalConsentService.ACCEPTED_AGREEMENT,
            "deployment " + english.version() + " en-US sha256:" + english.sha256());
    }

    @Test
    void aConsentToAnotherTextThanTheOneThisVersionShipsIsRefusedAndNothingIsStored() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true)));
        var chinese = agreements.get(LegalAgreements.Kind.DEPLOYMENT, "zh-CN");
        var plugin = agreements.get(LegalAgreements.Kind.PLUGIN, "zh-CN");

        for (var wrong : java.util.List.of(
            new AdminDtos.LegalConsentRequest("0.9", "zh-CN", chinese.sha256()),
            new AdminDtos.LegalConsentRequest(chinese.version(), "zh-CN", "0".repeat(64)),
            new AdminDtos.LegalConsentRequest(chinese.version(), "en-US", chinese.sha256()),
            // The plugin agreement is not the deployment agreement.
            new AdminDtos.LegalConsentRequest(plugin.version(), "zh-CN", plugin.sha256()))) {
            assertThatThrownBy(() -> consent.accept(principal, wrong).block())
                .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.getCode()).isEqualTo("LEGAL_AGREEMENT_CHANGED"));
        }
        assertThatThrownBy(() -> consent.accept(principal, null).block()).isInstanceOf(ApiException.class);
        verify(settings, never()).getOrCreateSetting(anyString(), anyString());
    }

    @Test
    void anyoneButRootIsRefusedAndNothingIsStored() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(false)));
        var chinese = agreements.get(LegalAgreements.Kind.DEPLOYMENT, "zh-CN");

        assertThatThrownBy(() -> consent.accept(principal, shown(chinese)).block())
            .isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.getCode()).isEqualTo("LEGAL_CONSENT_ROOT_REQUIRED"));
        verify(settings, never()).getOrCreateSetting(anyString(), anyString());
    }

    private static AdminDtos.LegalConsentRequest shown(LegalAgreements.Agreement agreement) {
        return new AdminDtos.LegalConsentRequest(agreement.version(), agreement.locale(), agreement.sha256());
    }
}
