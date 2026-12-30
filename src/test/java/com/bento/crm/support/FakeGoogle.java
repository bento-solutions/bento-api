package com.bento.crm.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * A stand-in for Google's OAuth and Calendar endpoints, so the tests exercise the backend's real client (form posts,
 * bearer tokens, query parameters, sync tokens, error shapes) without Google. One calendar, kept in memory; a test
 * resets it first. Changes "made in Google" are scripted with {@link #remoteSave} and {@link #remoteCancel}.
 */
public final class FakeGoogle {

    public static final String CLIENT_ID = "test-client-id.apps.googleusercontent.com";
    public static final String CLIENT_SECRET = "test-client-secret";
    public static final String TOKEN_KEY = "test-calendar-token-key-0123456789abcdef";
    public static final String GOOD_CODE = "good-code";
    public static final String REFRESH_TOKEN = "refresh-token-in-clear";
    public static final String MAILBOX = "contact@example.test";

    public record Request(String method, String path, Map<String, String> query, JsonNode body) {
    }

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final Map<String, ObjectNode> events = new LinkedHashMap<>();
    /** Every change in order; a sync token is a position in it. */
    private final List<String> changes = new ArrayList<>();
    private int sequence;
    private int accessTokens;
    private boolean accessWithdrawn;
    private boolean syncTokensExpired;
    private int failWrites;

    public FakeGoogle() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public synchronized void reset() {
        requests.clear();
        events.clear();
        changes.clear();
        accessWithdrawn = false;
        syncTokensExpired = false;
        failWrites = 0;
    }

    public List<Request> requests() {
        return requests;
    }

    /** Calendar writes (insert, patch, delete) received so far. */
    public List<Request> writes() {
        return requests.stream().filter(r -> r.path().startsWith("/calendar/") && !r.method().equals("GET")).toList();
    }

    public synchronized ObjectNode event(String id) {
        return events.get(id);
    }

    public synchronized List<ObjectNode> liveEvents() {
        return events.values().stream().filter(e -> !"cancelled".equals(e.path("status").asText())).toList();
    }

    /** The mailbox's owner took Bento's access away: refreshing the token now fails for good. */
    public synchronized void withdrawAccess() {
        accessWithdrawn = true;
    }

    /** Google forgot its sync tokens: the next incremental read answers 410 once. */
    public synchronized void expireSyncTokens() {
        syncTokensExpired = true;
    }

    /** The next {@code n} calendar writes answer 503. */
    public synchronized void failNextWrites(int n) {
        failWrites = n;
    }

    /** Someone creates or changes an event in Google Calendar itself. Returns its id. */
    public synchronized String remoteSave(String id, String summary, String startDateTime, String endDateTime, Instant updated,
                                          String... attendees) {
        ObjectNode e = id == null ? json.createObjectNode() : events.get(id);
        if (id == null) {
            id = "remote" + (++sequence);
            e.put("id", id);
            e.put("htmlLink", "https://calendar.example.test/event?eid=" + id);
        }
        e.put("status", "confirmed");
        e.put("summary", summary);
        e.set("start", json.createObjectNode().put("dateTime", startDateTime).put("timeZone", "Africa/Casablanca"));
        e.set("end", json.createObjectNode().put("dateTime", endDateTime).put("timeZone", "Africa/Casablanca"));
        ArrayNode list = e.putArray("attendees");
        for (String a : attendees) list.addObject().put("email", a).put("responseStatus", "accepted");
        touch(e, updated);
        events.put(id, e);
        return id;
    }

    public synchronized void remoteCancel(String id) {
        ObjectNode e = events.get(id);
        e.put("status", "cancelled");
        touch(e, Instant.now());
    }

    private void touch(ObjectNode e, Instant updated) {
        e.put("etag", "\"etag-" + (++sequence) + "\"");
        e.put("updated", updated.toString());
        changes.add(e.get("id").asText());
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            Map<String, String> query = params(exchange.getRequestURI().getRawQuery());
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean form = path.equals("/token") || path.equals("/revoke");
            JsonNode body = form ? json.valueToTree(params(raw)) : raw.isEmpty() ? json.createObjectNode() : json.readTree(raw);
            requests.add(new Request(method, path, query, body));

            if (path.equals("/token")) {
                token(exchange, body);
            } else if (path.equals("/revoke")) {
                respond(exchange, 200, "{}");
            } else if (path.startsWith("/calendar/calendars/primary/events")) {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if (auth == null || !auth.startsWith("Bearer access-")) {
                    respond(exchange, 401, "{\"error\":{\"code\":401,\"message\":\"Invalid Credentials\",\"errors\":[{\"reason\":\"authError\"}]}}");
                    return;
                }
                String id = path.length() > "/calendar/calendars/primary/events".length()
                        ? path.substring("/calendar/calendars/primary/events/".length()) : null;
                calendar(exchange, method, id, query, body);
            } else {
                respond(exchange, 404, "{}");
            }
        }
    }

    private void token(HttpExchange exchange, JsonNode form) throws IOException {
        if (!CLIENT_ID.equals(form.path("client_id").asText()) || !CLIENT_SECRET.equals(form.path("client_secret").asText())) {
            respond(exchange, 401, "{\"error\":\"invalid_client\",\"error_description\":\"Unauthorized\"}");
            return;
        }
        ObjectNode out = json.createObjectNode();
        // A short life, so every sync refreshes the access token.
        out.put("access_token", "access-" + (++accessTokens)).put("expires_in", 30).put("token_type", "Bearer");
        if ("authorization_code".equals(form.path("grant_type").asText())) {
            if (!GOOD_CODE.equals(form.path("code").asText())) {
                respond(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"Bad Request\"}");
                return;
            }
            String claims = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(("{\"email\":\"" + MAILBOX + "\",\"email_verified\":true}").getBytes(StandardCharsets.UTF_8));
            out.put("refresh_token", REFRESH_TOKEN).put("id_token", "e30." + claims + ".signature");
        } else if (accessWithdrawn || !REFRESH_TOKEN.equals(form.path("refresh_token").asText())) {
            respond(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"Token has been expired or revoked.\"}");
            return;
        }
        respond(exchange, 200, out.toString());
    }

    private void calendar(HttpExchange exchange, String method, String id, Map<String, String> query, JsonNode body) throws IOException {
        if (method.equals("GET")) {
            String syncToken = query.get("syncToken");
            if (syncToken != null && syncTokensExpired) {
                syncTokensExpired = false;
                respond(exchange, 410, "{\"error\":{\"code\":410,\"message\":\"Sync token is no longer valid\",\"errors\":[{\"reason\":\"fullSyncRequired\"}]}}");
                return;
            }
            ObjectNode out = json.createObjectNode();
            ArrayNode items = out.putArray("items");
            if (syncToken == null) {
                liveEvents().forEach(items::add);
            } else {
                List<String> since = changes.subList(Integer.parseInt(syncToken.substring(1)), changes.size());
                since.stream().distinct().forEach(changed -> items.add(events.get(changed)));
            }
            out.put("nextSyncToken", "s" + changes.size());
            respond(exchange, 200, out.toString());
            return;
        }
        if (failWrites > 0) {
            failWrites--;
            respond(exchange, 503, "{\"error\":{\"code\":503,\"message\":\"Backend Error\",\"errors\":[{\"reason\":\"backendError\"}]}}");
            return;
        }
        if (method.equals("POST")) {
            ObjectNode e = (ObjectNode) body.deepCopy();
            String newId = "google" + (++sequence);
            e.put("id", newId).put("status", "confirmed").put("htmlLink", "https://calendar.example.test/event?eid=" + newId);
            events.put(newId, e);
            touch(e, Instant.now());
            respond(exchange, 200, e.toString());
            return;
        }
        ObjectNode e = events.get(id);
        if (e == null || "cancelled".equals(e.path("status").asText())) {
            respond(exchange, e == null ? 404 : 410, "{\"error\":{\"code\":410,\"message\":\"Resource has been deleted\",\"errors\":[{\"reason\":\"deleted\"}]}}");
            return;
        }
        if (method.equals("PATCH")) {
            e.setAll((ObjectNode) body);
            touch(e, Instant.now());
            respond(exchange, 200, e.toString());
        } else if (method.equals("DELETE")) {
            e.put("status", "cancelled");
            touch(e, Instant.now());
            respond(exchange, 204, "");
        } else {
            respond(exchange, 405, "{}");
        }
    }

    private static Map<String, String> params(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            out.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
                    eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        if (status == 204) {
            exchange.sendResponseHeaders(204, -1);
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
