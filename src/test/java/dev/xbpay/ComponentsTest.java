package dev.xbpay;

import static dev.xbpay.Fixtures.request;
import static dev.xbpay.Fixtures.sgd;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ComponentsTest {
    private static final String TX = "0f8fad5bd9cb469fa16570867728950e";
    private static final Iso20022.Debtor DEBTOR = new Iso20022.Debtor("HUACHEN", "Shanghai", "3100");
    private static final long NOW = SimClock.fixed(Fixtures.WEEKDAY).now();

    // ── 报文 ──
    @Test
    void creditTransferRoundTripsAndEscapes() {
        PaymentRequest r = new PaymentRequest("C001", "A+B (SG) CO", "123456", "DEMOSGSG", "sg", "Singapore", "", "sgd",
                new BigDecimal("1234.50"), null, "GDDS", "", null);
        String xml = Iso20022.creditTransfer(TX, "p_1", r, FxRates.targetFor(r), DEBTOR, NOW);
        Iso20022.Transfer t = Iso20022.parseTransfer(xml);
        assertEquals(new Iso20022.Transfer(TX, "0f8fad5b-d9cb-469f-a165-70867728950e", new BigDecimal("1234.50"), "SGD", "A+B (SG) CO", "123456"), t);
        assertTrue(xml.contains("<TwnNm>Singapore</TwnNm><Ctry>SG</Ctry>"));
        assertFalse(xml.contains("AdrLine"));
    }

    @Test
    void replyMessagesRoundTrip() {
        var s = new Iso20022.Status(TX, "RJCT", "AB08");
        assertEquals(s, Iso20022.parseStatus(Iso20022.statusReport(s, NOW)));
        var r = new Iso20022.Return(TX, new BigDecimal("10.00"), "SGD", "AC04");
        assertEquals(r, Iso20022.parseReturn(Iso20022.paymentReturn(r, NOW)));
        assertEquals(TX, Iso20022.parseStatusRequest(Iso20022.statusRequest(TX, NOW)));
    }

    @Test
    void rejectsXxeAndInvalidMessages() {
        String xml = Iso20022.statusReport(new Iso20022.Status(TX, "ACSC", null), NOW);
        String xxe = xml.replaceFirst("\\?>", "?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]>");
        assertThrows(IllegalArgumentException.class, () -> Iso20022.parseStatus(xxe));
        assertThrows(IllegalArgumentException.class, () -> Iso20022.parseStatus(xml.replace("CreDtTm", "Bogus")));
        assertThrows(IllegalArgumentException.class, () -> Iso20022.parseStatus("not xml"));
    }

    // ── 输入 ──
    @Test
    void validatesInput() {
        assertThrows(AppException.class, () -> request("供应商", "SG", "SGD", "1"));
        assertThrows(AppException.class, () -> sgd("0"));
        assertThrows(AppException.class, () -> sgd("-1"));
        assertThrows(AppException.class, () -> sgd("1.001"));
        assertThrows(AppException.class, () -> sgd("1e30"));
        assertThrows(AppException.class, () -> request("A", "SG", "XYZ", "1"));
        assertThrows(AppException.class, () -> new PaymentRequest("C001", "A", "1234", "BAD", "SG", "S", "", "SGD", BigDecimal.ONE, null, "GDDS", "", null));
        assertThrows(AppException.class, () -> new PaymentRequest("C001", "A", "1234", "DEMOSGSG", "SG", "S", "", "SGD", BigDecimal.ONE, BigDecimal.ONE, "GDDS", "", null));
    }

    // ── 名单 ──
    @ParameterizedTest
    @ValueSource(strings = {"BLACK HARBOR TRADING", "Trading Black-Harbour Co., Ltd", "Bläck Harbor Trading", "B LACK HAR BOR TRADING", "SAMPLEV IVAN PETROVICH", "Ivan Petrovitch Samplev"})
    void screeningCatchesVariants(String name) {
        assertFalse(new Screening().screen("HUACHEN", requestNamed(name)).hits().isEmpty());
    }

    /** 绕过拉丁字符校验，直接测试筛查本身的归一化。 */
    private static PaymentRequest requestNamed(String name) {
        String ascii = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKD).replaceAll("\\p{M}", "");
        return request(ascii, "SG", "SGD", "1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GLOBAL PARTS PTE LTD", "HARBOR VIEW HOTEL", "BLACKSTONE TRADING", "NORTHERN SHIPPING AGENCY", "LI MING"})
    void screeningLeavesOrdinaryNames(String name) {
        assertTrue(new Screening().screen("HUACHEN", request(name, "SG", "SGD", "1")).hits().isEmpty());
    }

    @Test
    void screeningFindsNameInsideRemittance() {
        var r = new PaymentRequest("C001", "OK CO", "1234", "DEMOSGSG", "SG", "S", "", "SGD", BigDecimal.ONE, null, "GDDS",
                "payment on behalf of northern mirage shipping for march", null);
        assertEquals(1, new Screening().screen("HUACHEN", r).hits().size());
        assertTrue(new Screening().screen("HUACHEN", request("OK", "QZ", "USD", "1")).blocked());
    }

    // ── 选路 ──
    @Test
    void routingHonoursPreferenceAndHardRules() {
        try (App app = new App(SimClock.fixed(Fixtures.WEEKDAY))) {
            var router = new Router(List.copyOf(app.channels.values()), new Health());
            var fast = with(sgd("100000"), PaymentRequest.Preference.FASTEST);
            var cheap = with(sgd("50000"), PaymentRequest.Preference.CHEAPEST);
            assertTrue(router.route(fast, new BigDecimal("100000"), true, NOW, Set.of()).stream().filter(x -> x.channel().equals("LOCAL_PARTNER")).findFirst().orElseThrow().reasons().getFirst().contains("限额"));
            assertEquals("CORRESPONDENT", router.route(cheap, new BigDecimal("50000"), true, NOW, Set.of()).getFirst().channel());
            assertEquals("LOCAL_PARTNER", router.route(with(cheap, PaymentRequest.Preference.FASTEST), new BigDecimal("50000"), true, NOW, Set.of()).getFirst().channel());
            var personal = router.route(request("A", "HK", "HKD", "1000"), new BigDecimal("1000"), false, NOW, Set.of());
            assertEquals("FPS_LINK", personal.getFirst().channel());
            assertTrue(personal.stream().filter(x -> x.channel().equals("STABLECOIN")).noneMatch(Router.Route::eligible));
        }
    }

    @Test
    void trivialCostGapDoesNotDominateScore() {
        try (App app = new App(SimClock.fixed(Fixtures.WEEKDAY))) {
            // 两条通道只差 15 元，费用优先时评分应当接近
            var routes = app.service.quote(with(sgd("18348.62"), PaymentRequest.Preference.CHEAPEST)).routes();
            assertTrue(routes.get(1).eligible());
            assertTrue(routes.get(0).score() - routes.get(1).score() < 10, routes.toString());
        }
    }

    private static PaymentRequest with(PaymentRequest r, PaymentRequest.Preference p) {
        return new PaymentRequest(r.customer(), r.creditorName(), r.creditorAccount(), r.creditorBic(), r.country(), r.town(), r.street(), r.currency(),
                r.amount(), null, r.purpose(), r.remittance(), p);
    }

    @ParameterizedTest
    @CsvSource({"2026-12-29T10:00:00,2026-12-29T10:00:00", "2026-12-29T08:59:00,2026-12-29T09:00:00", "2026-12-29T17:00:00,2026-12-30T09:00:00",
        "2027-01-01T18:00:00,2027-01-04T09:00:00", "2027-01-02T03:00:00,2027-01-04T09:00:00"})
    void officeHoursSkipNightsAndWeekends(String now, String open) {
        ChannelSpec s = ChannelSpec.catalog().stream().filter(c -> c.id().equals("CORRESPONDENT")).findFirst().orElseThrow();
        assertEquals(SimClock.fixed(open).now(), s.nextOpen(SimClock.fixed(now).now()));
    }

    @Test
    void equivalentAmountUsesMidRate() {
        var r = new PaymentRequest("C001", "A", "1234", "DEMOSGSG", "SG", "S", "", "SGD", null, new BigDecimal("100000"), "GDDS", "", null);
        assertEquals(new BigDecimal("18348.62"), FxRates.targetFor(r));
    }
}
