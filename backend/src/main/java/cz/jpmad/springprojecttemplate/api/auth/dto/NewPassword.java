package cz.jpmad.springprojecttemplate.api.auth.dto;

import cz.jpmad.springprojecttemplate.service.user.PasswordPolicy;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

@Target({FIELD, PARAMETER})
@Retention(RUNTIME)
@Constraint(validatedBy = NewPassword.Validator.class)
public @interface NewPassword {
    String message() default "Heslo je příliš dlouhé nebo obsahuje neplatný znak. Zkraťte ho nebo upravte.";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};

    final class Validator implements ConstraintValidator<NewPassword, String> {
        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            if (value == null || value.isBlank()) {
                return true; // Required values are reported by NotBlank.
            }
            if (!PasswordPolicy.enoughCharacters(value)) {
                context.disableDefaultConstraintViolation();
                context.buildConstraintViolationWithTemplate("Heslo musí mít alespoň 6 znaků.")
                        .addConstraintViolation();
                return false;
            }
            return PasswordPolicy.fitsBcrypt(value);
        }
    }
}
