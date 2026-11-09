package tech.starryapi.admin;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import tech.starryapi.common.AdminAuth;
import tech.starryapi.common.GlobalExceptionHandler;
import tech.starryapi.config.ProxyProperties;

class AdminPermissionsControllerTest {
    private AdminUserService users;
    private AdminSessionService sessions;
    private WebTestClient client;

    @BeforeEach
    void setUp() {
        var properties = new ProxyProperties();
        sessions = new AdminSessionService(properties);
        users = mock(AdminUserService.class);
        client = WebTestClient.bindToController(new AdminAuthController(users,
            new AdminAuth(properties, sessions), mock(RegistrationSettingsService.class),
            mock(EmailVerificationService.class)))
            .controllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void permissionsRequireALoggedInSession() {
        client.get().uri("/auth/permissions").exchange().expectStatus().isUnauthorized();
        verify(users, never()).permissions(any());
    }

    @Test
    void permissionsAreNotCachedAndReflectTheServerDecision() {
        when(users.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true)),
            Mono.just(new AdminDtos.AdminPermissions(false)));
        String token = session(false);
        for (boolean root : new boolean[] { true, false }) {
            client.get().uri("/auth/permissions").headers(headers -> headers.setBearerAuth(token))
                .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
                .expectBody().jsonPath("$.data.root").isEqualTo(root);
        }
    }

    @Test
    void rootIsToldToAgreeUntilTheConsentIsRecorded() {
        var controller = new AdminAuthController(users, new AdminAuth(new ProxyProperties(), sessions),
            mock(RegistrationSettingsService.class), mock(EmailVerificationService.class));
        LegalConsentService consent = mock(LegalConsentService.class);
        controller.setLegalConsentService(consent);
        WebTestClient withConsent = WebTestClient.bindToController(controller)
            .controllerAdvice(new GlobalExceptionHandler()).build();
        when(consent.permissions(any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true, true)));
        when(consent.accept(any(), any())).thenReturn(Mono.just(new AdminDtos.AdminPermissions(true, false)));
        String digest = "b".repeat(64);
        String token = session(false);

        withConsent.get().uri("/auth/permissions").headers(headers -> headers.setBearerAuth(token))
            .exchange().expectStatus().isOk()
            .expectBody().jsonPath("$.data.root").isEqualTo(true).jsonPath("$.data.legalConsentRequired").isEqualTo(true);
        withConsent.post().uri("/auth/legal-consent").headers(headers -> headers.setBearerAuth(token))
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .bodyValue(java.util.Map.of("version", "1.0", "locale", "zh-CN", "sha256", digest))
            .exchange().expectStatus().isOk().expectHeader().valueEquals("Cache-Control", "no-store")
            .expectBody().jsonPath("$.data.legalConsentRequired").isEqualTo(false);
        verify(consent).accept(any(), eq(new AdminDtos.LegalConsentRequest("1.0", "zh-CN", digest)));
        // A consent has to say which text it agrees to.
        withConsent.post().uri("/auth/legal-consent").headers(headers -> headers.setBearerAuth(token))
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON).bodyValue(java.util.Map.of())
            .exchange().expectStatus().isBadRequest();
        withConsent.post().uri("/auth/legal-consent")
            .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
            .bodyValue(java.util.Map.of("version", "1.0", "locale", "zh-CN", "sha256", digest))
            .exchange().expectStatus().isUnauthorized();
        verify(users, never()).permissions(any());
    }

    @Test
    void initialPasswordMustBeChangedBeforePermissionsAreGranted() {
        client.get().uri("/auth/permissions").headers(headers -> headers.setBearerAuth(session(true)))
            .exchange().expectStatus().isForbidden().expectBody()
            .jsonPath("$.error.code").isEqualTo("FIRST_LOGIN_PASSWORD_CHANGE_REQUIRED");
        verify(users, never()).permissions(any());
    }

    private String session(boolean firstLogin) {
        var user = new AdminUserEntity();
        user.setUserId("root-1");
        user.setUsername("admin");
        user.setRole("ADMIN");
        user.setFirstLogin(firstLogin);
        return sessions.create(user).token();
    }
}
