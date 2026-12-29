package dev.xbpay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xbpay.SimulatedChannel.Fault;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 随机故障 + 并发轮询：无论怎么出错，每笔付款最多付出一次，账目分毫不差。 */
class ChaosTest {
    private static final Fault[] FAULTS = {Fault.NONE, Fault.CHANNEL_REJECT, Fault.ACCOUNT_REJECT, Fault.TIMEOUT_EXECUTED,
        Fault.TIMEOUT_LOST, Fault.TIMEOUT_LATE, Fault.RETURNED_LATER};

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8})
    void neverPaysTwiceNorLosesMoney(long seed) throws Exception {
        Random rnd = new Random(seed);
        try (App app = new App(SimClock.fixed(Fixtures.WEEKDAY)); var pool = Executors.newFixedThreadPool(8)) {
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 120; i++) {
                for (SimulatedChannel c : app.channels.values()) if (rnd.nextInt(3) == 0) c.inject(FAULTS[rnd.nextInt(FAULTS.length)]);
                boolean hk = rnd.nextBoolean();
                var q = app.service.quote(Fixtures.request("SUPPLIER " + i, hk ? "HK" : "SG", hk ? "CNY" : "SGD", String.valueOf(100 + i)));
                var usable = q.routes().stream().filter(Router.Route::eligible).toList();
                if (!usable.isEmpty()) ids.add(app.service.submit(q.id(), usable.get(rnd.nextInt(usable.size())).channel(), "maker"));
                if (rnd.nextInt(4) == 0) {
                    app.clock.advance(1 + rnd.nextInt(400));
                    tickTogether(app, pool);
                }
                for (String id : ids) if (Fixtures.status(app, id).equals("WAITING")) app.service.decide(id, rnd.nextInt(4) != 0);
            }
            for (int i = 0; i < 12; i++) {
                app.clock.advance(86400);
                tickTogether(app, pool);
                for (String id : ids) if (Fixtures.status(app, id).equals("WAITING")) app.service.decide(id, true);
            }

            int settled = 0;
            BigDecimal expected = BigDecimal.ZERO;
            List<String> paid = app.channels.values().stream().flatMap(c -> c.paidOut().stream()).toList();
            for (String id : ids) {
                var p = app.service.payment(id);
                String status = p.str("status");
                assertTrue(List.of("SETTLED", "FAILED", "RETURNED").contains(status), id + " 未完结：" + status);
                long executed = app.db.query("SELECT tx_id FROM attempts WHERE payment_id=?", id).stream().filter(a -> paid.contains(a.str("tx_id"))).count();
                assertEquals(status.equals("SETTLED") ? 1 : 0, executed, id + " " + status);
                assertEquals(0, app.service.balance("hold:" + id).signum());
                if (status.equals("SETTLED")) {
                    settled++;
                    expected = expected.add(p.dec("debit"));
                } else if (status.equals("RETURNED")) {
                    expected = expected.add(app.db.query("SELECT debit-principal d FROM attempts WHERE payment_id=? AND status='RETURNED'", id).getFirst().dec("d"));
                }
            }
            assertEquals(settled, paid.size());
            assertEquals(new BigDecimal("2000000.00").subtract(expected), app.service.balance("customer:" + App.COMPANY));
            assertEquals(0, app.db.query("SELECT SUM(amount) s FROM ledger").getFirst().dec("s").signum());
            assertTrue(app.service.reconcile(0, app.clock.now() + 1).differences().isEmpty());
        }
    }

    private static void tickTogether(App app, java.util.concurrent.ExecutorService pool) throws Exception {
        Callable<Void> job = () -> {
            app.service.tick();
            return null;
        };
        for (Future<Void> f : pool.invokeAll(List.of(job, job, job, job))) f.get();
    }
}
