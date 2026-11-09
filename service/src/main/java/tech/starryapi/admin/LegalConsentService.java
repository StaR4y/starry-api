package tech.starryapi.admin;

import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import tech.starryapi.common.ApiException;

/**
 * Root's consent to the licence (AGPL-3.0-only), the third-party licences and the Deployment and Operation Agreement
 * (docs/legal), asked once, on a new deployment: creating Root on an empty database stores {@value #REQUIRED} (see
 * AdminUserService), and the console then shows the terms to Root, and only to Root, until Root agrees. A deployment
 * whose Root existed before is never asked, and a later version of the agreement does not ask again.
 *
 * <p>The consent quotes the version, language and SHA-256 of the agreement text Root was shown, and is refused when that
 * is not the text this release ships. It is the system settings {@value #ACCEPTED_AT}, {@value #ACCEPTED_BY} and
 * {@value #ACCEPTED_AGREEMENT}; the first one is kept, so agreeing again changes nothing.
 */
@Service
public class LegalConsentService {
    static final String REQUIRED = "legal_consent_required";
    static final String ACCEPTED_AT = "legal_consent_accepted_at";
    static final String ACCEPTED_BY = "legal_consent_accepted_by";
    /** Which text was agreed to: "deployment 1.0 zh-CN sha256:…" (LegalAgreements.Agreement#reference). */
    static final String ACCEPTED_AGREEMENT = "legal_consent_accepted_agreement";

    private final AdminUserService users;
    private final SystemSettingRepository settings;
    private final LegalAgreements agreements;

    public LegalConsentService(AdminUserService users, SystemSettingRepository settings, LegalAgreements agreements) {
        this.users = users;
        this.settings = settings;
        this.agreements = agreements;
    }

    /** The administrator's permissions, with {@code legalConsentRequired} for Root while a new deployment awaits it. */
    public Mono<AdminDtos.AdminPermissions> permissions(AdminPrincipal principal) {
        return users.permissions(principal).flatMap(permissions -> !permissions.root()
            ? Mono.just(permissions)
            : settings.findById(REQUIRED).hasElement()
                .zipWith(settings.findById(ACCEPTED_AT).hasElement())
                .map(asked -> new AdminDtos.AdminPermissions(true, asked.getT1() && !asked.getT2())));
    }

    /** Records Root's consent to the text it quotes; anyone else, and a text this release does not ship, is refused. */
    @Transactional
    public Mono<AdminDtos.AdminPermissions> accept(AdminPrincipal principal, AdminDtos.LegalConsentRequest request) {
        return users.permissions(principal).flatMap(permissions -> {
            if (!permissions.root()) {
                return Mono.error(new ApiException(HttpStatus.FORBIDDEN, "LEGAL_CONSENT_ROOT_REQUIRED",
                    "Only the Root administrator can accept the licence and the Deployment and Operation Agreement"));
            }
            if (request == null || !agreements.matches(LegalAgreements.Kind.DEPLOYMENT, request.version(),
                request.locale(), request.sha256())) {
                return Mono.error(new ApiException(HttpStatus.CONFLICT, "LEGAL_AGREEMENT_CHANGED",
                    "The agreement you read is not the one this version ships; reload it and read it again"));
            }
            String agreed = agreements.get(LegalAgreements.Kind.DEPLOYMENT, request.locale()).reference();
            return settings.getOrCreateSetting(ACCEPTED_AT, Instant.now().toString())
                .then(settings.getOrCreateSetting(ACCEPTED_BY, principal.userId()))
                .then(settings.getOrCreateSetting(ACCEPTED_AGREEMENT, agreed))
                .thenReturn(new AdminDtos.AdminPermissions(true, false));
        });
    }
}
