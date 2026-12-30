package com.bento.crm.calendar;

import com.bento.crm.calendar.CalendarDtos.ConnectCallback;
import com.bento.crm.calendar.CalendarDtos.ConnectUrl;
import com.bento.crm.calendar.CalendarDtos.Event;
import com.bento.crm.calendar.CalendarDtos.EventRequest;
import com.bento.crm.calendar.CalendarDtos.FeedItem;
import com.bento.crm.calendar.CalendarDtos.GoogleStatus;
import com.bento.crm.common.context.TenantContext;
import com.bento.crm.common.security.CurrentUser;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The calendar: the organization's events (kept in step with a Google calendar when one is connected), and the dated
 * items of the other modules, read-only.
 */
@RestController
@RequestMapping("/calendar")
@RequiredArgsConstructor
@Tag(name = "Calendar")
public class CalendarController {

    private static final String READ = "hasAuthority('CALENDAR_READ')";
    private static final String WRITE = "hasAuthority('CALENDAR_WRITE')";
    private static final String ADMIN = "hasAuthority('ADMIN_ACCESS')";

    private final CalendarEventService events;
    private final CalendarFeedService feed;
    private final GoogleSyncService google;

    @GetMapping("/events")
    @PreAuthorize(READ)
    public List<Event> events(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                              @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        range(from, to);
        return events.list(from, to);
    }

    @GetMapping("/events/{id}")
    @PreAuthorize(READ)
    public Event event(@PathVariable UUID id) {
        return events.get(id);
    }

    @PostMapping("/events")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.CREATED)
    public Event create(@RequestBody EventRequest r) {
        Event saved = events.create(r);
        google.pushNow(TenantContext.getCurrentOrganizationId(), saved.id());
        return events.get(saved.id());
    }

    @PutMapping("/events/{id}")
    @PreAuthorize(WRITE)
    public Event update(@PathVariable UUID id, @RequestBody EventRequest r) {
        events.update(id, r);
        google.pushNow(TenantContext.getCurrentOrganizationId(), id);
        return events.get(id);
    }

    @DeleteMapping("/events/{id}")
    @PreAuthorize(WRITE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        events.delete(id);
        google.pushNow(TenantContext.getCurrentOrganizationId(), id);
    }

    /** Tasks, projects, tax deadlines, leave and invoice due dates in the range, as far as the caller may read each. */
    @GetMapping("/feed")
    @PreAuthorize(READ)
    public List<FeedItem> feed(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                               @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        range(from, to);
        return feed.feed(from, to);
    }

    @GetMapping("/google")
    @PreAuthorize(READ)
    public GoogleStatus google() {
        return google.status(TenantContext.getCurrentOrganizationId());
    }

    @GetMapping("/google/connect-url")
    @PreAuthorize(ADMIN)
    public ConnectUrl connectUrl() {
        return new ConnectUrl(google.connectUrl(TenantContext.getCurrentOrganizationId(), CurrentUser.idOrNull()));
    }

    @PostMapping("/google/callback")
    @PreAuthorize(ADMIN)
    public GoogleStatus callback(@RequestBody ConnectCallback r) {
        return google.connect(TenantContext.getCurrentOrganizationId(), CurrentUser.idOrNull(), r.code(), r.state());
    }

    @DeleteMapping("/google")
    @PreAuthorize(ADMIN)
    public GoogleStatus disconnect() {
        return google.disconnect(TenantContext.getCurrentOrganizationId());
    }

    @PostMapping("/google/sync")
    @PreAuthorize(WRITE)
    public GoogleStatus sync() {
        UUID org = TenantContext.getCurrentOrganizationId();
        google.sync(org);
        return google.status(org);
    }

    private static void range(LocalDate from, LocalDate to) {
        if (to.isBefore(from) || to.isAfter(from.plusYears(1))) {
            throw new IllegalArgumentException("Choose a range of up to one year");
        }
    }
}
