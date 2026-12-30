package com.bento.crm.calendar;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Google's OAuth and Calendar endpoints over plain HTTPS (no Google library). Only what the calendar needs: the
 * consent page, exchanging and refreshing tokens, revoking one, and listing, creating, changing and deleting events.
 */
@Component
public class GoogleCalendarClient {

    /** Events of the calendar, the e-mail address of the account (to show which mailbox is connected). */
    static final String SCOPES = "https://www.googleapis.com/auth/calendar.events openid email";

    private final GoogleCalendarProperties properties;
    private final ObjectMapper mapper;
    private final RestClient http;

    public GoogleCalendarClient(GoogleCalendarProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        // The JDK client, because the default one cannot send PATCH.
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(Duration.ofSeconds(30));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /** What Google answers when it gives tokens. {@code refreshToken} and {@code email} are absent on a refresh. */
    public record Tokens(String accessToken, String refreshToken, long expiresIn, String email) {}

    /** One page of events. {@code nextSyncToken} comes with the last page only. */
    public record Page(List<JsonNode> items, String nextPageToken, String nextSyncToken) {}

    /** A refusal from Google, with its HTTP status (0: Google could not be reached) and its error word when it gave one. */
    public static class GoogleException extends RuntimeException {
        private final int status;
        private final String code;

        public GoogleException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }
        public String code() { return code; }
        /** The event is no longer on Google. */
        public boolean gone() { return status == 404 || status == 410; }
    }

    /** The consent page: offline access so a refresh token comes back, and consent asked again so it always does. */
    public String consentUrl(String state) {
        return UriComponentsBuilder.fromUriString(properties.getAuthUrl())
                .queryParam("client_id", properties.getClientId())
                .queryParam("redirect_uri", properties.getRedirectUri())
                .queryParam("response_type", "code")
                .queryParam("scope", SCOPES)
                .queryParam("access_type", "offline")
                .queryParam("prompt", "consent")
                .queryParam("state", state)
                .build().encode().toUriString();
    }

    public Tokens exchange(String code) {
        MultiValueMap<String, String> form = credentials();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", properties.getRedirectUri());
        return tokens(form);
    }

    public Tokens refresh(String refreshToken) {
        MultiValueMap<String, String> form = credentials();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", refreshToken);
        return tokens(form);
    }

    /** Best effort: the account stays disconnected in Bento whether or not Google answers. */
    public void revoke(String token) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("token", token);
        call(() -> http.post().uri(properties.getRevokeUrl()).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .retrieve().toBodilessEntity());
    }

    /**
     * @param syncToken what the previous run ended with; null for a first run, which then reads from {@code timeMin}
     */
    public Page list(String accessToken, String calendarId, String syncToken, String pageToken, Instant timeMin) {
        UriComponentsBuilder uri = events(calendarId, null).queryParam("singleEvents", "true").queryParam("showDeleted", "true")
                .queryParam("maxResults", "250");
        if (syncToken != null) uri.queryParam("syncToken", syncToken);
        else if (timeMin != null) uri.queryParam("timeMin", timeMin.toString());
        if (pageToken != null) uri.queryParam("pageToken", pageToken);
        URI target = uri.build().encode().toUri();
        JsonNode body = call(() -> http.get().uri(target).header("Authorization", "Bearer " + accessToken).retrieve().body(JsonNode.class));
        List<JsonNode> items = new ArrayList<>();
        if (body != null) body.path("items").forEach(items::add);
        return new Page(items, text(body, "nextPageToken"), text(body, "nextSyncToken"));
    }

    /** Creates the event; guests receive Google's invitation. */
    public JsonNode insert(String accessToken, String calendarId, Map<String, Object> event) {
        URI target = events(calendarId, null).queryParam("sendUpdates", "all").build().encode().toUri();
        return call(() -> http.post().uri(target).header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON).body(event).retrieve().body(JsonNode.class));
    }

    /** Changes the event; guests receive Google's update. */
    public JsonNode patch(String accessToken, String calendarId, String eventId, Map<String, Object> event) {
        URI target = events(calendarId, eventId).queryParam("sendUpdates", "all").build().encode().toUri();
        return call(() -> http.patch().uri(target).header("Authorization", "Bearer " + accessToken)
                .contentType(MediaType.APPLICATION_JSON).body(event).retrieve().body(JsonNode.class));
    }

    /** Deletes the event; guests receive Google's cancellation. */
    public void delete(String accessToken, String calendarId, String eventId) {
        URI target = events(calendarId, eventId).queryParam("sendUpdates", "all").build().encode().toUri();
        call(() -> http.delete().uri(target).header("Authorization", "Bearer " + accessToken).retrieve().toBodilessEntity());
    }

    private UriComponentsBuilder events(String calendarId, String eventId) {
        UriComponentsBuilder uri = UriComponentsBuilder.fromUriString(properties.getApiUrl()).pathSegment("calendars", calendarId, "events");
        return eventId == null ? uri : uri.pathSegment(eventId);
    }

    private MultiValueMap<String, String> credentials() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", properties.getClientId());
        form.add("client_secret", properties.getClientSecret());
        return form;
    }

    private Tokens tokens(MultiValueMap<String, String> form) {
        JsonNode body = call(() -> http.post().uri(properties.getTokenUrl()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form).retrieve().body(JsonNode.class));
        String access = text(body, "access_token");
        if (access == null) throw new GoogleException(502, "no_access_token", "Google did not return an access token");
        return new Tokens(access, text(body, "refresh_token"), body.path("expires_in").asLong(3600), emailOf(text(body, "id_token")));
    }

    /** The e-mail claim of an ID token received straight from Google's token endpoint (so its signature is not checked again). */
    private String emailOf(String idToken) {
        if (idToken == null) return null;
        String[] parts = idToken.split("\\.");
        if (parts.length < 2) return null;
        try {
            return text(mapper.readTree(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)), "email");
        } catch (Exception e) {
            return null;
        }
    }

    private <T> T call(Supplier<T> request) {
        try {
            return request.get();
        } catch (RestClientResponseException e) {
            String code = null;
            String message = "Google answered " + e.getStatusCode().value();
            try {
                JsonNode json = mapper.readTree(e.getResponseBodyAsString());
                JsonNode error = json.path("error");
                if (error.isTextual()) {
                    // OAuth endpoints: {"error": "invalid_grant", "error_description": "..."}
                    code = error.asText();
                    message = json.path("error_description").asText(code);
                } else if (error.isObject()) {
                    // Calendar API: {"error": {"code": 403, "message": "...", "errors": [{"reason": "..."}]}}
                    code = error.path("errors").path(0).path("reason").asText(null);
                    message = error.path("message").asText(message);
                }
            } catch (Exception ignored) {
                // Not JSON: the HTTP status says enough.
            }
            throw new GoogleException(e.getStatusCode().value(), code, message);
        } catch (ResourceAccessException e) {
            throw new GoogleException(0, "unreachable", "Google could not be reached");
        }
    }

    private static String text(JsonNode node, String field) {
        return node == null || !node.hasNonNull(field) ? null : node.get(field).asText();
    }
}
