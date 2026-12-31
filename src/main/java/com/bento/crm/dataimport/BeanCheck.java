package com.bento.crm.dataimport;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Runs the request's own validation annotations, the ones {@code @Valid} runs when the same request arrives from a
 * form: the services are called directly here, so nothing else would.
 */
@Component
@RequiredArgsConstructor
class BeanCheck {

    private final Validator validator;

    void valid(Object request) {
        Set<ConstraintViolation<Object>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            ConstraintViolation<Object> v = violations.iterator().next();
            throw new IllegalArgumentException(v.getPropertyPath() + " " + v.getMessage());
        }
    }
}
