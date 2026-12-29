package dev.xbpay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 本机演示服务。没有登录功能，因此只监听回环地址，并校验 Host 与 Content-Type 以防网页跨站调用。 */
public final class Server implements AutoCloseable {
    private static final int MAX_BODY = 64 * 1024;
    private static final System.Logger LOG = System.getLogger(Server.class.getName());
    private final App app;
    private final HttpServer http;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Thread ticker;
    private final Set<String> allowedHosts;

    public Server(App app, int port) throws IOException {
        this(app, port, System.getenv());
    }

    Server(App app, int port, Map<String, String> env) throws IOException {
        this.app = app;
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        allowedHosts = allowedHosts(port(), env);
        http.setExecutor(executor);
        http.createContext("/", this::handle);
        ticker = Thread.ofVirtual().unstarted(this::tickForever);
    }

    /** 在 GitHub Codespaces 中运行时，额外接受它为本端口分配的转发域名。 */
    private static Set<String> allowedHosts(int port, Map<String, String> env) {
        String name = env.get("CODESPACE_NAME");
        String domain = env.get("GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN");
        if (name == null || domain == null) return Set.of("127.0.0.1", "localhost");
        return Set.of("127.0.0.1", "localhost", name + "-" + port + "." + domain);
    }

    public void start() {
        http.start();
        ticker.start();
    }

    public int port() {
        return http.getAddress().getPort();
    }

    @Override
    public void close() {
        ticker.interrupt();
        http.stop(0);
        executor.close();
        app.close();
    }

    private void tickForever() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(2000);
                app.service.tick();
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "后台任务出错", e);
            }
        }
    }

    private void handle(HttpExchange x) throws IOException {
        try (x) {
            x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            x.getResponseHeaders().set("Cache-Control", "no-store");
            String host = String.valueOf(x.getRequestHeaders().getFirst("Host")).replaceFirst(":\\d+$", "");
            if (!allowedHosts.contains(host)) {
                json(x, 403, Map.of("error", "拒绝访问"));
                return;
            }
            String path = x.getRequestURI().getPath();
            try {
                if (x.getRequestMethod().equals("GET")) get(x, path);
                else if (x.getRequestMethod().equals("POST")) post(x, path);
                else json(x, 405, Map.of("error", "不支持的方法"));
            } catch (AppException e) {
                json(x, 400, Map.of("error", e.getMessage()));
            } catch (JsonProcessingException e) {
                json(x, 400, Map.of("error", e.getCause() instanceof AppException a ? a.getMessage() : "请求格式不正确"));
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "请求处理失败", e);
                json(x, 500, Map.of("error", "系统内部错误"));
            }
        }
    }

    private void get(HttpExchange x, String path) throws IOException {
        if (path.equals("/")) {
            x.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'");
            send(x, 200, "text/html; charset=utf-8", Db.resource("/web/index.html"));
        } else if (path.equals("/api/state")) {
            Map<String, Object> state = new LinkedHashMap<>(app.service.state());
            Map<String, String> pending = new LinkedHashMap<>();
            app.channels.forEach((id, c) -> {
                if (c.nextFault() != SimulatedChannel.Fault.NONE) pending.put(id, c.nextFault().label);
            });
            state.put("pendingFaults", pending);
            Map<String, String> faults = new LinkedHashMap<>();
            for (var f : SimulatedChannel.Fault.values()) faults.put(f.name(), f.label);
            state.put("faults", faults);
            json(x, 200, state);
        } else if (path.startsWith("/api/payments/")) {
            json(x, 200, app.service.detail(path.substring("/api/payments/".length())));
        } else {
            json(x, 404, Map.of("error", "不存在"));
        }
    }

    private void post(HttpExchange x, String path) throws IOException {
        String type = x.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.toLowerCase().startsWith("application/json")) {
            json(x, 415, Map.of("error", "仅接受 JSON"));
            return;
        }
        byte[] body = x.getRequestBody().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            json(x, 413, Map.of("error", "请求过大"));
            return;
        }
        JsonNode in = PaymentService.JSON.readTree(body);
        if (!in.isObject()) throw new AppException("请求格式不正确");
        Object out = switch (path) {
            case "/api/quote" -> app.service.quote(PaymentService.JSON.treeToValue(in, PaymentRequest.class));
            case "/api/pay" -> Map.of("id", app.service.submit(text(in, "quoteId"), text(in, "channel"), "张三"));
            case "/api/review" -> {
                app.service.review(text(in, "id"), flag(in, "approve"), "李四");
                yield Map.of("ok", true);
            }
            case "/api/decide" -> {
                app.service.decide(text(in, "id"), flag(in, "accept"));
                yield Map.of("ok", true);
            }
            case "/api/fault" -> {
                app.channel(text(in, "channel")).inject(fault(text(in, "fault")));
                yield Map.of("ok", true);
            }
            case "/api/advance" -> {
                app.clock.advance(in.path("seconds").asLong());
                app.service.tick();
                yield Map.of("ok", true);
            }
            case "/api/reconcile" -> app.service.reconcile(app.clock.now() - 86400, app.clock.now() + 1);
            default -> null;
        };
        if (out == null) json(x, 404, Map.of("error", "不存在"));
        else json(x, 200, out);
    }

    private static String text(JsonNode in, String field) {
        if (!in.path(field).isTextual()) throw new AppException("缺少参数 " + field);
        return in.get(field).textValue();
    }

    private static boolean flag(JsonNode in, String field) {
        if (!in.path(field).isBoolean()) throw new AppException("缺少参数 " + field);
        return in.get(field).booleanValue();
    }

    private static SimulatedChannel.Fault fault(String name) {
        try {
            return SimulatedChannel.Fault.valueOf(name);
        } catch (IllegalArgumentException e) {
            throw new AppException("未知的故障类型");
        }
    }

    private static void json(HttpExchange x, int status, Object body) throws IOException {
        send(x, status, "application/json; charset=utf-8", PaymentService.JSON.writeValueAsString(body));
    }

    private static void send(HttpExchange x, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }
}
