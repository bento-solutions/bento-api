package com.bento.crm.mcp;

import com.bento.crm.apitoken.security.ApiTokenPrincipal;
import com.bento.crm.automation.dto.CreateAutomationRuleRequest;
import com.bento.crm.automation.model.AutomationRule;
import com.bento.crm.automation.service.AutomationRuleService;
import com.bento.crm.checklist.dto.ChecklistDtos;
import com.bento.crm.checklist.model.DocumentRequest;
import com.bento.crm.checklist.service.ChecklistService;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.deal.dto.CreateDealActivityRequest;
import com.bento.crm.deal.dto.CreateDealRequest;
import com.bento.crm.deal.model.Deal;
import com.bento.crm.deal.model.DealActivity;
import com.bento.crm.deal.service.DealActivityService;
import com.bento.crm.deal.service.DealService;
import com.bento.crm.drive.dto.DriveDtos;
import com.bento.crm.drive.service.DriveService;
import com.bento.crm.mission.dto.MissionDtos;
import com.bento.crm.mission.model.Mission;
import com.bento.crm.mission.service.MissionService;
import com.bento.crm.partner.model.Partner;
import com.bento.crm.partner.repository.PartnerRepository;
import com.bento.crm.ticket.dto.CreateTicketCommentRequest;
import com.bento.crm.ticket.dto.CreateTicketRequest;
import com.bento.crm.ticket.model.Ticket;
import com.bento.crm.ticket.model.TicketComment;
import com.bento.crm.ticket.service.TicketService;
import io.modelcontextprotocol.common.McpTransportContext;
import lombok.RequiredArgsConstructor;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Day-to-day work for an agent or the assistant: deals and their activities, client missions,
 * support tickets, document checklists, the drive, and automation rules. Same services as the
 * screens; nothing here deletes, and nothing sends an email or a WhatsApp message.
 *
 * <p>Missions and document checklists are guarded by the partner permissions on the REST API
 * (PARTNERS_READ / PARTNERS_WRITE), so their tools take the partners:read / partners:write scopes.
 */
@Component
@RequiredArgsConstructor
public class BentoWorkTools {

    private static final int MAX_ROWS = 100;

    private final McpRunner runner;
    private final DealService dealService;
    private final DealActivityService dealActivityService;
    private final MissionService missionService;
    private final TicketService ticketService;
    private final ChecklistService checklistService;
    private final DriveService driveService;
    private final AutomationRuleService automationService;
    private final PartnerRepository partnerRepository;

    // --- Records returned ----------------------------------------------------------------------

    public record DealSummary(UUID id, String title, String stage, BigDecimal amount, String currency, UUID partnerId,
                              String partnerName, UUID ownerUserId, LocalDate orderDate, LocalDate expectedDeliveryDate,
                              String comments) {}

    public record DealActivitySummary(UUID id, UUID dealId, String type, Instant occurredAt, String title, String notes) {}

    public record MissionSummary(UUID id, String name, String status, UUID partnerId, String partnerName,
                                 LocalDate startDate, LocalDate dueDate, BigDecimal feeAmount, UUID assignedUserId,
                                 String assignedUserName, int deliverables, int delivered, boolean overdue, UUID dealId) {
        static MissionSummary of(MissionDtos.Summary s) {
            return new MissionSummary(s.id(), s.name(), enumName(s.status()), s.partnerId(), s.partnerName(), s.startDate(),
                    s.dueDate(), s.feeAmount(), s.assignedUserId(), s.assignedUserName(), s.deliverables(), s.delivered(),
                    s.overdue(), s.dealId());
        }
    }

    public record TicketSummary(UUID id, String title, String status, String priority, String type, LocalDate deadline,
                                UUID assignedToUserId, String relatedEntityType, UUID relatedEntityId, String description,
                                String resolution) {
        static TicketSummary of(Ticket t) {
            return new TicketSummary(t.getId(), t.getTitle(), enumName(t.getStatus()), enumName(t.getPriority()), t.getType(),
                    t.getDeadline(), t.getAssignedToUserId(),
                    t.getRelatedEntity() == null ? null : enumName(t.getRelatedEntity().getRelatedEntityType()),
                    t.getRelatedEntity() == null ? null : t.getRelatedEntity().getRelatedEntityId(),
                    t.getDescription(), t.getResolution());
        }
    }

    public record TicketReply(UUID id, UUID ticketId, String content, boolean internal, Instant createdAt) {}

    public record ChecklistItem(UUID id, String label, boolean required, String status, String fileName) {}

    public record Checklist(UUID id, String title, String status, UUID partnerId, String partnerName, String period,
                            LocalDate dueDate, int items, int missing, int toCheck, int accepted, boolean overdue,
                            List<ChecklistItem> documents) {
        static Checklist of(ChecklistDtos.Summary s, List<ChecklistDtos.Item> items) {
            return new Checklist(s.id(), s.title(), enumName(s.status()), s.partnerId(), s.partnerName(), s.period(),
                    s.dueDate(), s.items(), s.missing(), s.toCheck(), s.accepted(), s.overdue(),
                    items == null ? null : items.stream().map(i -> new ChecklistItem(i.id(), i.label(), i.required(),
                            enumName(i.status()), i.fileName())).toList());
        }
    }

    public record DriveFolder(UUID id, String name, UUID parentId, UUID partnerId, boolean system) {
        static DriveFolder of(DriveDtos.FolderResponse f) {
            return new DriveFolder(f.id(), f.name(), f.parentId(), f.partnerId(), f.locked());
        }
    }

    public record DriveFile(UUID id, String fileName, String contentType, Long sizeBytes, UUID folderId,
                            List<String> tags, UUID partnerId, String partnerName, Instant uploadedAt) {
        static DriveFile of(DriveDtos.FileResponse f) {
            return new DriveFile(f.id(), f.fileName(), f.contentType(), f.sizeBytes(), f.folderId(), f.tags(),
                    f.partnerId(), f.partnerName(), f.uploadedAt());
        }
    }

    public record DriveResults(List<DriveFolder> folders, List<DriveFile> files) {}

    /** One condition of an automation rule: the field of the record, how it compares, and the value. */
    public record RuleCondition(String field, String operator, String value) {}

    public record AutomationSummary(UUID id, String name, String description, String trigger, boolean enabled,
                                    Map<String, Object> conditions, Map<String, Object> actions) {
        static AutomationSummary of(AutomationRule r) {
            return new AutomationSummary(r.getId(), r.getName(), r.getDescription(), enumName(r.getTrigger()),
                    Boolean.TRUE.equals(r.getIsActive()), r.getConditionGroups(), r.getActions());
        }
    }

    // --- Deals ---------------------------------------------------------------------------------

    private static final String DEAL_STAGES = "OPEN (in progress), PO_SENT, AWAITING_DELIVERY, AWAITING_INVOICING, "
            + "INVOICED, PAID, OVERDUE, CLOSED_WON, CLOSED_LOST";

    @McpTool(name = "deals_list",
            description = "Deals, newest first, with their stage, amount, client and owner. Filter by words in the "
                    + "title, stage, client or owner. Stages: " + DEAL_STAGES + ".",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<DealSummary> listDeals(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Words to look for (title, order number...)") String query,
            @McpToolParam(required = false, description = "Only this stage: " + DEAL_STAGES) String stage,
            @McpToolParam(required = false, description = "Only this client's deals (partner id)") String partnerId,
            @McpToolParam(required = false, description = "Only deals owned by this user id") String ownerUserId,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:read", "sales:write");
        Deal.DealStage st = blank(stage) ? null : parse(Deal.DealStage.class, stage, "stage");
        UUID pid = optionalUuid(partnerId, "partnerId");
        UUID owner = optionalUuid(ownerUserId, "ownerUserId");
        int size = size(limit);
        return runner.read(caller, () -> {
            List<Deal> deals = dealService.listDeals(blankToNull(query), st, pid, owner,
                    PageRequest.of(0, size, Sort.by(Sort.Direction.DESC, "createdAt"))).getContent();
            Map<UUID, String> names = partnerNames(caller, deals.stream().map(Deal::getPartnerId).toList());
            return deals.stream().map(d -> deal(d, names)).toList();
        }, "DEALS_READ");
    }

    @McpTool(name = "deals_create",
            description = "Create a deal for a client (find the client first with crm_search_partners). New deals start "
                    + "in stage OPEN unless you give another. Stages: " + DEAL_STAGES + ".",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public DealSummary createDeal(
            McpTransportContext context,
            @McpToolParam(description = "Client (partner) id") String partnerId,
            @McpToolParam(description = "Deal title") String title,
            @McpToolParam(required = false, description = "Amount") BigDecimal amount,
            @McpToolParam(required = false, description = "Currency code, e.g. MAD or EUR") String currency,
            @McpToolParam(required = false, description = "Stage (default OPEN)") String stage,
            @McpToolParam(required = false, description = "Expected delivery date, YYYY-MM-DD") String expectedDeliveryDate,
            @McpToolParam(required = false, description = "Owner (salesperson) user id") String ownerUserId,
            @McpToolParam(required = false, description = "Comments") String comments) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:write");
        CreateDealRequest r = new CreateDealRequest();
        r.setPartnerId(uuid(partnerId, "partnerId"));
        r.setTitle(required(title, "title"));
        r.setStage(blank(stage) ? Deal.DealStage.OPEN : parse(Deal.DealStage.class, stage, "stage"));
        r.setAmount(amount);
        r.setCurrency(blankToNull(currency));
        r.setEstimatedDeliveryDate(date(expectedDeliveryDate, "expectedDeliveryDate"));
        r.setSalesPersonUserId(optionalUuid(ownerUserId, "ownerUserId"));
        r.setComments(blankToNull(comments));
        return runner.write(caller, () -> {
            partner(caller, r.getPartnerId());
            Deal d = dealService.createDeal(r);
            return deal(d, partnerNames(caller, List.of(d.getPartnerId())));
        }, "DEALS_CREATE");
    }

    @McpTool(name = "deals_update",
            description = "Change a deal: move it to another stage, or change its amount, expected delivery date, owner, "
                    + "title or comments. Only the fields you pass change. Stages: " + DEAL_STAGES
                    + ". A won stage takes the ordered goods out of stock; CLOSED_LOST gives them back.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public DealSummary updateDeal(
            McpTransportContext context,
            @McpToolParam(description = "Deal id") String dealId,
            @McpToolParam(required = false, description = "New stage") String stage,
            @McpToolParam(required = false, description = "New amount") BigDecimal amount,
            @McpToolParam(required = false, description = "New expected delivery date, YYYY-MM-DD") String expectedDeliveryDate,
            @McpToolParam(required = false, description = "New owner (salesperson) user id") String ownerUserId,
            @McpToolParam(required = false, description = "New title") String title,
            @McpToolParam(required = false, description = "New comments (replace the old ones)") String comments) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:write");
        UUID id = uuid(dealId, "dealId");
        Deal.DealStage st = blank(stage) ? null : parse(Deal.DealStage.class, stage, "stage");
        LocalDate expected = date(expectedDeliveryDate, "expectedDeliveryDate");
        UUID owner = optionalUuid(ownerUserId, "ownerUserId");
        return runner.write(caller, () -> {
            CreateDealRequest r = requestFrom(dealService.getDeal(id));
            if (st != null) r.setStage(st);
            if (amount != null) r.setAmount(amount);
            if (expected != null) r.setEstimatedDeliveryDate(expected);
            if (owner != null) r.setSalesPersonUserId(owner);
            if (!blank(title)) r.setTitle(title.strip());
            if (comments != null) r.setComments(blankToNull(comments));
            Deal d = dealService.updateDeal(id, r);
            return deal(d, partnerNames(caller, List.of(d.getPartnerId())));
        }, "DEALS_WRITE");
    }

    @McpTool(name = "deals_log_activity",
            description = "Log a call, meeting, email, note or follow-up on a deal, with its date. Nothing is sent: this "
                    + "only records what happened.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public DealActivitySummary logDealActivity(
            McpTransportContext context,
            @McpToolParam(description = "Deal id") String dealId,
            @McpToolParam(description = "CALL, MEETING, EMAIL, NOTE or FOLLOW_UP") String type,
            @McpToolParam(description = "What was said or agreed") String notes,
            @McpToolParam(required = false, description = "Short title or subject") String title,
            @McpToolParam(required = false, description = "When it happened, YYYY-MM-DD (default now)") String date,
            @McpToolParam(required = false, description = "Duration in minutes (calls and meetings)") Integer durationMinutes,
            @McpToolParam(required = false, description = "Outcome of a call, e.g. interested, no answer") String outcome) {
        ApiTokenPrincipal caller = McpCaller.require(context, "sales:write");
        UUID id = uuid(dealId, "dealId");
        DealActivity.Type t = parse(DealActivity.Type.class, required(type, "type"), "type");
        String text = required(notes, "notes");
        LocalDate day = date(date, "date");
        CreateDealActivityRequest r = new CreateDealActivityRequest();
        r.setType(t.name());
        r.setOccurredAt(day == null ? null : day.atTime(LocalTime.NOON).toInstant(ZoneOffset.UTC));
        r.setTitle(blankToNull(title));
        r.setSubject(blankToNull(title));
        r.setDurationMinutes(durationMinutes);
        r.setOutcome(blankToNull(outcome));
        r.setSummary(text);
        r.setContent(text);
        if (t == DealActivity.Type.EMAIL) r.setBody(text);
        return runner.write(caller, () -> {
            DealActivity a = dealActivityService.createActivity(id, r);
            return new DealActivitySummary(a.getId(), a.getDealId(), enumName(a.getType()), a.getOccurredAt(), a.getTitle(), text);
        }, "DEAL_ACTIVITIES_CREATE");
    }

    // --- Missions ------------------------------------------------------------------------------

    @McpTool(name = "missions_list",
            description = "Client missions (work done for a client: annual accounts, an audit...), soonest due first, with "
                    + "status, dates, fee and how many deliverables are delivered. Statuses: PLANNED, IN_PROGRESS, DONE, CANCELLED.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<MissionSummary> listMissions(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Only this client's missions (partner id)") String partnerId,
            @McpToolParam(required = false, description = "Only this status") String status,
            @McpToolParam(required = false, description = "Only missions from this deal") String dealId,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:read", "partners:write");
        UUID pid = optionalUuid(partnerId, "partnerId");
        UUID did = optionalUuid(dealId, "dealId");
        Mission.Status st = blank(status) ? null : parse(Mission.Status.class, status, "status");
        int size = size(limit);
        return runner.read(caller, () -> missionService.list(pid, st, did).stream().limit(size)
                .map(MissionSummary::of).toList(), "PARTNERS_READ");
    }

    @McpTool(name = "missions_create",
            description = "Create a mission for a client. It starts PLANNED unless you give another status.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public MissionSummary createMission(
            McpTransportContext context,
            @McpToolParam(description = "Client (partner) id") String partnerId,
            @McpToolParam(description = "Mission name") String name,
            @McpToolParam(required = false, description = "Description") String description,
            @McpToolParam(required = false, description = "PLANNED, IN_PROGRESS, DONE or CANCELLED") String status,
            @McpToolParam(required = false, description = "Start date, YYYY-MM-DD") String startDate,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "Fee amount") BigDecimal feeAmount,
            @McpToolParam(required = false, description = "Team member (user id) in charge") String assignedUserId,
            @McpToolParam(required = false, description = "Deal it comes from") String dealId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        MissionDtos.MissionRequest r = new MissionDtos.MissionRequest(uuid(partnerId, "partnerId"), required(name, "name"),
                blankToNull(description), blank(status) ? null : parse(Mission.Status.class, status, "status"),
                date(startDate, "startDate"), date(dueDate, "dueDate"), feeAmount,
                optionalUuid(assignedUserId, "assignedUserId"), optionalUuid(dealId, "dealId"));
        return runner.write(caller, () -> MissionSummary.of(missionService.create(r).mission()), "PARTNERS_WRITE");
    }

    @McpTool(name = "missions_update",
            description = "Change a mission: its status (PLANNED, IN_PROGRESS, DONE, CANCELLED), dates, fee, name or "
                    + "who is in charge. Only the fields you pass change.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public MissionSummary updateMission(
            McpTransportContext context,
            @McpToolParam(description = "Mission id") String missionId,
            @McpToolParam(required = false, description = "New status") String status,
            @McpToolParam(required = false, description = "New start date, YYYY-MM-DD") String startDate,
            @McpToolParam(required = false, description = "New due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "New fee amount") BigDecimal feeAmount,
            @McpToolParam(required = false, description = "New name") String name,
            @McpToolParam(required = false, description = "New description") String description,
            @McpToolParam(required = false, description = "New team member (user id) in charge") String assignedUserId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        UUID id = uuid(missionId, "missionId");
        MissionDtos.MissionRequest r = new MissionDtos.MissionRequest(null, blank(name) ? null : name.strip(), description,
                blank(status) ? null : parse(Mission.Status.class, status, "status"), date(startDate, "startDate"),
                date(dueDate, "dueDate"), feeAmount, optionalUuid(assignedUserId, "assignedUserId"), null);
        return runner.write(caller, () -> MissionSummary.of(missionService.update(id, r).mission()), "PARTNERS_WRITE");
    }

    // --- Tickets -------------------------------------------------------------------------------

    @McpTool(name = "tickets_list",
            description = "Support tickets, newest first: all, those of a record (e.g. a client), those assigned to a "
                    + "user ('none' for unassigned), or those in one status (OPEN, IN_PROGRESS, RESOLVED, CLOSED).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<TicketSummary> listTickets(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Only this status") String status,
            @McpToolParam(required = false, description = "PARTNER, DEAL, PROPOSAL...") String relatedEntityType,
            @McpToolParam(required = false, description = "The linked record's id") String relatedEntityId,
            @McpToolParam(required = false, description = "Assignee user id, or 'none'") String assignedToUserId,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tickets:read", "tickets:write");
        Ticket.Status st = blank(status) ? null : parse(Ticket.Status.class, status, "status");
        RelatedEntityType rt = blank(relatedEntityType) ? null
                : parse(RelatedEntityType.class, relatedEntityType, "relatedEntityType");
        UUID rid = optionalUuid(relatedEntityId, "relatedEntityId");
        int size = size(limit);
        return runner.read(caller, () -> ticketService.listTickets(rt, rid, blankToNull(assignedToUserId),
                        PageRequest.of(0, st == null ? size : 500, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent().stream()
                .filter(t -> st == null || t.getStatus() == st)
                .limit(size)
                .map(TicketSummary::of).toList(), "TICKETS_READ");
    }

    @McpTool(name = "tickets_create",
            description = "Open a support ticket, optionally for a client and assigned to a team member. The assignee is "
                    + "notified in Bento.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public TicketSummary createTicket(
            McpTransportContext context,
            @McpToolParam(description = "Title") String title,
            @McpToolParam(required = false, description = "Description of the problem") String description,
            @McpToolParam(required = false, description = "LOW, MEDIUM, HIGH or URGENT") String priority,
            @McpToolParam(required = false, description = "Client (partner) id the ticket is about") String partnerId,
            @McpToolParam(required = false, description = "Assignee user id") String assignedToUserId,
            @McpToolParam(required = false, description = "Deadline, YYYY-MM-DD") String deadline,
            @McpToolParam(required = false, description = "Free type label, e.g. bug, question") String type) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tickets:write");
        CreateTicketRequest r = new CreateTicketRequest();
        r.setTitle(required(title, "title"));
        r.setDescription(blankToNull(description));
        r.setPriority(blank(priority) ? null : parse(Ticket.Priority.class, priority, "priority"));
        r.setPartnerId(optionalUuid(partnerId, "partnerId"));
        r.setAssignedToUserId(optionalUuid(assignedToUserId, "assignedToUserId"));
        r.setDeadline(date(deadline, "deadline"));
        r.setType(blankToNull(type));
        r.setStatus(Ticket.Status.OPEN);
        return runner.write(caller, () -> {
            if (r.getPartnerId() != null) partner(caller, r.getPartnerId());
            return TicketSummary.of(ticketService.createTicket(r));
        }, "TICKETS_CREATE");
    }

    @McpTool(name = "tickets_reply",
            description = "Add a reply to a ticket's thread. A reply that is not internal is the answer to the customer "
                    + "and may be shown to them; Bento does not email it. Use internal=true for a note only the team sees.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public TicketReply replyToTicket(
            McpTransportContext context,
            @McpToolParam(description = "Ticket id") String ticketId,
            @McpToolParam(description = "The reply text") String content,
            @McpToolParam(required = false, description = "true for an internal team note (default false)") Boolean internal) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tickets:write");
        UUID id = uuid(ticketId, "ticketId");
        CreateTicketCommentRequest r = new CreateTicketCommentRequest();
        r.setContent(required(content, "content"));
        r.setIsInternal(Boolean.TRUE.equals(internal));
        r.setAuthorRole("AGENT");
        return runner.write(caller, () -> {
            TicketComment c = ticketService.addComment(id, r);
            return new TicketReply(c.getId(), c.getTicketId(), c.getContent(), Boolean.TRUE.equals(c.getIsInternal()),
                    c.getCreatedAt());
        }, "TICKETS_WRITE");
    }

    @McpTool(name = "tickets_close",
            description = "Close a ticket (status CLOSED, or RESOLVED if you say so), with what was done to solve it.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public TicketSummary closeTicket(
            McpTransportContext context,
            @McpToolParam(description = "Ticket id") String ticketId,
            @McpToolParam(required = false, description = "How it was solved") String resolution,
            @McpToolParam(required = false, description = "CLOSED (default) or RESOLVED") String status) {
        ApiTokenPrincipal caller = McpCaller.require(context, "tickets:write");
        UUID id = uuid(ticketId, "ticketId");
        Ticket.Status st = blank(status) ? Ticket.Status.CLOSED : parse(Ticket.Status.class, status, "status");
        if (st != Ticket.Status.CLOSED && st != Ticket.Status.RESOLVED) {
            throw new McpCaller.McpToolException("status must be CLOSED or RESOLVED");
        }
        return runner.write(caller, () -> {
            CreateTicketRequest r = requestFrom(ticketService.getTicket(id));
            r.setStatus(st);
            if (!blank(resolution)) r.setResolution(resolution.strip());
            return TicketSummary.of(ticketService.updateTicket(id, r));
        }, "TICKETS_WRITE");
    }

    // --- Document checklists -------------------------------------------------------------------

    @McpTool(name = "checklists_list",
            description = "Checklists of documents asked from clients (bank statements, invoices...), open ones first, "
                    + "with how many are missing, to check or accepted. Give checklistId to get its documents and their ids.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<Checklist> listChecklists(
            McpTransportContext context,
            @McpToolParam(required = false, description = "One checklist's id: returns it with its documents") String checklistId,
            @McpToolParam(required = false, description = "Only this client's checklists (partner id)") String partnerId,
            @McpToolParam(required = false, description = "OPEN, COMPLETE or CANCELLED") String status,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:read", "partners:write");
        UUID cid = optionalUuid(checklistId, "checklistId");
        UUID pid = optionalUuid(partnerId, "partnerId");
        DocumentRequest.Status st = blank(status) ? null : parse(DocumentRequest.Status.class, status, "status");
        int size = size(limit);
        return runner.read(caller, () -> {
            if (cid != null) {
                ChecklistDtos.Detail d = checklistService.get(cid);
                return List.of(Checklist.of(d.request(), d.items()));
            }
            return checklistService.list(pid, st).stream().limit(size).map(s -> Checklist.of(s, null)).toList();
        }, "PARTNERS_READ");
    }

    @McpTool(name = "checklists_create",
            description = "Ask a client for a list of documents. Give the documents, or a template: MONTHLY (the month's "
                    + "documents), QUARTERLY_VAT, YEAR_END or ONBOARDING. Reminders are off unless you choose a channel.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public Checklist createChecklist(
            McpTransportContext context,
            @McpToolParam(description = "Client (partner) id") String partnerId,
            @McpToolParam(required = false, description = "Title (default: the template's)") String title,
            @McpToolParam(required = false, description = "The documents to ask for") List<String> documents,
            @McpToolParam(required = false, description = "MONTHLY, QUARTERLY_VAT, YEAR_END or ONBOARDING") String template,
            @McpToolParam(required = false, description = "Period, e.g. 2026-11 or Q4 2026") String period,
            @McpToolParam(required = false, description = "Due date, YYYY-MM-DD") String dueDate,
            @McpToolParam(required = false, description = "Reminders: NONE (default), EMAIL, WHATSAPP or BOTH") String remindChannel,
            @McpToolParam(required = false, description = "Note to the client") String note) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        DocumentRequest.Channel channel = blank(remindChannel) ? DocumentRequest.Channel.NONE
                : parse(DocumentRequest.Channel.class, remindChannel, "remindChannel");
        ChecklistDtos.CreateRequest r = new ChecklistDtos.CreateRequest(uuid(partnerId, "partnerId"), blankToNull(title),
                blankToNull(period), date(dueDate, "dueDate"), channel, null, blankToNull(note), blankToNull(template),
                documents);
        return runner.write(caller, () -> {
            ChecklistDtos.Detail d = checklistService.create(r);
            return Checklist.of(d.request(), d.items());
        }, "PARTNERS_WRITE");
    }

    @McpTool(name = "checklists_check_item",
            description = "Tick a document of a checklist off as accepted (it may have been received outside Bento), or "
                    + "reject one the client sent, saying what is wrong so they send it again. The checklist completes "
                    + "when every required document is accepted.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public Checklist checkItem(
            McpTransportContext context,
            @McpToolParam(description = "Document (item) id, from checklists_list with a checklistId") String itemId,
            @McpToolParam(required = false, description = "ACCEPTED (default) or REJECTED") String decision,
            @McpToolParam(required = false, description = "Note; required when rejecting") String note) {
        ApiTokenPrincipal caller = McpCaller.require(context, "partners:write");
        UUID id = uuid(itemId, "itemId");
        boolean reject = !blank(decision) && decision.strip().equalsIgnoreCase("REJECTED");
        if (!blank(decision) && !reject && !decision.strip().equalsIgnoreCase("ACCEPTED")) {
            throw new McpCaller.McpToolException("decision must be ACCEPTED or REJECTED");
        }
        return runner.write(caller, () -> {
            ChecklistDtos.Detail d = reject
                    ? checklistService.review(id, new ChecklistDtos.Review(
                            com.bento.crm.checklist.model.DocumentRequestItem.Status.REJECTED, note))
                    : checklistService.markAccepted(id, note);
            return Checklist.of(d.request(), d.items());
        }, "PARTNERS_WRITE");
    }

    // --- Drive ---------------------------------------------------------------------------------

    @McpTool(name = "drive_search",
            description = "Search the drive: folders whose name matches, and files by name, description or tag, "
                    + "optionally only in one folder, of one type (pdf, image, xlsx...) or of one client. Without words "
                    + "it lists a folder (or the top level).",
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public DriveResults searchDrive(
            McpTransportContext context,
            @McpToolParam(required = false, description = "Words in the name, description or tags") String query,
            @McpToolParam(required = false, description = "Only in this folder (id)") String folderId,
            @McpToolParam(required = false, description = "File type: pdf, image, xlsx, docx, csv...") String type,
            @McpToolParam(required = false, description = "Only this client's files (partner id)") String partnerId,
            @McpToolParam(required = false, description = "Results, 1-100 (default 25)") Integer limit) {
        ApiTokenPrincipal caller = McpCaller.require(context, "files:read", "files:write");
        UUID fid = optionalUuid(folderId, "folderId");
        UUID pid = optionalUuid(partnerId, "partnerId");
        String q = blankToNull(query);
        String kind = blank(type) ? null : type.strip().toLowerCase(Locale.ROOT).replaceFirst("^\\.", "");
        int size = size(limit);
        return runner.read(caller, () -> {
            boolean searching = q != null || pid != null;
            DriveDtos.Listing l = driveService.list(searching ? null : fid, q, null, pid, 0, 200);
            List<DriveFile> files = l.files().stream()
                    .filter(f -> !searching || fid == null || fid.equals(f.folderId()))
                    .filter(f -> kind == null || matchesType(f, kind))
                    .limit(size).map(DriveFile::of).toList();
            List<DriveFolder> folders;
            if (q != null) {
                String needle = q.toLowerCase(Locale.ROOT);
                folders = driveService.allFolders().stream()
                        .filter(f -> f.name() != null && f.name().toLowerCase(Locale.ROOT).contains(needle))
                        .filter(f -> fid == null || fid.equals(f.parentId()))
                        .limit(size).map(DriveFolder::of).toList();
            } else {
                folders = l.folders().stream().limit(size).map(DriveFolder::of).toList();
            }
            return new DriveResults(folders, files);
        }, "FILES_READ");
    }

    @McpTool(name = "drive_create_folder",
            description = "Create a folder in the drive, at the top level or inside another folder, optionally for a client.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public DriveFolder createFolder(
            McpTransportContext context,
            @McpToolParam(description = "Folder name") String name,
            @McpToolParam(required = false, description = "Parent folder id (default: top level)") String parentId,
            @McpToolParam(required = false, description = "Client (partner) the folder belongs to") String partnerId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "files:write");
        DriveDtos.FolderRequest r = new DriveDtos.FolderRequest(required(name, "name"), optionalUuid(parentId, "parentId"),
                optionalUuid(partnerId, "partnerId"));
        return runner.write(caller, () -> DriveFolder.of(driveService.createFolder(r)), "FILES_WRITE");
    }

    @McpTool(name = "drive_move_file",
            description = "Move a drive file into a folder (find folder ids with drive_search), or to the top level.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public DriveFile moveFile(
            McpTransportContext context,
            @McpToolParam(description = "File id") String fileId,
            @McpToolParam(required = false, description = "Target folder id; leave empty to move to the top level") String folderId) {
        ApiTokenPrincipal caller = McpCaller.require(context, "files:write");
        UUID id = uuid(fileId, "fileId");
        UUID target = optionalUuid(folderId, "folderId");
        DriveDtos.FileUpdateRequest r = new DriveDtos.FileUpdateRequest(null, target, target == null, null, null, null, null);
        return runner.write(caller, () -> DriveFile.of(driveService.updateFile(id, r)), "FILES_WRITE");
    }

    // --- Automation ----------------------------------------------------------------------------

    private static final String AUTOMATION_HELP = "Triggers: PARTNER_CREATED, PARTNER_UPDATED, DEAL_CREATED, DEAL_UPDATED, "
            + "TICKET_CREATED, TICKET_UPDATED. Conditions compare a field of the record: partners have name, companyName, "
            + "type, stage, score, city, country, source, estimatedDealValue; deals have title, stage, amount, partnerId, "
            + "salesPersonUserId; tickets have title, status, priority, type, categoryId, partnerId, assignedToUserId. "
            + "Operators: equals, not_equals, contains, starts_with, is_null, is_not_null. The one action is creating "
            + "a task linked to the record.";

    @McpTool(name = "automation_list",
            description = "The organization's automation rules: trigger, whether enabled, conditions and actions. "
                    + AUTOMATION_HELP,
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, openWorldHint = false))
    public List<AutomationSummary> listAutomations(McpTransportContext context) {
        ApiTokenPrincipal caller = McpCaller.require(context, "automation:read", "automation:write");
        return runner.read(caller, () -> automationService.listAutomationRules(
                        PageRequest.of(0, MAX_ROWS, Sort.by(Sort.Direction.DESC, "createdAt")))
                .getContent().stream().map(AutomationSummary::of).toList(), "AUTOMATION_RULES_READ");
    }

    @McpTool(name = "automation_create",
            description = "Create an automation rule: when the trigger fires and the conditions match, Bento creates a "
                    + "task with the given title. " + AUTOMATION_HELP,
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, openWorldHint = false))
    public AutomationSummary createAutomation(
            McpTransportContext context,
            @McpToolParam(description = "Rule name") String name,
            @McpToolParam(description = "Trigger, e.g. DEAL_UPDATED") String trigger,
            @McpToolParam(description = "Title of the task to create") String taskTitle,
            @McpToolParam(required = false, description = "Description of the task") String taskDescription,
            @McpToolParam(required = false, description = "Conditions (none: every time)") List<RuleCondition> conditions,
            @McpToolParam(required = false, description = "true: all conditions must match (default); false: any") Boolean matchAll,
            @McpToolParam(required = false, description = "Rule description") String description,
            @McpToolParam(required = false, description = "Enabled at once (default true)") Boolean enabled) {
        ApiTokenPrincipal caller = McpCaller.require(context, "automation:write");
        CreateAutomationRuleRequest r = new CreateAutomationRuleRequest();
        r.setName(required(name, "name"));
        r.setDescription(blankToNull(description));
        r.setTrigger(parse(AutomationRule.Trigger.class, required(trigger, "trigger"), "trigger"));
        r.setIsActive(enabled == null || enabled);
        List<Map<String, Object>> conds = new ArrayList<>();
        if (conditions != null) {
            for (RuleCondition c : conditions) {
                if (c == null || blank(c.field())) throw new McpCaller.McpToolException("Each condition needs a field");
                String op = blank(c.operator()) ? "equals" : c.operator().strip().toLowerCase(Locale.ROOT);
                if (!List.of("equals", "not_equals", "contains", "starts_with", "is_null", "is_not_null").contains(op)) {
                    throw new McpCaller.McpToolException("Unknown operator " + c.operator());
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("field", c.field().strip());
                m.put("operator", op);
                m.put("value", c.value());
                conds.add(m);
            }
        }
        Map<String, Object> groups = new LinkedHashMap<>();
        groups.put("operator", matchAll == null || matchAll ? "AND" : "OR");
        groups.put("conditions", conds);
        r.setConditionGroups(groups);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("title", required(taskTitle, "taskTitle"));
        if (!blank(taskDescription)) task.put("description", taskDescription.strip());
        Map<String, Object> actions = new HashMap<>();
        actions.put("createTask", task);
        r.setActions(actions);
        r.setVersion(1);
        return runner.write(caller, () -> AutomationSummary.of(automationService.createAutomationRule(r)),
                "AUTOMATION_RULES_CREATE");
    }

    @McpTool(name = "automation_set_enabled",
            description = "Turn an automation rule on or off. Nothing else about the rule changes.",
            annotations = @McpTool.McpAnnotations(readOnlyHint = false, destructiveHint = false, idempotentHint = true,
                    openWorldHint = false))
    public AutomationSummary setAutomationEnabled(
            McpTransportContext context,
            @McpToolParam(description = "Rule id") String ruleId,
            @McpToolParam(description = "true to turn on, false to turn off") Boolean enabled) {
        ApiTokenPrincipal caller = McpCaller.require(context, "automation:write");
        UUID id = uuid(ruleId, "ruleId");
        if (enabled == null) throw new McpCaller.McpToolException("enabled is required");
        return runner.write(caller, () -> {
            AutomationRule rule = automationService.getAutomationRule(id);
            CreateAutomationRuleRequest r = new CreateAutomationRuleRequest(rule.getName(), rule.getDescription(), enabled,
                    rule.getTrigger(), rule.getConditionGroups(), rule.getActions(), rule.getPriority(),
                    rule.getStopOnMatch(), rule.getRuleVersion());
            return AutomationSummary.of(automationService.updateAutomationRule(id, r));
        }, "AUTOMATION_RULES_WRITE");
    }

    // --- Helpers -------------------------------------------------------------------------------

    private DealSummary deal(Deal d, Map<UUID, String> names) {
        return new DealSummary(d.getId(), d.getTitle(), enumName(d.getStage()), d.getAmount(), d.getCurrency(), d.getPartnerId(),
                names.get(d.getPartnerId()), d.getSalesPersonUserId(), d.getOrderDate(), d.getEstimatedDeliveryDate(),
                d.getComments());
    }

    private Map<UUID, String> partnerNames(ApiTokenPrincipal caller, Collection<UUID> ids) {
        Map<UUID, String> out = new HashMap<>();
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) return out;
        for (Partner p : partnerRepository.findAllById(wanted)) {
            if (caller.organizationId().equals(p.getOrganizationId())) {
                out.put(p.getId(), p.getCompanyName() != null && !p.getCompanyName().isBlank() ? p.getCompanyName() : p.getName());
            }
        }
        return out;
    }

    private void partner(ApiTokenPrincipal caller, UUID id) {
        partnerRepository.findByOrganizationIdAndId(caller.organizationId(), id)
                .orElseThrow(() -> new McpCaller.McpToolException("Partner not found"));
    }

    private static boolean matchesType(DriveDtos.FileResponse f, String kind) {
        String ct = f.contentType() == null ? "" : f.contentType().toLowerCase(Locale.ROOT);
        String fn = f.fileName() == null ? "" : f.fileName().toLowerCase(Locale.ROOT);
        return ct.contains(kind) || fn.endsWith("." + kind);
    }

    private static CreateDealRequest requestFrom(Deal d) {
        CreateDealRequest r = new CreateDealRequest();
        r.setPartnerId(d.getPartnerId());
        r.setProposalId(d.getProposalId());
        r.setTitle(d.getTitle());
        r.setStage(d.getStage());
        r.setAmount(d.getAmount());
        r.setDiscount(d.getDiscount());
        r.setComments(d.getComments());
        r.setOrderNumber(d.getOrderNumber());
        r.setOrderDate(d.getOrderDate());
        r.setRequestedDeliveryDate(d.getRequestedDeliveryDate());
        r.setEstimatedDeliveryDate(d.getEstimatedDeliveryDate());
        r.setExpectedDeliveryDateVendor(d.getExpectedDeliveryDateVendor());
        r.setDeliveryDate(d.getDeliveryDate());
        r.setCustomerAccount(d.getCustomerAccount());
        r.setBillingAddress(d.getBillingAddress());
        r.setDeliveryAddress(d.getDeliveryAddress());
        r.setContactPerson(d.getContactPerson());
        r.setContactEmail(d.getContactEmail());
        r.setContactPhone(d.getContactPhone());
        r.setSalesPersonUserId(d.getSalesPersonUserId());
        r.setSalesRegion(d.getSalesRegion());
        r.setCurrency(d.getCurrency());
        r.setPaymentTerms(d.getPaymentTerms());
        r.setOrderTotalAmount(d.getOrderTotalAmount());
        r.setVendorAccount(d.getVendorAccount());
        r.setPurchaseOrderRef(d.getPurchaseOrderRef());
        r.setWarehouseAddress(d.getWarehouseAddress());
        r.setTransportationService(d.getTransportationService());
        r.setOrderLines(null); // keep the stored lines
        return r;
    }

    private static CreateTicketRequest requestFrom(Ticket t) {
        CreateTicketRequest r = new CreateTicketRequest();
        r.setTitle(t.getTitle());
        r.setDescription(t.getDescription());
        r.setType(t.getType());
        r.setCategoryId(t.getCategoryId());
        r.setPartnerId(t.getPartnerId());
        if (t.getRelatedEntity() != null && t.getRelatedEntity().isPresent()) {
            r.setRelatedEntityType(t.getRelatedEntity().getRelatedEntityType());
            r.setRelatedEntityId(t.getRelatedEntity().getRelatedEntityId());
        }
        r.setAssignedToUserId(t.getAssignedToUserId());
        r.setStatus(t.getStatus());
        r.setPriority(t.getPriority());
        r.setDeadline(t.getDeadline());
        r.setResolution(t.getResolution());
        return r;
    }

    private static int size(Integer limit) {
        return limit == null || limit < 1 ? 25 : Math.min(limit, MAX_ROWS);
    }

    private static String enumName(Enum<?> e) {
        return e == null ? null : e.name();
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String field) {
        try {
            return Enum.valueOf(type, value.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new McpCaller.McpToolException(field + " must be one of " + java.util.Arrays.toString(type.getEnumConstants()));
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String blankToNull(String value) {
        return blank(value) ? null : value.strip();
    }

    private static String required(String value, String field) {
        if (blank(value)) throw new McpCaller.McpToolException(field + " is required");
        return value.strip();
    }

    private static LocalDate date(String value, String field) {
        if (blank(value)) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
            throw new McpCaller.McpToolException(field + " must be a date, YYYY-MM-DD");
        }
    }

    private static UUID optionalUuid(String value, String field) {
        return blank(value) ? null : uuid(value, field);
    }

    private static UUID uuid(String value, String field) {
        try {
            return UUID.fromString(value == null ? "" : value.strip());
        } catch (IllegalArgumentException e) {
            throw new McpCaller.McpToolException(field + " must be an id");
        }
    }
}
