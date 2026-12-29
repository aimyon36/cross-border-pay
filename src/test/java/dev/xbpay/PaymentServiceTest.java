package dev.xbpay;

import static dev.xbpay.Fixtures.attempts;
import static dev.xbpay.Fixtures.pay;
import static dev.xbpay.Fixtures.request;
import static dev.xbpay.Fixtures.sgd;
import static dev.xbpay.Fixtures.status;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xbpay.SimulatedChannel.Fault;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PaymentServiceTest {
    private static final BigDecimal FUNDS = new BigDecimal("2000000.00");
    private final App app = new App(SimClock.fixed(Fixtures.WEEKDAY));

    @AfterEach
    void ledgerAlwaysBalances() {
        assertEquals(0, app.db.query("SELECT SUM(amount) s FROM ledger").getFirst().dec("s").signum());
        // 已结束的付款不能留有冻结资金
        assertTrue(app.db.query("SELECT p.id FROM payments p JOIN ledger l ON l.account='hold:'||p.id WHERE p.finished_at IS NOT NULL GROUP BY p.id HAVING SUM(l.amount)<>0").isEmpty());
        app.close();
    }

    private void after(long seconds) {
        app.clock.advance(seconds);
        app.service.tick();
    }

    private BigDecimal spent() {
        return FUNDS.subtract(app.service.balance("customer:" + App.COMPANY));
    }

    private int paidOut() {
        return app.channels.values().stream().mapToInt(c -> c.paidOut().size()).sum();
    }

    @Test
    void settlesAndBooksFees() {
        String id = pay(app, sgd("1000"), "LOCAL_PARTNER");
        assertEquals("PROCESSING", status(app, id));
        after(1800);
        assertEquals("SETTLED", status(app, id));
        // 本金 1000×5.45×1.0025=5463.63，通道费 15+5450×0.35%=34.08，平台费 10
        assertEquals(new BigDecimal("5507.71"), spent());
        assertEquals(new BigDecimal("10.00"), app.service.balance("income:fee"));
        assertEquals(new BigDecimal("5497.71"), app.service.balance("channel:LOCAL_PARTNER"));
    }

    @Test
    void resubmittingSameQuoteIsIdempotent() throws Exception {
        String quote = app.service.quote(sgd("1000")).id();
        List<Callable<String>> jobs = new ArrayList<>();
        for (int i = 0; i < 16; i++) jobs.add(() -> app.service.submit(quote, "LOCAL_PARTNER", "maker"));
        try (var pool = Executors.newFixedThreadPool(16)) {
            var ids = new java.util.HashSet<String>();
            for (Future<String> f : pool.invokeAll(jobs)) ids.add(f.get());
            assertEquals(1, ids.size());
        }
        after(1800);
        assertEquals(1, paidOut());
        assertThrows(AppException.class, () -> app.service.submit(quote, "CORRESPONDENT", "maker"));
    }

    @Test
    void expiredQuoteAndBlockedChannelAreRefused() {
        var q = app.service.quote(sgd("1000"));
        assertThrows(AppException.class, () -> app.service.submit(q.id(), "STABLECOIN", "maker"));
        app.clock.advance(121);
        assertThrows(AppException.class, () -> app.service.submit(q.id(), "LOCAL_PARTNER", "maker"));
    }

    @Test
    void insufficientFundsLeavesNothingBehind() {
        assertThrows(AppException.class, () -> pay(app, request("BIG BUYER", "US", "USD", "400000"), "CORRESPONDENT"));
        assertEquals(0, spent().signum());
        assertTrue(app.db.query("SELECT id FROM payments").isEmpty());
    }

    @Test
    void channelRejectionSwitchesWithinTolerance() {
        app.channel("CIPS").inject(Fault.CHANNEL_REJECT);
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        assertEquals("CBDC_BRIDGE", app.service.payment(id).str("channel"));
        after(60);
        assertEquals("SETTLED", status(app, id));
        assertEquals(1, paidOut());
    }

    @Test
    void costlierSwitchWaitsForCustomer() {
        app.channel("LOCAL_PARTNER").inject(Fault.CHANNEL_REJECT);
        String id = pay(app, sgd("1000"), "LOCAL_PARTNER");
        assertEquals("WAITING", status(app, id));
        app.service.decide(id, true);
        assertEquals("CORRESPONDENT", app.service.payment(id).str("channel"));
        after(2 * 86400);
        assertEquals("SETTLED", status(app, id));
        assertEquals(app.service.payment(id).dec("debit"), spent());
        assertThrows(AppException.class, () -> app.service.decide(id, true));
    }

    @Test
    void customerMayDeclineCostlierSwitch() {
        app.channel("LOCAL_PARTNER").inject(Fault.CHANNEL_REJECT);
        String id = pay(app, sgd("1000"), "LOCAL_PARTNER");
        app.service.decide(id, false);
        assertEquals("FAILED", status(app, id));
        assertEquals(0, spent().signum());
    }

    @Test
    void beneficiaryErrorIsNotRetriedElsewhere() {
        app.channel("CIPS").inject(Fault.ACCOUNT_REJECT);
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        assertEquals("FAILED", status(app, id));
        assertEquals(1, attempts(app, id));
        assertEquals(0, spent().signum());
    }

    @Test
    void timeoutAfterExecutionNeverPaysTwice() {
        app.channel("CIPS").inject(Fault.TIMEOUT_EXECUTED);
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        assertEquals("PROCESSING", status(app, id));
        after(30);
        after(600);
        assertEquals("SETTLED", status(app, id));
        assertEquals(1, attempts(app, id));
        assertEquals(1, paidOut());
    }

    @Test
    void lostMessageIsVoidedThenSwitched() {
        app.channel("CIPS").inject(Fault.TIMEOUT_LOST);
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        assertEquals(1, attempts(app, id));
        after(30);
        assertEquals(2, attempts(app, id));
        after(60);
        assertEquals("SETTLED", status(app, id));
        assertEquals(1, paidOut());
    }

    @Test
    void lateMessageDoesNotExecuteAfterVoid() {
        app.channel("CIPS").inject(Fault.TIMEOUT_LATE);
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        after(30); // 查无此笔 → 作废 → 换通道
        after(3600); // 原报文在此期间迟到
        assertEquals("SETTLED", status(app, id));
        assertEquals(1, paidOut());
        assertTrue(app.channel("CIPS").paidOut().isEmpty());
    }

    @Test
    void crashBeforeSendingRecoversByQuery() {
        String id = pay(app, request("HK SUPPLIER", "HK", "CNY", "100000"), "CIPS");
        // 还原到「已提交准备发送、尚未收到回执」时崩溃的状态，而通道实际已受理
        app.db.tx(t -> t.run("UPDATE attempts SET status='SENDING'"));
        after(600);
        assertEquals("SETTLED", status(app, id));
        assertEquals(1, paidOut());
    }

    @Test
    void databaseForbidsSecondLiveAttempt() {
        String id = pay(app, sgd("1000"), "LOCAL_PARTNER");
        var e = assertThrows(IllegalStateException.class, () -> app.db.tx(t -> t.run(
                "INSERT INTO attempts(tx_id,payment_id,seq,channel,status,debit,platform_fee,principal,target,currency,message,sent_at,next_check) SELECT 'x',payment_id,2,'CIPS','SENDING',debit,platform_fee,principal,target,currency,message,sent_at,next_check FROM attempts WHERE payment_id=?", id)));
        assertTrue(e.getMessage().toLowerCase().contains("unique"));
    }

    @Test
    void returnRefundsPrincipalOnce() {
        app.channel("LOCAL_PARTNER").inject(Fault.RETURNED_LATER);
        String id = pay(app, sgd("1000"), "LOCAL_PARTNER");
        after(1800);
        after(3600);
        after(60); // 退汇报文会重复送达
        assertEquals("RETURNED", status(app, id));
        assertEquals(new BigDecimal("44.08"), spent()); // 只损失通道费与平台费
    }

    @Test
    void repeatedFailuresPauseChannel() {
        for (int i = 0; i < 3; i++) {
            app.channel("LOCAL_PARTNER").inject(Fault.CHANNEL_REJECT);
            pay(app, sgd(String.valueOf(1000 + i)), "LOCAL_PARTNER");
        }
        assertFalse(route(sgd("5000"), "LOCAL_PARTNER").eligible());
        app.clock.advance(601);
        assertTrue(route(sgd("5000"), "LOCAL_PARTNER").eligible());
    }

    private Router.Route route(PaymentRequest r, String channel) {
        return app.service.quote(r).routes().stream().filter(x -> x.channel().equals(channel)).findFirst().orElseThrow();
    }

    @Test
    void reviewNeedsDifferentPersonAndHoldsFunds() {
        String id = pay(app, request("Black Harbour Trading Ltd", "SG", "SGD", "1000"), "LOCAL_PARTNER");
        assertEquals("REVIEW", status(app, id));
        assertEquals(0, attempts(app, id));
        assertThrows(AppException.class, () -> app.service.review(id, true, "maker"));
        app.service.review(id, true, "checker");
        after(1800);
        assertEquals("SETTLED", status(app, id));
    }

    @Test
    void reviewRejectionReleasesFunds() {
        String id = pay(app, request("BLACK HARBOR TRADING", "SG", "SGD", "1000"), "LOCAL_PARTNER");
        assertTrue(spent().signum() > 0);
        app.service.review(id, false, "checker");
        assertEquals("REJECTED", status(app, id));
        assertEquals(0, spent().signum());
    }

    @Test
    void blockedCountryAndLikelyDuplicate() {
        assertEquals("REJECTED", status(app, pay(app, request("ANY CO", "QZ", "USD", "1000"), "CORRESPONDENT")));
        assertEquals(0, spent().signum());
        pay(app, sgd("1000"), "LOCAL_PARTNER");
        assertEquals("REVIEW", status(app, pay(app, sgd("1000"), "LOCAL_PARTNER")));
    }

    @Test
    void reconciliationFindsDifferences() {
        long from = app.clock.now();
        app.channel("CIPS").inject(Fault.STATEMENT_AMOUNT);
        app.channel("CIPS").inject(Fault.STATEMENT_MISSING);
        String wrong = pay(app, request("A CO", "HK", "CNY", "100"), "CIPS");
        String missing = pay(app, request("B CO", "HK", "CNY", "200"), "CIPS");
        pay(app, request("C CO", "HK", "CNY", "300"), "CIPS");
        after(600);
        var r = app.service.reconcile(from, app.clock.now() + 1);
        assertEquals(1, r.matched());
        assertEquals(List.of(wrong + "金额不符", missing + "我方有、通道无"), r.differences().stream().map(d -> d.paymentId() + d.kind()).toList());
        assertNotNull(app.service.detail(wrong).get("events"));
    }
}
