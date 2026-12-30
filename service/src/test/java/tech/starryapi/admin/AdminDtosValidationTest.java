package tech.starryapi.admin;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;

class AdminDtosValidationTest {

    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();

    @Test
    void acceptsLegacyLoginPasswordsButBoundsRequestCost() {
        assertThat(validator.validate(new AdminDtos.LoginRequest("admin", "legacy"))).isEmpty();
        assertThat(validator.validate(new AdminDtos.LoginRequest("admin", "x".repeat(129)))).isNotEmpty();
    }

    @Test
    void requiresTenToOneHundredTwentyEightCharactersForNewPasswords() {
        assertThat(validator.validate(new AdminDtos.ChangePasswordRequest("legacy", "x".repeat(9))))
            .isNotEmpty();
        assertThat(validator.validate(new AdminDtos.ChangePasswordRequest("legacy", "x".repeat(10))))
            .isEmpty();
        assertThat(validator.validate(new AdminDtos.ChangePasswordRequest("legacy", "x".repeat(128))))
            .isEmpty();
        assertThat(validator.validate(new AdminDtos.ChangePasswordRequest("legacy", "x".repeat(129))))
            .isNotEmpty();
    }

    @Test
    void appliesTheSameLengthToRegistration() {
        assertThat(validator.validate(registration("x".repeat(9)))).isNotEmpty();
        assertThat(validator.validate(registration("x".repeat(10)))).isEmpty();
        assertThat(validator.validate(registration("x".repeat(128)))).isEmpty();
        assertThat(validator.validate(registration("x".repeat(129)))).isNotEmpty();
    }

    private static AdminDtos.RegisterRequest registration(String password) {
        return new AdminDtos.RegisterRequest("normal-user", "normal@example.com", null, password, null, null);
    }
}
