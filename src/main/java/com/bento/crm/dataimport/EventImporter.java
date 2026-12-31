package com.bento.crm.dataimport;

import com.bento.crm.calendar.CalendarDtos.EventRequest;
import com.bento.crm.calendar.CalendarEventService;
import com.bento.crm.calendar.GoogleCalendarProperties;
import com.bento.crm.common.exception.ResourceNotFoundException;
import com.bento.crm.common.model.RelatedEntityType;
import com.bento.crm.common.security.CurrentUser;
import com.bento.crm.dataimport.ImportColumn.Kind;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Calendar events, created as {@code POST /calendar/events} creates them. A line with no start time is an all-day
 * event. The file has no guests column: an import must not send invitations to a whole address book.
 */
@Component
@RequiredArgsConstructor
class EventImporter implements EntityImporter {

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("title", true, 300, "Title", "Titre", "العنوان", "event", "événement", "subject", "objet", "name", "nom"),
            ImportColumn.of("startDate", Kind.DATE, true, "Start date", "Date de début", "تاريخ البداية", "date", "start", "début", "du"),
            ImportColumn.of("startTime", Kind.TIME, false, "Start time", "Heure de début", "وقت البداية", "time", "heure", "start hour"),
            ImportColumn.of("endDate", Kind.DATE, false, "End date", "Date de fin", "تاريخ النهاية", "end", "fin", "au"),
            ImportColumn.of("endTime", Kind.TIME, false, "End time", "Heure de fin", "وقت النهاية", "end hour"),
            ImportColumn.text("location", false, 500, "Location", "Lieu", "المكان", "place", "adresse", "address", "where"),
            ImportColumn.text("description", false, 8000, "Description", "Description", "الوصف", "details", "détails", "notes"),
            ImportColumn.of("company", Kind.COMPANY, false, "Company", "Société", "الشركة", "client", "customer", "partner",
                    "partenaire"));

    private final CalendarEventService events;
    private final GoogleCalendarProperties properties;

    @Override
    public String entity() {
        return "EVENTS";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public List<List<String>> examples() {
        return List.of(
                List.of("Réunion de chantier", "15/01/2027", "10:00", "15/01/2027", "11:30", "Agadir", "Point d'avancement", ""),
                List.of("Salon du bâtiment", "20/01/2027", "", "22/01/2027", "", "Casablanca", "", ""));
    }

    @Override
    public boolean mayImport() {
        return CurrentUser.hasAuthority("CALENDAR_WRITE");
    }

    /** Deleting an event by hand asks for the same permission as creating one. */
    @Override
    public boolean mayUndo() {
        return CurrentUser.hasAuthority("CALENDAR_WRITE");
    }

    @Override
    public Prepared prepare(ImportRow row, ImportContext ctx) {
        String title = row.text("title");
        LocalDate startDate = row.date("startDate");
        LocalTime startTime = row.time("startTime");
        LocalDate endDate = row.date("endDate");
        LocalTime endTime = row.time("endTime");
        String location = row.text("location");
        String description = row.text("description");
        UUID partnerId = row.company("company");
        if (startTime == null && endTime != null && row.problems().isEmpty()) row.problem("endTimeAlone");
        if (!row.problems().isEmpty()) return null;

        ZoneId zone = zone();
        RelatedEntityType type = partnerId == null ? null : RelatedEntityType.PARTNER;
        EventRequest request;
        Instant startsAt;
        if (startTime == null) {
            LocalDate last = endDate == null ? startDate : endDate;
            if (last.isBefore(startDate)) {
                row.problem("endBeforeStart");
                return null;
            }
            startsAt = startDate.atStartOfDay(zone).toInstant();
            request = new EventRequest(title, description, location, true, null, null, startDate, last, zone.getId(), null, type, partnerId);
        } else {
            OffsetDateTime start = startDate.atTime(startTime).atZone(zone).toOffsetDateTime();
            // With no end written, a meeting lasts one hour.
            OffsetDateTime end = endTime == null && endDate == null ? start.plusHours(1)
                    : (endDate == null ? startDate : endDate).atTime(endTime == null ? startTime : endTime).atZone(zone).toOffsetDateTime();
            if (end.isBefore(start)) {
                row.problem("endBeforeStart");
                return null;
            }
            startsAt = start.toInstant();
            request = new EventRequest(title, description, location, false, start, end, null, null, zone.getId(), null, type, partnerId);
        }

        // The same event: same title at the same moment.
        Boolean exists = ctx.jdbc().queryForObject("""
                SELECT EXISTS (SELECT 1 FROM calendar_event WHERE organization_id = ? AND deleted_at IS NULL
                    AND lower(title) = lower(?) AND starts_at = ? AND all_day = ?)
                """, Boolean.class, ctx.organizationId(), title, Timestamp.from(startsAt), startTime == null);
        return new Prepared(ImportColumn.norm(title) + "|" + startsAt + "|" + (startTime == null), Boolean.TRUE.equals(exists), request);
    }

    private ZoneId zone() {
        try {
            return ZoneId.of(properties.getTimeZone());
        } catch (DateTimeException | NullPointerException e) {
            return ZoneId.of("Africa/Casablanca");
        }
    }

    @Override
    public UUID create(Object request) {
        return events.create((EventRequest) request).id();
    }

    @Override
    public Undone undo(UUID id) {
        try {
            events.delete(id);
        } catch (ResourceNotFoundException e) {
            return Undone.GONE;
        }
        return Undone.REMOVED;
    }
}
