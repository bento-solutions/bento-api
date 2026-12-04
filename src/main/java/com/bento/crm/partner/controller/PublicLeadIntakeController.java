package com.bento.crm.partner.controller;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.partner.dto.WebsiteLeadRequest;
import com.bento.crm.partner.service.PartnerService;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Where our own websites file a visitor who asked to be contacted. The site's server calls this,
 * never the visitor's browser: the shared secret in the {@value #SECRET_HEADER} header is the
 * credential, and the organization the leads land in is fixed by configuration, so a caller can
 * neither choose a tenant nor read anything back. Without a secret and an organization
 * configured the endpoint does not exist.
 */
@Slf4j
@RestController
@RequestMapping("/public/leads")
@RequiredArgsConstructor
public class PublicLeadIntakeController {

    public static final String SECRET_HEADER = "X-Lead-Intake-Secret";

    private final PartnerService partnerService;
    private final Validator validator;

    @Value("${app.lead-intake.secret:}")
    private String secret;

    @Value("${app.lead-intake.organization-id:}")
    private String organizationId;

    @PostMapping
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = SECRET_HEADER, required = false) String given,
            @RequestBody WebsiteLeadRequest request) {
        UUID orgId = configuredOrganization();
        if (orgId == null || given == null || !MessageDigest.isEqual(
                secret.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.notFound().build();
        }
        // Checked by hand, after the secret: a caller without it learns nothing from a 400.
        Set<ConstraintViolation<WebsiteLeadRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            ConstraintViolation<WebsiteLeadRequest> first = violations.iterator().next();
            return ResponseEntity.badRequest().body(Map.of("error", first.getPropertyPath() + " " + first.getMessage()));
        }
        UUID previous = TenantContext.currentOrganizationIdOrNull();
        TenantContext.setCurrentOrganizationId(orgId);
        try {
            PartnerService.WebsiteLead lead = partnerService.findOrCreateWebsiteLead(orgId, request);
            log.info("[lead-intake] {} lead {} from form '{}'", lead.created() ? "created" : "updated",
                    lead.partner().getId(), request.form());
            return ResponseEntity.status(lead.created() ? HttpStatus.CREATED : HttpStatus.OK)
                    .body(Map.of("id", lead.partner().getId(), "created", lead.created()));
        } finally {
            if (previous == null) {
                TenantContext.clear();
            } else {
                TenantContext.setCurrentOrganizationId(previous);
            }
        }
    }

    /** The organization website leads go to, or null while the intake is not (fully) configured. */
    private UUID configuredOrganization() {
        if (secret == null || secret.isBlank() || organizationId == null || organizationId.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(organizationId.trim());
        } catch (IllegalArgumentException e) {
            log.warn("[lead-intake] LEAD_INTAKE_ORGANIZATION_ID is not a UUID; the intake stays off");
            return null;
        }
    }
}
