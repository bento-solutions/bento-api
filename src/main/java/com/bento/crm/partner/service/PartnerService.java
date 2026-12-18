package com.bento.crm.partner.service;

import com.bento.crm.brand.model.Brand;
import com.bento.crm.brand.repository.BrandRepository;
import com.bento.crm.businesstype.repository.BusinessTypeRepository;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.notification.event.AssignmentNotificationFactory;
import com.bento.crm.partner.dto.CreatePartnerRequest;
import com.bento.crm.partner.dto.LeadKpiResponse;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.partner.repository.PartnerSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PartnerService {

    private final PartnerRepository partnerRepository;
    private final BrandRepository brandRepository;
    private final BusinessTypeRepository businessTypeRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final com.bento.crm.ledger.service.LedgerPostingSetupService postingSetup;
    private final com.bento.crm.ledger.service.ExpenseAccountService expenseAccounts;

    @Transactional
    public Partner createPartner(CreatePartnerRequest request) {
        UUID orgId = TenantContext.getCurrentOrganizationId();

        String externalId = blankToNull(request.getExternalId());
        String email = normalizeEmail(request.getEmail());
        String phone = blankToNull(request.getPhone());

        // Bot-ingested leads must carry a contact channel: email OR phone.
        // Hand-entered rows (no external_id) keep the old lenient behaviour.
        if (externalId != null && email == null && phone == null) {
            throw new IllegalArgumentException("Bot leads require email or phone when external_id is present");
        }

        if (externalId != null) {
            Optional<Partner> existing = partnerRepository.findByOrganizationIdAndExternalId(orgId, externalId);
            if (existing.isPresent()) {
                throw new IllegalStateException(
                        "Duplicate lead: external_id already exists id=" + existing.get().getId());
            }
        }

        Partner partner = Partner.builder()
                .type(parseEnum(Partner.PartnerType.class, request.getType(), "type", true))
                .name(request.getName())
                .companyName(request.getCompanyName())
                .email(email)
                .phone(phone)
                .city(request.getCity())
                .country(request.getCountry())
                .source(parseEnum(Partner.PartnerSource.class, request.getSource(), "source", false))
                .score(request.getScore())
                .temperature(parseEnum(Partner.Temperature.class, request.getTemperature(), "temperature", false))
                .priority(parseEnum(Partner.Priority.class, request.getPriority(), "priority", false))
                .qualification(parseEnum(Partner.Qualification.class, request.getQualification(), "qualification", false))
                .stage(parseEnum(Partner.PartnerStage.class,
                        request.getStage() != null ? request.getStage() : "NEW", "stage", true))
                .brandId(resolveBrandId(request.getBrandId(), orgId))
                .businessTypeId(resolveBusinessTypeId(request.getBusinessTypeId(), orgId))
                .assignedToUserId(request.getAssignedToUserId() != null ? UUID.fromString(request.getAssignedToUserId()) : null)
                .ownerId(request.getOwnerId() != null ? UUID.fromString(request.getOwnerId()) : null)
                .estimatedDealValue(request.getEstimatedDealValue())
                .probability(request.getProbability())
                .expectedCloseDate(request.getExpectedCloseDate())
                .comments(request.getComments())
                .company(request.getCompany())
                .productInterests(request.getProductInterests() != null ? request.getProductInterests() : List.<Map<String, Object>>of())
                .campaigns(request.getCampaigns() != null ? request.getCampaigns() : List.<Map<String, Object>>of())
                .notes(request.getNotes())
                .externalId(externalId)
                .sourceUrl(blankToNull(request.getSourceUrl()))
                .build();
        partner.setOrganizationId(orgId);
        postingSetup.checkPartnerGroups(orgId, request.getCustomerGroupId(), request.getSupplierGroupId(),
                request.getBusinessGroupId());
        partner.setCustomerGroupId(request.getCustomerGroupId());
        partner.setSupplierGroupId(request.getSupplierGroupId());
        partner.setBusinessGroupId(request.getBusinessGroupId());
        if (request.getExpenseAccountId() != null) expenseAccounts.require(orgId, request.getExpenseAccountId());
        partner.setExpenseAccountId(request.getExpenseAccountId());

        Partner saved = partnerRepository.save(partner);
        notifyIfAssigned(orgId, null, saved);
        eventPublisher.publishEvent(com.bento.crm.automation.event.EntityChangedEvent.builder()
                .organizationId(orgId)
                .trigger(com.bento.crm.automation.model.AutomationRule.Trigger.PARTNER_CREATED)
                .entityType("PARTNER")
                .entityId(saved.getId())
                .payload(partnerToPayload(saved))
                .build());
        return saved;
    }

    /**
     * The lead for a WhatsApp number, created if the number has none. Keyed on
     * {@code externalId = "whatsapp:<E.164>"}, so repeated calls (and concurrent inbound messages
     * from the same new number, see the Baileys lead resolver) converge on one row; a soft-deleted
     * match is restored rather than duplicated.
     *
     * <p>Takes the organization explicitly and never reads {@code TenantContext}: it is called
     * from the inbox request and from the unauthenticated bot webhook alike.
     *
     * @param displayName the contact's WhatsApp profile name, used as the lead name when present
     * @param assigneeId  who the new lead is assigned to; null leaves it unassigned
     */
    @Transactional
    public Partner findOrCreateWhatsAppLead(UUID orgId, String phoneE164, String displayName, UUID assigneeId) {
        String externalId = "whatsapp:" + phoneE164;
        Optional<Partner> existing = partnerRepository.findByOrganizationIdAndExternalIdIncludingDeleted(orgId, externalId);
        if (existing.isPresent()) {
            Partner partner = existing.get();
            if (partner.getDeletedAt() != null) {
                partner.setDeletedAt(null);
                return partnerRepository.save(partner);
            }
            return partner;
        }

        String name = displayName == null || displayName.isBlank() ? phoneE164 : displayName.strip();
        Partner partner = Partner.builder()
                .type(Partner.PartnerType.LEAD)
                .name(name)
                .phone(phoneE164)
                .source(Partner.PartnerSource.WHATSAPP)
                .stage(Partner.PartnerStage.NEW)
                .brandId(resolveBrandId(null, orgId))
                .assignedToUserId(assigneeId)
                .productInterests(List.<Map<String, Object>>of())
                .campaigns(List.<Map<String, Object>>of())
                .externalId(externalId)
                .build();
        partner.setOrganizationId(orgId);

        Partner saved = partnerRepository.saveAndFlush(partner);
        notifyIfAssigned(orgId, null, saved);
        eventPublisher.publishEvent(com.bento.crm.automation.event.EntityChangedEvent.builder()
                .organizationId(orgId)
                .trigger(com.bento.crm.automation.model.AutomationRule.Trigger.PARTNER_CREATED)
                .entityType("PARTNER")
                .entityId(saved.getId())
                .payload(partnerToPayload(saved))
                .build());
        return saved;
    }

    /** A website lead and whether this request created it (false: the person was already known). */
    public record WebsiteLead(Partner partner, boolean created) {
    }

    private static final int MAX_COMMENTS_LENGTH = 8000;

    /**
     * Files a visitor who asked to be contacted on one of our websites. The same person asking
     * again (same email, case ignored) is not a second lead: the request is added to the existing
     * one's comments, whether a form created it or someone entered it by hand, and a lead that
     * was deleted comes back.
     */
    @Transactional
    public WebsiteLead findOrCreateWebsiteLead(UUID orgId, com.bento.crm.partner.dto.WebsiteLeadRequest request) {
        String email = normalizeEmail(request.email());
        String externalId = "web:" + email;
        String line = websiteLeadLine(request);
        String message = blankToNull(request.message());

        Optional<Partner> existing = partnerRepository.findByOrganizationIdAndExternalIdIncludingDeleted(orgId, externalId);
        if (existing.isEmpty()) {
            existing = partnerRepository.findActiveByOrganizationIdAndEmail(orgId, email).stream().findFirst();
        }
        if (existing.isPresent()) {
            Partner partner = existing.get();
            partner.setDeletedAt(null);
            partner.setComments(appendLine(partner.getComments(), line));
            if (message != null) {
                partner.setNotes(appendLine(partner.getNotes(), message));
            }
            if (partner.getPhone() == null) {
                partner.setPhone(blankToNull(request.phone()));
            }
            if (partner.getCompanyName() == null) {
                partner.setCompanyName(blankToNull(request.company()));
            }
            return new WebsiteLead(partnerRepository.save(partner), false);
        }

        String brandName = blankToNull(request.brand());
        UUID brandId = brandName == null
                ? resolveBrandId(null, orgId)
                // A page that names its product line must not be filed under another one.
                : brandRepository.findByOrganizationIdAndNameIgnoreCase(orgId, brandName).map(Brand::getId).orElse(null);
        Partner partner = Partner.builder()
                .type(Partner.PartnerType.LEAD)
                .name(request.name().strip())
                .companyName(blankToNull(request.company()))
                .email(email)
                .phone(blankToNull(request.phone()))
                .source(Partner.PartnerSource.WEBSITE)
                .stage(Partner.PartnerStage.NEW)
                .brandId(brandId)
                .comments(line)
                .notes(message)
                .productInterests(List.<Map<String, Object>>of())
                .campaigns(List.<Map<String, Object>>of())
                .externalId(externalId)
                .sourceUrl(blankToNull(request.sourceUrl()))
                .build();
        partner.setOrganizationId(orgId);

        Partner saved = partnerRepository.saveAndFlush(partner);
        eventPublisher.publishEvent(com.bento.crm.automation.event.EntityChangedEvent.builder()
                .organizationId(orgId)
                .trigger(com.bento.crm.automation.model.AutomationRule.Trigger.PARTNER_CREATED)
                .entityType("PARTNER")
                .entityId(saved.getId())
                .payload(partnerToPayload(saved))
                .build());
        return new WebsiteLead(saved, true);
    }

    /** One dated line saying what the visitor asked for and where. */
    private static String websiteLeadLine(com.bento.crm.partner.dto.WebsiteLeadRequest request) {
        StringBuilder line = new StringBuilder("[").append(java.time.LocalDate.now()).append("] Website request");
        String form = blankToNull(request.form());
        String url = blankToNull(request.sourceUrl());
        if (form != null || url != null) {
            line.append(" (").append(form != null ? form : url);
            if (form != null && url != null) {
                line.append(", ").append(url);
            }
            line.append(")");
        }
        String brand = blankToNull(request.brand());
        if (brand != null) {
            line.append(". Product: ").append(brand);
        }
        String interest = blankToNull(request.interest());
        if (interest != null) {
            line.append(". Interest: ").append(interest);
        }
        return line.append(".").toString();
    }

    /** Adds a line to a free-text field, up to a size no form can push past. */
    private static String appendLine(String text, String line) {
        if (text == null || text.isBlank()) {
            return line;
        }
        return text.length() + line.length() >= MAX_COMMENTS_LENGTH ? text : text + "\n" + line;
    }

    public Partner getPartner(UUID id) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return partnerRepository.findByOrganizationIdAndId(orgId, id)
                .orElseThrow(() -> new ResourceNotFoundException("Partner not found"));
    }

    public Page<Partner> listPartners(Pageable pageable) {
        return listPartners(null, null, null, null, pageable);
    }

    public Page<Partner> listPartners(String q, Partner.PartnerType type, Partner.PartnerStage stage, UUID assignedToUserId, Pageable pageable) {
        return listPartners(q, type, stage, assignedToUserId, null, null, null, pageable);
    }

    public Page<Partner> listPartners(
            String q,
            Partner.PartnerType type,
            Partner.PartnerStage stage,
            UUID assignedToUserId,
            UUID brandId,
            UUID businessTypeId,
            String interestedProduct,
            Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        List<UUID> restrictToIds = null;
        if (interestedProduct != null && !interestedProduct.isBlank()) {
            restrictToIds = partnerRepository.findIdsByInterestedProduct(orgId, interestedProduct);
        }
        if ((q == null || q.isBlank()) && type == null && stage == null && assignedToUserId == null
                && brandId == null && businessTypeId == null && restrictToIds == null) {
            return partnerRepository.findByOrganizationId(orgId, pageable);
        }
        return partnerRepository.findAll(
                PartnerSpecification.filter(orgId, q, type, stage, assignedToUserId, brandId, businessTypeId, restrictToIds),
                pageable);
    }

    public Page<Partner> listPartnersByType(Partner.PartnerType type, Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return partnerRepository.findByOrganizationIdAndType(orgId, type, pageable);
    }

    /** Months of history in {@link LeadKpiResponse#getMonthlySeries()}, matching the other dashboard sparklines. */
    private static final int LEAD_KPI_MONTHS = 12;

    @Transactional(readOnly = true)
    public LeadKpiResponse getLeadKpi() {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        YearMonth current = YearMonth.now(ZoneOffset.UTC);
        YearMonth first = current.minusMonths(LEAD_KPI_MONTHS - 1L);

        Map<String, Long> perMonth = partnerRepository
                .countCreatedPerMonth(orgId, Partner.PartnerType.LEAD.name(),
                        first.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC))
                .stream()
                .collect(Collectors.toMap(row -> (String) row[0], row -> ((Number) row[1]).longValue()));

        List<Long> series = new ArrayList<>(LEAD_KPI_MONTHS);
        for (YearMonth m = first; !m.isAfter(current); m = m.plusMonths(1)) {
            series.add(perMonth.getOrDefault(m.toString(), 0L));
        }

        return LeadKpiResponse.builder()
                .total(partnerRepository.countByOrganizationIdAndTypeAndDeletedAtIsNull(orgId, Partner.PartnerType.LEAD))
                .newThisMonth(series.get(LEAD_KPI_MONTHS - 1))
                .previousMonth(series.get(LEAD_KPI_MONTHS - 2))
                .monthlySeries(series)
                .build();
    }

    public Page<Partner> listPartnersByStage(Partner.PartnerStage stage, Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return partnerRepository.findByOrganizationIdAndStage(orgId, stage, pageable);
    }

    @Transactional
    public Partner updatePartner(UUID id, CreatePartnerRequest request) {
        Partner partner = getPartner(id);
        UUID previousAssignee = partner.getAssignedToUserId();

        partner.setType(parseEnum(Partner.PartnerType.class, request.getType(), "type", true));
        partner.setName(request.getName());
        partner.setCompanyName(request.getCompanyName());
        partner.setEmail(normalizeEmail(request.getEmail()));
        partner.setPhone(blankToNull(request.getPhone()));
        partner.setCity(request.getCity());
        partner.setCountry(request.getCountry());
        partner.setSource(parseEnum(Partner.PartnerSource.class, request.getSource(), "source", false));
        partner.setScore(request.getScore());
        partner.setTemperature(parseEnum(Partner.Temperature.class, request.getTemperature(), "temperature", false));
        partner.setPriority(parseEnum(Partner.Priority.class, request.getPriority(), "priority", false));
        partner.setQualification(parseEnum(Partner.Qualification.class, request.getQualification(), "qualification", false));
        if (request.getStage() != null) {
            partner.setStage(parseEnum(Partner.PartnerStage.class, request.getStage(), "stage", true));
        }
        if (request.getBrandId() != null && !request.getBrandId().isBlank()) {
            partner.setBrandId(resolveBrandId(request.getBrandId(), partner.getOrganizationId()));
        }
        if (request.getBusinessTypeId() != null && !request.getBusinessTypeId().isBlank()) {
            partner.setBusinessTypeId(resolveBusinessTypeId(request.getBusinessTypeId(), partner.getOrganizationId()));
        }
        partner.setAssignedToUserId(request.getAssignedToUserId() != null ? UUID.fromString(request.getAssignedToUserId()) : null);
        partner.setOwnerId(request.getOwnerId() != null ? UUID.fromString(request.getOwnerId()) : null);
        partner.setEstimatedDealValue(request.getEstimatedDealValue());
        partner.setProbability(request.getProbability());
        partner.setExpectedCloseDate(request.getExpectedCloseDate());
        partner.setComments(request.getComments());
        partner.setCompany(request.getCompany());
        partner.setProductInterests(request.getProductInterests() != null ? request.getProductInterests() : List.<Map<String, Object>>of());
        partner.setCampaigns(request.getCampaigns() != null ? request.getCampaigns() : List.<Map<String, Object>>of());
        partner.setNotes(request.getNotes());
        postingSetup.checkPartnerGroups(partner.getOrganizationId(),
                request.isCustomerGroupIdSet() ? request.getCustomerGroupId() : null,
                request.isSupplierGroupIdSet() ? request.getSupplierGroupId() : null,
                request.isBusinessGroupIdSet() ? request.getBusinessGroupId() : null);
        if (request.isCustomerGroupIdSet()) partner.setCustomerGroupId(request.getCustomerGroupId());
        if (request.isSupplierGroupIdSet()) partner.setSupplierGroupId(request.getSupplierGroupId());
        if (request.isBusinessGroupIdSet()) partner.setBusinessGroupId(request.getBusinessGroupId());
        if (request.isExpenseAccountIdSet()) {
            if (request.getExpenseAccountId() != null && !request.getExpenseAccountId().equals(partner.getExpenseAccountId())) {
                expenseAccounts.require(partner.getOrganizationId(), request.getExpenseAccountId());
            }
            partner.setExpenseAccountId(request.getExpenseAccountId());
        }

        Partner saved = partnerRepository.save(partner);
        notifyIfAssigned(saved.getOrganizationId(), previousAssignee, saved);
        eventPublisher.publishEvent(com.bento.crm.automation.event.EntityChangedEvent.builder()
                .organizationId(saved.getOrganizationId())
                .trigger(com.bento.crm.automation.model.AutomationRule.Trigger.PARTNER_UPDATED)
                .entityType("PARTNER")
                .entityId(saved.getId())
                .payload(partnerToPayload(saved))
                .build());
        return saved;
    }

    private java.util.Map<String, Object> partnerToPayload(Partner p) {
        java.util.Map<String, Object> map = new java.util.HashMap<>();
        map.put("id", p.getId());
        map.put("name", p.getName());
        map.put("companyName", p.getCompanyName());
        map.put("type", p.getType() != null ? p.getType().name() : null);
        map.put("stage", p.getStage() != null ? p.getStage().name() : null);
        map.put("score", p.getScore());
        map.put("city", p.getCity());
        map.put("country", p.getCountry());
        map.put("source", p.getSource() != null ? p.getSource().name() : null);
        map.put("estimatedDealValue", p.getEstimatedDealValue());
        return map;
    }

    private void notifyIfAssigned(UUID orgId, UUID previousAssignee, Partner partner) {
        UUID current = partner.getAssignedToUserId();
        if (current == null || java.util.Objects.equals(current, previousAssignee)) {
            return;
        }
        eventPublisher.publishEvent(AssignmentNotificationFactory.forLead(
                orgId, current, currentActor(), partner.getId(), partner.getName()));
    }

    private static UUID currentActor() {
        try {
            Object principal = SecurityContextHolder.getContext().getAuthentication() != null
                    ? SecurityContextHolder.getContext().getAuthentication().getPrincipal()
                    : null;
            return principal instanceof String s ? UUID.fromString(s) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Soft delete: the partner drops out of every list but stays restorable until
     * {@link PartnerPurgeScheduler} removes it after the retention window.
     */
    @Transactional
    public void deletePartner(UUID id) {
        Partner partner = getPartner(id);
        partner.setDeletedAt(Instant.now());
        partnerRepository.save(partner);
    }

    /**
     * Creates a scraped/imported lot of leads, applying the lot's brand/business type to any
     * entry that does not already specify its own.
     */
    @Transactional
    public List<Partner> batchImport(com.bento.crm.partner.dto.BatchImportPartnersRequest request) {
        List<Partner> created = new java.util.ArrayList<>();
        for (CreatePartnerRequest partnerRequest : request.getPartners()) {
            if (blankToNull(partnerRequest.getBrandId()) == null) {
                partnerRequest.setBrandId(request.getBrandId());
            }
            if (blankToNull(partnerRequest.getBusinessTypeId()) == null) {
                partnerRequest.setBusinessTypeId(request.getBusinessTypeId());
            }
            created.add(createPartner(partnerRequest));
        }
        return created;
    }

    @Transactional
    public int batchDelete(List<UUID> ids) {
        Instant now = Instant.now();
        int deleted = 0;
        for (UUID id : ids) {
            Partner partner = getPartner(id);
            partner.setDeletedAt(now);
            partnerRepository.save(partner);
            deleted++;
        }
        return deleted;
    }

    @Transactional
    public Partner restorePartner(UUID id) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        Partner partner = partnerRepository.findByOrganizationIdAndIdIncludingDeleted(orgId, id)
                .orElseThrow(() -> new ResourceNotFoundException("Partner not found"));
        partner.setDeletedAt(null);
        return partnerRepository.save(partner);
    }

    public Page<Partner> listDeleted(Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return partnerRepository.findDeletedByOrganizationId(orgId, pageable);
    }

    /** Falls back to the organization's default brand when the request omits one. */
    private UUID resolveBrandId(String rawBrandId, UUID orgId) {
        if (rawBrandId != null && !rawBrandId.isBlank()) {
            UUID brandId = UUID.fromString(rawBrandId);
            brandRepository.findByOrganizationIdAndId(orgId, brandId)
                    .orElseThrow(() -> new IllegalArgumentException("Field 'brand_id' has invalid value '" + rawBrandId + "'"));
            return brandId;
        }
        return brandRepository.findDefaultByOrganizationId(orgId).map(Brand::getId).orElse(null);
    }

    private UUID resolveBusinessTypeId(String rawBusinessTypeId, UUID orgId) {
        if (rawBusinessTypeId == null || rawBusinessTypeId.isBlank()) {
            return null;
        }
        UUID businessTypeId = UUID.fromString(rawBusinessTypeId);
        businessTypeRepository.findByOrganizationIdAndId(orgId, businessTypeId)
                .orElseThrow(() -> new IllegalArgumentException("Field 'business_type_id' has invalid value '" + rawBusinessTypeId + "'"));
        return businessTypeId;
    }

    /** Batch-loads the brands/business types referenced by a page of partners, for {@code PartnerResponse} enrichment. */
    public java.util.Map<UUID, Brand> loadBrandsByIds(java.util.Collection<UUID> ids) {
        List<UUID> distinct = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return java.util.Map.of();
        }
        return brandRepository.findAllById(distinct).stream()
                .collect(Collectors.toMap(Brand::getId, java.util.function.Function.identity()));
    }

    public java.util.Map<UUID, com.bento.crm.businesstype.model.BusinessType> loadBusinessTypesByIds(java.util.Collection<UUID> ids) {
        List<UUID> distinct = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            return java.util.Map.of();
        }
        return businessTypeRepository.findAllById(distinct).stream()
                .collect(Collectors.toMap(com.bento.crm.businesstype.model.BusinessType::getId, java.util.function.Function.identity()));
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String normalizeEmail(String email) {
        String clean = blankToNull(email);
        return clean != null ? clean.toLowerCase() : null;
    }

    /**
     * Enum parsing with a 400-friendly error instead of the raw
     * {@code IllegalArgumentException} from {@code valueOf()}, which the bot
     * needs to distinguish bad payloads from server failures.
     */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String raw, String field, boolean required) {
        String clean = blankToNull(raw);
        if (clean == null) {
            if (required) {
                throw new IllegalArgumentException("Field '" + field + "' is required");
            }
            return null;
        }
        try {
            return Enum.valueOf(type, clean);
        } catch (IllegalArgumentException ex) {
            String allowed = Arrays.stream(type.getEnumConstants())
                    .map(Enum::name)
                    .collect(Collectors.joining(", "));
            throw new IllegalArgumentException(
                    "Field '" + field + "' has invalid value '" + raw + "'. Allowed: " + allowed);
        }
    }
}
