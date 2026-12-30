package com.bento.crm.calendar;

import com.bento.crm.common.model.RelatedEntityType;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class CalendarDtos {

    private CalendarDtos() {}

    /** Someone invited to an event. {@code response} is what Google reports: needsAction, accepted, declined, tentative. */
    public record Guest(String email, String name, String response) {}

    /**
     * An event as the calendar shows it. A timed event has {@code start} and {@code end}; an all-day event has
     * {@code startDate} and {@code endDate} (both included) as well.
     *
     * @param sync LOCAL (no Google account, or not sent), SYNCED, PENDING (waiting to be sent) or ERROR (Google refused it)
     */
    public record Event(UUID id, String title, String description, String location, boolean allDay, Instant start, Instant end,
                        LocalDate startDate, LocalDate endDate, String timeZone, List<Guest> guests,
                        RelatedEntityType relatedEntityType, UUID relatedEntityId, String relatedName, String origin,
                        String googleLink, String sync, String syncError, UUID createdBy, Instant updatedAt) {}

    /**
     * What a person types. Timed: {@code start} and {@code end} with their offset. All day: {@code startDate} and
     * {@code endDate} (the last day, included; absent means one day).
     */
    public record EventRequest(String title, String description, String location, Boolean allDay, OffsetDateTime start,
                               OffsetDateTime end, LocalDate startDate, LocalDate endDate, String timeZone,
                               List<Guest> guests, RelatedEntityType relatedEntityType, UUID relatedEntityId) {}

    /**
     * Something with a date that lives elsewhere in Bento, shown read-only.
     *
     * @param source TASK, MISSION, TAX, LEAVE, SICK_LEAVE, INVOICE (a customer invoice due) or BILL (a supplier bill due)
     * @param kind   the tax declaration, the leave type's name or the task's priority, when there is one
     * @param person the employee on leave or the person the task or mission is assigned to
     */
    public record FeedItem(String source, UUID id, String title, String kind, LocalDate start, LocalDate end, String status,
                           UUID partnerId, String partnerName, String person, BigDecimal amount) {}

    /**
     * The Google side of the calendar.
     *
     * @param configured whether this server has Google credentials at all
     * @param status     NONE, CONNECTED, NEEDS_RECONNECT or DISCONNECTED
     * @param pending    events still waiting to reach Google
     */
    public record GoogleStatus(boolean configured, String status, String email, Instant connectedAt, Instant lastSyncAt,
                               Boolean lastSyncOk, String lastSyncError, int pending) {}

    public record ConnectUrl(String url) {}

    public record ConnectCallback(String code, String state) {}
}
