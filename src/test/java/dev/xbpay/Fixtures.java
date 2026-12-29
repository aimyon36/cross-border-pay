package dev.xbpay;

import java.math.BigDecimal;

final class Fixtures {
    static final String WEEKDAY = "2026-12-29T10:00:00"; // 周二

    private Fixtures() {
    }

    static PaymentRequest sgd(String amount) {
        return request("GLOBAL PARTS PTE LTD", "SG", "SGD", amount);
    }

    static PaymentRequest request(String name, String country, String currency, String amount) {
        return new PaymentRequest(App.COMPANY, name, "0123456789", "DEMO" + country + "XX", country, "Capital City", "1 Demo Road",
                currency, new BigDecimal(amount), null, "GDDS", "INV 2026-001", PaymentRequest.Preference.BALANCED);
    }

    static String pay(App app, PaymentRequest r, String channel) {
        return app.service.submit(app.service.quote(r).id(), channel, "maker");
    }

    static String status(App app, String id) {
        return app.service.payment(id).str("status");
    }

    static long attempts(App app, String id) {
        return app.db.query("SELECT COUNT(*) n FROM attempts WHERE payment_id=?", id).getFirst().num("n");
    }
}
