package tech.starryapi.account;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AccountHealthRecorderTest {

    @Test
    void permanentCredentialEvidenceIsRecognizedFromTheUsualPhrases() {
        assertThat(AccountHealthRecorder.hasPermanentCredentialEvidence("token_revoked")).isTrue();
        assertThat(AccountHealthRecorder.hasPermanentCredentialEvidence("Access permanently revoked")).isTrue();
        assertThat(AccountHealthRecorder.hasPermanentCredentialEvidence("rate limited")).isFalse();
        assertThat(AccountHealthRecorder.hasPermanentCredentialEvidence(" ")).isFalse();
    }

    @Test
    void quotaAndAuthStatusesStayTheSameAsBefore() {
        assertThat(AccountHealthRecorder.isQuotaStatus(402, false)).isTrue();
        assertThat(AccountHealthRecorder.isQuotaStatus(429, true)).isTrue();
        assertThat(AccountHealthRecorder.isQuotaStatus(429, false)).isFalse();
        assertThat(AccountHealthRecorder.isAuthStatus(401)).isTrue();
        assertThat(AccountHealthRecorder.isAuthStatus(500)).isFalse();
    }
}
