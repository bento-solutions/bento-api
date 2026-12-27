package com.bento.crm.proposal.service;

import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.service.BusinessNumberService;
import com.bento.crm.proposal.dto.CreateProposalRequest;
import com.bento.crm.proposal.model.Proposal;
import com.bento.crm.proposal.repository.ProposalRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ProposalService {

    /** Devis numbers read DEV-2026-0001, beside the invoices' FAC-2026-0001. */
    static final String NUMBER_PREFIX = "DEV";

    private final ProposalRepository proposalRepository;
    private final BusinessNumberService businessNumberService;

    @Transactional
    public Proposal createProposal(CreateProposalRequest request) {
        Proposal proposal = new Proposal();
        applyRequest(proposal, request);
        proposal.setOrganizationId(TenantContext.getCurrentOrganizationId());
        proposal.setProposalNumber(businessNumberService.next(proposal.getOrganizationId(), NUMBER_PREFIX));
        return proposalRepository.save(proposal);
    }

    /** A devis created before numbering existed gets its number the first time it is printed. */
    @Transactional
    public Proposal ensureNumber(Proposal proposal) {
        if (proposal.getProposalNumber() != null && !proposal.getProposalNumber().isBlank()) {
            return proposal;
        }
        proposal.setProposalNumber(businessNumberService.next(proposal.getOrganizationId(), NUMBER_PREFIX));
        return proposalRepository.save(proposal);
    }

    public Proposal getProposal(UUID id) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return proposalRepository.findByOrganizationIdAndId(orgId, id)
                .orElseThrow(() -> new ResourceNotFoundException("Proposal not found"));
    }

    public Page<Proposal> listProposals(Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return proposalRepository.findByOrganizationId(orgId, pageable);
    }

    @Transactional
    public Proposal updateProposal(UUID id, CreateProposalRequest request) {
        Proposal proposal = getProposal(id);
        applyRequest(proposal, request);
        return proposalRepository.save(proposal);
    }

    private void applyRequest(Proposal proposal, CreateProposalRequest request) {
        proposal.setPartnerId(request.getPartnerId());
        proposal.setTemplateId(request.getTemplateId());
        proposal.setTitle(request.getTitle());
        proposal.setStatus(request.getStatus());
        proposal.setDeliveryMethod(request.getDeliveryMethod());
        proposal.setOpportunityValue(request.getOpportunityValue());
        proposal.setClosingProbability(request.getClosingProbability());
        proposal.setExpectedClosingDate(request.getExpectedClosingDate());
        proposal.setCompetitors(request.getCompetitors());
        proposal.setConfirmationMethod(request.getConfirmationMethod());
        proposal.setConfirmationAttachmentFileId(request.getConfirmationAttachmentFileId());
        proposal.setConfirmationNote(request.getConfirmationNote());
        proposal.setConfirmedAt(request.getConfirmedAt());
        proposal.setSentAt(request.getSentAt());
        proposal.setIntroduction(request.getIntroduction());
        proposal.setWithVat(!Boolean.FALSE.equals(request.getWithVat()));
        proposal.setLines(request.getLines());
    }

    @Transactional
    public void deleteProposal(UUID id) {
        Proposal proposal = getProposal(id);
        proposal.setDeletedAt(java.time.Instant.now());
        proposalRepository.save(proposal);
    }

    @Transactional
    public Proposal restoreProposal(UUID id) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        Proposal proposal = proposalRepository.findByOrganizationIdAndIdIncludingDeleted(orgId, id)
                .orElseThrow(() -> new ResourceNotFoundException("Proposal not found"));
        proposal.setDeletedAt(null);
        return proposalRepository.save(proposal);
    }

    public Page<Proposal> listDeleted(Pageable pageable) {
        UUID orgId = TenantContext.getCurrentOrganizationId();
        return proposalRepository.findDeletedByOrganizationId(orgId, pageable);
    }
}
