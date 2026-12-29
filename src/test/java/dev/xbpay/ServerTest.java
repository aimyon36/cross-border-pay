package dev.xbpay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServerTest {
    private static final String REQUEST = """
            {"customer":"C001","creditorName":"GLOBAL PARTS PTE LTD","creditorAccount":"0123456789","creditorBic":"DEMOSGSG","country":"SG",
             "town":"Singapore","street":"","currency":"SGD","equivalentCny":100000,"purpose":"GDDS","remittance":"INV 1","preference":"BALANCED"}""";
    private Server server;
    private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    @BeforeEach
    void start() throws IOException {
        server = new Server(new App(SimClock.fixed(Fixtures.WEEKDAY)), 0);
        server.start();
    }

    @AfterEach
    void stop() {
        client.close();
        server.close();
    }

    private HttpResponse<String> call(String path, String body, String type) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path));
        if (body != null) b.POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", type);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(String path, String body) throws Exception {
        var r = call(path, body, "application/json");
        assertEquals(200, r.statusCode(), r.body());
        return PaymentService.JSON.readTree(r.body());
    }

    @Test
    void fullFlow() throws Exception {
        JsonNode q = ok("/api/quote", REQUEST);
        assertEquals("18348.62", q.get("target").decimalValue().toPlainString());
        String pay = "{\"quoteId\":\"%s\",\"channel\":\"LOCAL_PARTNER\"}".formatted(q.get("id").textValue());
        String id = ok("/api/pay", pay).get("id").textValue();
        assertEquals(id, ok("/api/pay", pay).get("id").textValue());
        ok("/api/advance", "{\"seconds\":1800}");
        JsonNode state = ok("/api/state", null);
        assertEquals("SETTLED", state.at("/payments/0/status").textValue());
        assertTrue(state.get("balanced").booleanValue());
        assertEquals("SETTLED", ok("/api/payments/" + id, null).at("/attempts/0/status").textValue());
        assertEquals(1, ok("/api/reconcile", "{}").get("matched").intValue());
        assertTrue(call("/", null, null).body().contains("<!doctype html>"));
    }

    @Test
    void badRequestsAreExplained() throws Exception {
        assertTrue(call("/api/quote", REQUEST.replace("GLOBAL PARTS PTE LTD", "供应商"), "application/json").body().contains("英文或拼音"));
        for (String body : new String[] {"", "[]", "{", "{\"bogus\":1}", REQUEST.replace("BALANCED", "NOPE"), REQUEST.replace("C001", "NOBODY")}) {
            assertEquals(400, call("/api/quote", body, "application/json").statusCode(), body);
        }
        assertEquals(400, call("/api/advance", "{\"seconds\":-5}", "application/json").statusCode());
        assertEquals(400, call("/api/fault", "{\"channel\":\"CIPS\",\"fault\":\"X\"}", "application/json").statusCode());
        assertEquals(413, call("/api/quote", " ".repeat(70000), "application/json").statusCode());
        assertEquals(404, call("/api/none", null, null).statusCode());
    }

    @Test
    void crossSiteRequestsAreRefused() throws Exception {
        assertEquals(415, call("/api/advance", "{\"seconds\":5}", "text/plain").statusCode());
        assertEquals(403, statusForHost(server, "evil.example"));
        assertEquals(403, statusForHost(server, "demo-" + server.port() + ".app.github.dev"));
        assertEquals(200, statusForHost(server, "localhost:" + server.port()));
    }

    @Test
    void acceptsOnlyItsOwnCodespacesDomain() throws Exception {
        var env = java.util.Map.of("CODESPACE_NAME", "demo", "GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN", "app.github.dev");
        try (Server s = new Server(new App(SimClock.fixed(Fixtures.WEEKDAY)), 0, env)) {
            s.start();
            assertEquals(200, statusForHost(s, "demo-" + s.port() + ".app.github.dev"));
            assertEquals(200, statusForHost(s, "localhost:" + s.port()));
            assertEquals(403, statusForHost(s, "other-" + s.port() + ".app.github.dev"));
        }
    }

    private static int statusForHost(Server target, String host) throws IOException {
        try (Socket s = new Socket("127.0.0.1", target.port())) {
            s.getOutputStream().write(("GET /api/state HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            return Integer.parseInt(new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8).split(" ")[1]);
        }
    }
}
