package APIs.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The API that our API tests call. It runs inside the test process on a free local port, so the tests need no network and
 * no third-party service. It keeps its data in memory and starts empty.
 * <pre>
 * POST   /auth                {username, password}   200 token | 401
 * GET    /booking             ?firstname= &amp; lastname=   200 list of ids
 * POST   /booking             booking                200 bookingid + booking | 400
 * GET    /booking/{id}                               200 | 404
 * PUT    /booking/{id}        booking, token cookie  200 | 400 | 403 | 404
 * DELETE /booking/{id}        token cookie           200 | 403 | 404
 * POST   /users               user                   201 user + token | 400
 * POST   /users/login         {email, password}      200 user + token | 401
 * GET    /contacts            bearer token           200 list | 401
 * POST   /contacts            contact, bearer token  201 | 400 | 401
 * GET    /contacts/{id}       bearer token           200 | 401 | 404
 * PUT    /contacts/{id}       contact, bearer token  200 | 400 | 401 | 404
 * DELETE /contacts/{id}       bearer token           200 text | 401 | 404
 * </pre>
 */
public final class LocalApiServer implements AutoCloseable {

    /** The administrator of the booking API. */
    public static final String ADMIN = "admin", ADMIN_PASSWORD = "local-admin-password";

    private static final int MAX_LAST_NAME = 20;

    private record User(String id, String firstName, String lastName, String email, String password) {}
    private static final class ApiException extends RuntimeException {
        private final int status;
        private ApiException(int status, String message) { super(message); this.status = status; }
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger lastBooking = new AtomicInteger();
    private final Map<Integer, JsonObject> bookings = new ConcurrentSkipListMap<>();
    private final Map<String, Boolean> adminTokens = new ConcurrentHashMap<>();
    private final Map<String, User> usersByEmail = new ConcurrentHashMap<>();
    private final Map<String, User> usersByToken = new ConcurrentHashMap<>();
    private final Map<String, Map<String, JsonObject>> contactsByUser = new ConcurrentHashMap<>();

    private LocalApiServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
    }

    public static LocalApiServer start() {
        try {
            LocalApiServer s = new LocalApiServer();
            s.server.start();
            return s;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("The local API server could not start", e);
        }
    }

    public String baseUrl() { return "http://localhost:" + server.getAddress().getPort(); }

    @Override
    public void close() {
        server.stop(0);
        threads.close();
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            JsonElement body;
            int status = 200;
            try {
                String[] p = x.getRequestURI().getPath().replaceAll("^/+|/+$", "").split("/");
                String route = x.getRequestMethod() + " /" + p[0] + (p.length > 1 && !p[0].equals("users") ? "/{id}" : p.length > 1 ? "/" + p[1] : "");
                if (p.length > 2) throw new ApiException(404, "Not Found");
                switch (route) {
                    case "POST /auth" -> body = adminToken(json(x));
                    case "GET /booking" -> body = findBookings(x);
                    case "POST /booking" -> body = addBooking(json(x));
                    case "GET /booking/{id}" -> body = bookings.get(bookingId(p[1]));
                    case "PUT /booking/{id}" -> { requireAdmin(x); int id = bookingId(p[1]); JsonObject b = booking(json(x)); bookings.put(id, b); body = b; }
                    case "DELETE /booking/{id}" -> { requireAdmin(x); bookings.remove(bookingId(p[1])); body = message("deleted"); }
                    case "POST /users" -> { status = 201; body = addUser(json(x)); }
                    case "POST /users/login" -> body = login(json(x));
                    case "GET /contacts" -> { JsonArray all = new JsonArray(); contacts(x).values().forEach(all::add); body = all; }
                    case "POST /contacts" -> { Map<String, JsonObject> c = contacts(x); status = 201; body = saveContact(c, UUID.randomUUID().toString(), json(x)); }
                    case "GET /contacts/{id}" -> body = contact(contacts(x), p[1]);
                    case "PUT /contacts/{id}" -> { Map<String, JsonObject> c = contacts(x); contact(c, p[1]); body = saveContact(c, p[1], json(x)); }
                    case "DELETE /contacts/{id}" -> {
                        Map<String, JsonObject> c = contacts(x);
                        contact(c, p[1]);
                        c.remove(p[1]);
                        send(x, 200, "text/html; charset=utf-8", "Contact deleted");
                        return;
                    }
                    default -> throw new ApiException(404, "Not Found");
                }
            } catch (ApiException e) {
                status = e.status;
                body = message(e.getMessage());
            }
            send(x, status, "application/json; charset=utf-8", body.toString());
        }
    }

    private static void send(HttpExchange x, int status, String type, String text) throws IOException {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(status, b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    private static JsonObject message(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("message", text);
        return o;
    }

    private static JsonObject json(HttpExchange x) throws IOException {
        try (InputStream in = x.getRequestBody()) {
            return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new ApiException(400, "The body is not a JSON object");
        }
    }

    private static String text(JsonObject o, String field) {
        JsonElement v = o.get(field);
        if (v == null || !v.isJsonPrimitive() || v.getAsString().isBlank()) throw new ApiException(400, "Validation failed: " + field + " is required");
        return v.getAsString();
    }

    // ---- bookings

    private JsonObject adminToken(JsonObject in) {
        if (!ADMIN.equals(text(in, "username")) || !ADMIN_PASSWORD.equals(text(in, "password"))) throw new ApiException(401, "Bad credentials");
        String token = UUID.randomUUID().toString();
        adminTokens.put(token, true);
        JsonObject o = new JsonObject();
        o.addProperty("token", token);
        return o;
    }

    private void requireAdmin(HttpExchange x) {
        for (String header : x.getRequestHeaders().getOrDefault("Cookie", java.util.List.of()))
            for (String c : header.split(";")) if (c.strip().startsWith("token=") && adminTokens.containsKey(c.strip().substring(6))) return;
        throw new ApiException(403, "Forbidden");
    }

    private int bookingId(String id) {
        try {
            int n = Integer.parseInt(id);
            if (bookings.containsKey(n)) return n;
        } catch (NumberFormatException ignored) { }   // answered below, like an unknown number
        throw new ApiException(404, "Not Found");
    }

    private static JsonObject booking(JsonObject in) {
        text(in, "firstname");
        text(in, "lastname");
        if (!(in.get("bookingdates") instanceof JsonObject d)) throw new ApiException(400, "Validation failed: bookingdates is required");
        if (text(d, "checkin").compareTo(text(d, "checkout")) > 0) throw new ApiException(400, "Validation failed: checkout is before checkin");
        return in;
    }

    private JsonObject addBooking(JsonObject in) {
        JsonObject b = booking(in);
        int id = lastBooking.incrementAndGet();
        bookings.put(id, b);
        JsonObject o = new JsonObject();
        o.addProperty("bookingid", id);
        o.add("booking", b);
        return o;
    }

    private JsonArray findBookings(HttpExchange x) {
        Map<String, String> filter = new ConcurrentHashMap<>();
        String q = x.getRequestURI().getQuery();
        if (q != null) for (String s : q.split("&")) { String[] kv = s.split("=", 2); if (kv.length == 2) filter.put(kv[0], kv[1]); }
        JsonArray all = new JsonArray();
        bookings.forEach((id, b) -> {
            if (filter.entrySet().stream().allMatch(f -> b.has(f.getKey()) && b.get(f.getKey()).getAsString().equals(f.getValue()))) {
                JsonObject o = new JsonObject();
                o.addProperty("bookingid", id);
                all.add(o);
            }
        });
        return all;
    }

    // ---- users and contacts

    private JsonObject addUser(JsonObject in) {
        User u = new User(UUID.randomUUID().toString(), text(in, "firstName"), text(in, "lastName"), text(in, "email"), text(in, "password"));
        if (u.password.length() < 7) throw new ApiException(400, "Validation failed: password is shorter than the minimum allowed length (7)");
        if (usersByEmail.putIfAbsent(u.email, u) != null) throw new ApiException(400, "Email address is already in use");
        return session(u);
    }

    private JsonObject login(JsonObject in) {
        User u = usersByEmail.get(text(in, "email"));
        if (u == null || !u.password.equals(text(in, "password"))) throw new ApiException(401, "Incorrect email or password");
        return session(u);
    }

    private JsonObject session(User u) {
        String token = UUID.randomUUID().toString();
        usersByToken.put(token, u);
        JsonObject user = new JsonObject();
        user.addProperty("_id", u.id);
        user.addProperty("firstName", u.firstName);
        user.addProperty("lastName", u.lastName);
        user.addProperty("email", u.email);
        JsonObject o = new JsonObject();
        o.add("user", user);
        o.addProperty("token", token);
        return o;
    }

    private Map<String, JsonObject> contacts(HttpExchange x) {
        String h = x.getRequestHeaders().getFirst("Authorization");
        User u = h != null && h.startsWith("Bearer ") ? usersByToken.get(h.substring(7)) : null;
        if (u == null) throw new ApiException(401, "Please authenticate.");
        return contactsByUser.computeIfAbsent(u.id, k -> java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>()));
    }

    private static JsonObject contact(Map<String, JsonObject> contacts, String id) {
        JsonObject c = contacts.get(id);
        if (c == null) throw new ApiException(404, "Not Found");
        return c;
    }

    private static JsonObject saveContact(Map<String, JsonObject> contacts, String id, JsonObject in) {
        text(in, "firstName");
        if (text(in, "lastName").length() > MAX_LAST_NAME)
            throw new ApiException(400, "Validation failed: lastName is longer than the maximum allowed length (" + MAX_LAST_NAME + ")");
        in.addProperty("_id", id);
        contacts.put(id, in);
        return in;
    }
}
