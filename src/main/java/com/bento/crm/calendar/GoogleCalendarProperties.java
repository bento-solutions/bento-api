package com.bento.crm.calendar;

import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The Google Cloud OAuth client the calendar connects mailboxes with, and the key the refresh tokens are encrypted
 * with. All of it comes from the environment; with the client id, the client secret or the key missing, the Google part
 * is off and the calendar works on Bento's own data.
 */
@Component
@Getter
public class GoogleCalendarProperties {

    @Value("${app.calendar.google.client-id:}")
    private String clientId;

    @Value("${app.calendar.google.client-secret:}")
    private String clientSecret;

    /** Where Google sends the person back: the calendar page of the front end. Must be listed on the OAuth client. */
    @Value("${app.calendar.google.redirect-uri:}")
    private String redirectUri;

    /** Any secret of 32 characters or more; the AES key is derived from it. */
    @Value("${app.calendar.google.token-key:}")
    private String tokenKey;

    @Value("${app.calendar.google.auth-url:https://accounts.google.com/o/oauth2/v2/auth}")
    private String authUrl;

    @Value("${app.calendar.google.token-url:https://oauth2.googleapis.com/token}")
    private String tokenUrl;

    @Value("${app.calendar.google.revoke-url:https://oauth2.googleapis.com/revoke}")
    private String revokeUrl;

    @Value("${app.calendar.google.api-url:https://www.googleapis.com/calendar/v3}")
    private String apiUrl;

    @Value("${app.calendar.time-zone:Africa/Casablanca}")
    private String timeZone;

    public boolean isConfigured() {
        return notBlank(clientId) && notBlank(clientSecret) && notBlank(redirectUri) && tokenKey != null && tokenKey.length() >= 32;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
