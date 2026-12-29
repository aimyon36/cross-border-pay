package dev.xbpay;

import dev.xbpay.SimulatedChannel.Fault;
import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/** 命令行演示：五个场景走完整个流程。 */
final class Demo {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");

    private Demo() {
    }

    static void run() {
        try (App app = new App(SimClock.fixed("2026-12-29T10:00:00"))) {
            long start = app.clock.now();
            title("1. 付新加坡供应商，等值 10 万元人民币");
            PaymentRequest sg = request("GLOBAL PARTS PTE LTD", "SG", "Singapore", "SGD", null, "100000", "INV 2026-001");
            var quote = app.service.quote(sg);
            System.out.println("到账 " + quote.currency() + " " + quote.target());
            for (var r : quote.routes()) {
                System.out.println(r.eligible()
                        ? "  ✓ %s｜扣款 ¥%s｜总成本 ¥%s｜%s 到账｜评分 %.1f %s".formatted(r.name(), r.debit(), r.cost(), SimClock.at(r.arrivesAt()).format(TIME), r.score(), r.tags())
                        : "  ✗ %s｜%s".formatted(r.name(), String.join("、", r.reasons())));
            }
            String id = app.service.submit(quote.id(), quote.routes().getFirst().channel(), "张三");
            forward(app, 1800);
            show(app, id);

            title("2. 通道超时，但款其实已付出：先查询，不重发");
            app.channel("CIPS").inject(Fault.TIMEOUT_EXECUTED);
            id = pay(app, request("HK SUPPLIER LTD", "HK", "Hong Kong", "CNY", "100000", null, "INV 2026-002"), "CIPS");
            forward(app, 30);
            forward(app, 600);
            show(app, id);

            title("3. 报文迟到：先作废，再换通道");
            app.channel("CIPS").inject(Fault.TIMEOUT_LATE);
            id = pay(app, request("HK SUPPLIER LTD", "HK", "Hong Kong", "CNY", "120000", null, "INV 2026-003"), "CIPS");
            forward(app, 30);
            forward(app, 600);
            show(app, id);

            title("4. 收款人疑似命中名单：转人工复核");
            id = pay(app, request("Black Harbour Trading Co", "SG", "Singapore", "SGD", "1000", null, ""), "LOCAL_PARTNER");
            app.service.review(id, false, "李四");
            show(app, id);

            title("5. 日终对账：通道少记一笔");
            app.channel("CIPS").inject(Fault.STATEMENT_MISSING);
            pay(app, request("HK LOGISTICS LTD", "HK", "Hong Kong", "CNY", "5000", null, ""), "CIPS");
            forward(app, 600);
            var result = app.service.reconcile(start, app.clock.now() + 1);
            System.out.println("一致 " + result.matched() + " 笔，差异 " + result.differences().size() + " 笔");
            result.differences().forEach(d -> System.out.println("  ! %s｜%s｜我方 %s｜通道 %s".formatted(d.kind(), d.channel(), d.ours(), d.theirs())));
            System.out.println("账本借贷平衡：" + app.service.state().get("balanced"));
        }
    }

    private static PaymentRequest request(String name, String country, String town, String currency, String amount, String cny, String remittance) {
        return new PaymentRequest(App.COMPANY, name, "0123456789", "DEMO" + country + "XX", country, town, "1 Demo Road", currency,
                amount == null ? null : new BigDecimal(amount), cny == null ? null : new BigDecimal(cny), "GDDS", remittance, null);
    }

    private static String pay(App app, PaymentRequest r, String channel) {
        return app.service.submit(app.service.quote(r).id(), channel, "张三");
    }

    private static void forward(App app, long seconds) {
        app.clock.advance(seconds);
        app.service.tick();
    }

    @SuppressWarnings("unchecked")
    private static void show(App app, String id) {
        for (var e : (List<Map<String, Object>>) app.service.detail(id).get("events")) {
            System.out.println("  %s  %s：%s".formatted(SimClock.at((Long) e.get("at")).format(TIME), e.get("type"), e.get("detail")));
        }
        System.out.println("  结果：" + app.service.payment(id).str("status"));
    }

    private static void title(String text) {
        System.out.println("\n" + text);
    }
}
