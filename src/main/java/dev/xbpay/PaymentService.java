package dev.xbpay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.xbpay.Db.Row;
import dev.xbpay.Db.Tx;
import dev.xbpay.Router.Route;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 付款编排。
 *
 * <p>防重复付款的规则：通道没有回应时结果是「未知」，不是「失败」。只有拿到明确结论
 * （通道拒绝，或通道承诺作废）才能换通道重发；数据库的 live_key 唯一约束是最后一道防线。
 *
 * <p>调用通道一律在数据库事务之外：先提交「准备发送」，再发报文，再提交结果。
 * 任何一步崩溃，重启后 {@link #tick()} 都会从查询开始恢复。
 */
public final class PaymentService {
    public static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private static final System.Logger LOG = System.getLogger(PaymentService.class.getName());
    private static final long QUOTE_TTL = 120;
    private static final long UNKNOWN_AFTER = 30;
    private static final long POLL = 60;
    private static final int ESCALATE_AFTER = 5;
    /** 自动换通道时，客户总扣款最多可比原报价高 0.5%，超过须客户同意。 */
    private static final BigDecimal TOLERANCE = new BigDecimal("1.005");
    /** 问题出在通道侧、换一条通道可能成功的拒绝码；其余（如账户注销 AC04）换通道也没用。 */
    private static final Set<String> SWITCHABLE = Set.of("AB08", "AM13", "TM01", "ED05");
    private static final String LIVE = "('SENDING','UNKNOWN','ACCEPTED')";

    private final Db db;
    private final SimClock clock;
    private final Map<String, Channel> channels = new LinkedHashMap<>();
    private final Health health = new Health();
    private final Screening screening = new Screening();
    private final Router router;

    public PaymentService(Db db, SimClock clock, List<? extends Channel> channels) {
        this.db = db;
        this.clock = clock;
        for (Channel c : channels) this.channels.put(c.spec().id(), c);
        router = new Router(this.channels.values(), health);
    }

    // ── 报价 ─────────────────────────────────────────────────

    public record Quote(String id, BigDecimal target, String currency, long expiresAt, List<Route> routes) {
    }

    public Quote quote(PaymentRequest r) {
        long now = clock.now();
        BigDecimal target = FxRates.targetFor(r);
        String id = "q_" + newId();
        return db.tx(t -> {
            List<Route> routes = router.route(r, target, customer(t, r.customer()), now, Set.of());
            t.run("INSERT INTO quotes VALUES(?,?,?,?,?,?,?)", id, r.customer(), write(r), target, write(routes), now, now + QUOTE_TTL);
            return new Quote(id, target, r.currency(), now + QUOTE_TTL, routes);
        });
    }

    private static boolean customer(Tx t, String id) throws SQLException {
        Row c = t.one("SELECT corporate FROM customers WHERE id=?", id);
        if (c == null) throw new AppException("付款客户不存在");
        return Boolean.parseBoolean(c.str("corporate"));
    }

    // ── 提交与人工处理 ─────────────────────────────────────────

    /** 用同一份报价重复提交，返回同一笔付款。 */
    public String submit(String quoteId, String channel, String creator) {
        if (creator == null || creator.isBlank()) throw new AppException("缺少经办人");
        String[] dispatch = new String[1];
        String id = db.tx(t -> {
            Row q = t.one("SELECT * FROM quotes WHERE id=?", quoteId);
            if (q == null) throw new AppException("报价不存在");
            t.query("SELECT id FROM customers WHERE id=? FOR UPDATE", q.str("customer")); // 串行化同一客户的扣款
            Row existing = t.one("SELECT id,chosen FROM payments WHERE quote_id=?", quoteId);
            if (existing != null) {
                if (!existing.str("chosen").equals(channel)) throw new AppException("该报价已用于另一笔付款");
                return existing.str("id");
            }
            long now = clock.now();
            if (now >= q.num("expires_at")) throw new AppException("报价已过期，请重新询价");
            PaymentRequest r = read(q.str("request"), new TypeReference<>() { });
            Route route = read(q.str("routes"), new TypeReference<List<Route>>() { }).stream()
                    .filter(x -> x.channel().equals(channel) && x.eligible()).findFirst()
                    .orElseThrow(() -> new AppException("所选通道不可用"));

            String pid = "p_" + newId();
            String debtor = t.one("SELECT latin_name FROM customers WHERE id=?", r.customer()).str("latin_name");
            Screening.Result screen = screening.screen(debtor, r);
            String dedupe = String.join("|", r.customer(), r.creditorBic(), r.creditorAccount(), r.currency(), q.dec("target").toPlainString());
            Row twin = t.one("SELECT id FROM payments WHERE dedupe_key=? AND created_at>? AND status NOT IN ('FAILED','REJECTED') LIMIT 1", dedupe, now - 86400);
            List<String> concerns = new java.util.ArrayList<>(screen.hits());
            if (twin != null) concerns.add("24 小时内已有相同收款人和金额的付款 " + twin.str("id"));
            String status = screen.blocked() ? "REJECTED" : concerns.isEmpty() ? "PROCESSING" : "REVIEW";
            String note = concerns.isEmpty() ? null : cut(String.join("；", concerns), 500);
            t.run("INSERT INTO payments(id,quote_id,customer,request,target,chosen,creator,status,debit,max_debit,note,dedupe_key,created_at,finished_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    pid, quoteId, r.customer(), q.str("request"), q.dec("target"), channel, creator, status, route.debit(),
                    route.debit().multiply(TOLERANCE).setScale(2, RoundingMode.DOWN), note, dedupe, now, screen.blocked() ? now : null);
            event(t, pid, "已提交", "经办人 " + creator + "，选择 " + route.name());
            if (screen.blocked()) {
                event(t, pid, "合规拒绝", note);
                return pid;
            }
            reserve(t, "reserve:" + pid, pid, r.customer(), route.debit());
            if (status.equals("REVIEW")) event(t, pid, "转人工复核", note);
            else dispatch[0] = newAttempt(t, pid, r, q.dec("target"), route);
            return pid;
        });
        dispatch(dispatch[0]);
        return id;
    }

    /** 复核人不能是经办人本人。 */
    public void review(String id, boolean approve, String reviewer) {
        String next = db.tx(t -> {
            Row p = lock(t, id, "REVIEW");
            if (reviewer == null || reviewer.isBlank() || reviewer.equals(p.str("creator"))) throw new AppException("复核人不能与经办人相同");
            event(t, id, approve ? "复核通过" : "复核拒绝", "复核人 " + reviewer);
            if (!approve) return finish(t, p, "REJECTED", "人工复核未通过");
            t.run("UPDATE payments SET status='PROCESSING', note=NULL WHERE id=?", id);
            return advance(t, p, p.dec("max_debit"));
        });
        dispatch(next);
    }

    /** 换通道后费用超出客户原授权时，由客户决定。 */
    public void decide(String id, boolean accept) {
        String next = db.tx(t -> {
            Row p = lock(t, id, "WAITING");
            if (!accept) return finish(t, p, "FAILED", "客户取消");
            event(t, id, "客户同意新报价", "最高扣款 ¥" + p.dec("proposed_debit").toPlainString());
            t.run("UPDATE payments SET status='PROCESSING', max_debit=proposed_debit, proposed_debit=NULL, note=NULL WHERE id=?", id);
            return advance(t, p, p.dec("proposed_debit"));
        });
        dispatch(next);
    }

    private static Row lock(Tx t, String id, String expected) throws SQLException {
        Row p = t.one("SELECT * FROM payments WHERE id=? FOR UPDATE", id);
        if (p == null) throw new AppException("付款不存在");
        if (expected != null && !p.str("status").equals(expected)) throw new AppException("付款状态已变化，请刷新");
        return p;
    }

    // ── 发送与状态推进 ─────────────────────────────────────────

    /** 为付款选择下一条通道。返回需要发送的交易号；null 表示无需发送。调用方须持有付款行锁。 */
    private String advance(Tx t, Row p, BigDecimal maxDebit) throws SQLException {
        String id = p.str("id");
        PaymentRequest r = read(p.str("request"), new TypeReference<>() { });
        Set<String> tried = t.query("SELECT channel FROM attempts WHERE payment_id=?", id).stream().map(x -> x.str("channel")).collect(Collectors.toSet());
        List<Route> routes = router.route(r, p.dec("target"), customer(t, r.customer()), clock.now(), tried).stream().filter(Route::eligible).toList();
        if (routes.isEmpty()) return finish(t, p, "FAILED", "没有其他可用通道");
        Route route = routes.stream().filter(x -> x.channel().equals(p.str("chosen"))).findFirst()
                .or(() -> routes.stream().filter(x -> x.debit().compareTo(maxDebit) <= 0).findFirst())
                .orElse(routes.getFirst());
        if (route.debit().compareTo(maxDebit) > 0) {
            String note = "可改走%s，扣款由 ¥%s 变为 ¥%s".formatted(route.name(), p.dec("debit").toPlainString(), route.debit().toPlainString());
            t.run("UPDATE payments SET status='WAITING', proposed_debit=?, note=? WHERE id=?", route.debit(), note, id);
            event(t, id, "等待客户决定", note);
            return null;
        }
        BigDecimal delta = route.debit().subtract(p.dec("debit"));
        String txId;
        if (delta.signum() != 0) {
            t.query("SELECT id FROM customers WHERE id=? FOR UPDATE", r.customer());
            if (delta.signum() > 0 && balance(t, "customer:" + r.customer()).compareTo(delta) < 0) return finish(t, p, "FAILED", "换通道所需的补扣余额不足");
        }
        t.run("UPDATE payments SET debit=? WHERE id=?", route.debit(), id);
        txId = newAttempt(t, id, r, p.dec("target"), route);
        if (delta.signum() != 0) reserve(t, "adjust:" + txId, id, r.customer(), delta);
        return txId;
    }

    private String newAttempt(Tx t, String id, PaymentRequest r, BigDecimal target, Route route) throws SQLException {
        long now = clock.now();
        String txId = UUID.randomUUID().toString().replace("-", "");
        Row c = t.one("SELECT latin_name,town,account FROM customers WHERE id=?", r.customer());
        String message = Iso20022.creditTransfer(txId, id, r, target, new Iso20022.Debtor(c.str("latin_name"), c.str("town"), c.str("account")), now);
        long seq = t.one("SELECT COUNT(*) n FROM attempts WHERE payment_id=?", id).num("n") + 1;
        t.run("INSERT INTO attempts(tx_id,payment_id,seq,channel,status,debit,platform_fee,principal,target,currency,message,sent_at,next_check) VALUES(?,?,?,?,'SENDING',?,?,?,?,?,?,?,?)",
                txId, id, seq, route.channel(), route.debit(), route.platformFee(), route.principal(), target, r.currency(), message, now, now + UNKNOWN_AFTER);
        t.run("UPDATE payments SET channel=? WHERE id=?", route.channel(), id);
        event(t, id, "发送报文", "第 %d 次，%s，pacs.008".formatted(seq, route.name()));
        return txId;
    }

    private void dispatch(String txId) {
        while (txId != null) {
            String current = txId;
            Row a = db.query("SELECT channel,message FROM attempts WHERE tx_id=?", current).getFirst();
            Iso20022.Status status;
            try {
                status = Iso20022.parseStatus(channels.get(a.str("channel")).send(a.str("message")));
            } catch (Channel.Timeout | RuntimeException e) {
                // 超时、断连、回执损坏：都不能断定对方没有付款。
                markUnknown(current, a.str("channel"), e);
                return;
            }
            txId = apply(current, status);
        }
    }

    private void markUnknown(String txId, String channel, Exception cause) {
        health.record(channel, false, clock.now());
        db.tx(t -> {
            if (t.run("UPDATE attempts SET status='UNKNOWN', next_check=? WHERE tx_id=? AND status='SENDING'", clock.now() + UNKNOWN_AFTER, txId) == 1) {
                event(t, paymentOf(t, txId), "结果未知", (cause instanceof Channel.Timeout ? "通道超时" : "通道回执异常") + "，先查询再处理，不重发");
            }
            return null;
        });
    }

    private static String paymentOf(Tx t, String txId) throws SQLException {
        return t.one("SELECT payment_id FROM attempts WHERE tx_id=?", txId).str("payment_id");
    }

    /** 应用通道回执；对重复、乱序的回执是幂等的。返回换通道后需要发送的新交易号。 */
    private String apply(String txId, Iso20022.Status s) {
        if (!txId.equals(s.txId())) throw new IllegalStateException("回执与交易不对应");
        return db.tx(t -> {
            Row p = lock(t, paymentOf(t, txId), null);
            Row a = t.one("SELECT * FROM attempts WHERE tx_id=?", txId);
            if (!LIVE.contains("'" + a.str("status") + "'")) return null;
            long now = clock.now();
            String id = p.str("id");
            switch (s.status()) {
                case "ACSP" -> {
                    t.run("UPDATE attempts SET status='ACCEPTED', next_check=? WHERE tx_id=?", now + POLL, txId);
                    if (!a.str("status").equals("ACCEPTED")) {
                        health.record(a.str("channel"), true, now);
                        event(t, id, "通道已受理", "pacs.002 ACSP，等待结算");
                    }
                    return null;
                }
                case "ACSC" -> {
                    if (!a.str("status").equals("ACCEPTED")) health.record(a.str("channel"), true, now);
                    t.run("UPDATE attempts SET status='SETTLED', settled_at=? WHERE tx_id=?", now, txId);
                    post(t, "settle:" + txId, Map.of("hold:" + id, a.dec("debit").negate(),
                            "channel:" + a.str("channel"), a.dec("debit").subtract(a.dec("platform_fee")), "income:fee", a.dec("platform_fee")));
                    t.run("UPDATE payments SET status='SETTLED', finished_at=? WHERE id=?", now, id);
                    event(t, id, "已到账", "pacs.002 ACSC，到账 %s %s".formatted(a.str("currency"), money(a)));
                    return null;
                }
                case "RJCT" -> {
                    boolean voided = "CUST".equals(s.reason());
                    t.run("UPDATE attempts SET status=?, reason=? WHERE tx_id=?", voided ? "VOIDED" : "REJECTED", s.reason(), txId);
                    event(t, id, voided ? "已确认作废" : "通道拒绝", "pacs.002 RJCT，原因码 " + s.reason());
                    if (voided) return advance(t, p, p.dec("max_debit"));
                    if (!SWITCHABLE.contains(String.valueOf(s.reason()))) return finish(t, p, "FAILED", "收款方信息有误（" + s.reason() + "），换通道无效");
                    health.record(a.str("channel"), false, now);
                    return advance(t, p, p.dec("max_debit"));
                }
                default -> {
                    t.run("UPDATE attempts SET next_check=? WHERE tx_id=?", now + POLL, txId);
                    event(t, id, "未识别的状态", String.valueOf(s.status()));
                    return null;
                }
            }
        });
    }

    private static String money(Row a) {
        return a.dec("target").setScale(PaymentRequest.digits(a.str("currency"))).toPlainString();
    }

    // ── 后台任务 ─────────────────────────────────────────────

    /** 查询所有到期的在途交易，并处理退汇。可由多个线程或实例并发执行。 */
    public void tick() {
        for (Row a : db.query("SELECT tx_id,channel,status,checks FROM attempts WHERE status IN " + LIVE + " AND next_check<=? ORDER BY sent_at", clock.now())) check(a);
        for (Channel c : channels.values()) {
            for (String message : c.returns()) {
                try {
                    applyReturn(c.spec().id(), Iso20022.parseReturn(message));
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "退汇报文处理失败，不影响其他付款：" + c.spec().id(), e);
                }
            }
        }
    }

    private void check(Row a) {
        String txId = a.str("tx_id");
        Channel channel = channels.get(a.str("channel"));
        try {
            Optional<String> report = channel.query(Iso20022.statusRequest(txId, clock.now()));
            if (report.isPresent()) {
                dispatch(apply(txId, Iso20022.parseStatus(report.get())));
                return;
            }
            // 查无此笔不等于不会到账：报文可能还在路上。先请通道承诺作废，拿到确认才换通道。
            if (!a.str("status").equals("ACCEPTED") && channel.cancel(txId)) {
                dispatch(apply(txId, new Iso20022.Status(txId, "RJCT", "CUST")));
                return;
            }
        } catch (Channel.Timeout | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "查询未得到结论，稍后重试：" + txId, e);
        }
        db.tx(t -> {
            long checks = a.num("checks") + 1;
            t.run("UPDATE attempts SET checks=?, next_check=? WHERE tx_id=? AND status IN " + LIVE, checks, clock.now() + POLL * checks, txId);
            if (checks == ESCALATE_AFTER) event(t, paymentOf(t, txId), "需人工跟进", "多次查询仍无结论，请联系通道；系统不会自动重发");
            return null;
        });
    }

    private void applyReturn(String channel, Iso20022.Return r) {
        db.tx(t -> {
            Row a = t.one("SELECT * FROM attempts WHERE tx_id=? AND channel=?", r.txId(), channel);
            if (a == null || !a.str("status").equals("SETTLED")) return null;
            Row p = lock(t, a.str("payment_id"), null);
            if (t.run("UPDATE attempts SET status='RETURNED', reason=? WHERE tx_id=? AND status='SETTLED'", r.reason(), r.txId()) == 0) return null;
            if (!r.currency().equals(a.str("currency")) || r.amount().signum() <= 0 || r.amount().compareTo(a.dec("target")) > 0) throw new IllegalStateException("退汇金额异常 " + r.txId());
            // 按原汇率退回本金；通道费与平台费已发生，不退。
            BigDecimal refund = a.dec("principal").multiply(r.amount()).divide(a.dec("target"), 2, RoundingMode.HALF_UP);
            post(t, "return:" + r.txId(), Map.of("channel:" + channel, refund.negate(), "customer:" + p.str("customer"), refund));
            t.run("UPDATE payments SET status='RETURNED', note=?, finished_at=? WHERE id=?", "收款行退汇（" + r.reason() + "），已退回本金 ¥" + refund.toPlainString(), clock.now(), p.str("id"));
            event(t, p.str("id"), "收到退汇", "pacs.004，原因码 " + r.reason() + "，退回 ¥" + refund.toPlainString());
            return null;
        });
    }

    // ── 账务 ─────────────────────────────────────────────────

    /** 失败或拒绝：把冻结资金全额退还客户。 */
    private String finish(Tx t, Row p, String status, String note) throws SQLException {
        String id = p.str("id");
        BigDecimal held = balance(t, "hold:" + id);
        if (held.signum() > 0) post(t, "release:" + id, Map.of("hold:" + id, held.negate(), "customer:" + p.str("customer"), held));
        t.run("UPDATE payments SET status=?, note=?, proposed_debit=NULL, finished_at=? WHERE id=?", status, note, clock.now(), id);
        event(t, id, status.equals("REJECTED") ? "已拒绝" : "已失败", note + "，冻结资金已退回");
        return null;
    }

    private void reserve(Tx t, String txn, String id, String customer, BigDecimal amount) throws SQLException {
        if (balance(t, "customer:" + customer).compareTo(amount) < 0) throw new AppException("账户余额不足");
        post(t, txn, Map.of("customer:" + customer, amount.negate(), "hold:" + id, amount));
    }

    private void post(Tx t, String txn, Map<String, BigDecimal> legs) throws SQLException {
        if (legs.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add).signum() != 0) throw new IllegalStateException("分录不平 " + txn);
        for (var leg : legs.entrySet()) t.run("INSERT INTO ledger(txn,account,amount,at) VALUES(?,?,?,?)", txn, leg.getKey(), leg.getValue(), clock.now());
    }

    private static BigDecimal balance(Tx t, String account) throws SQLException {
        return t.one("SELECT CAST(COALESCE(SUM(amount),0) AS DECIMAL(20,2)) b FROM ledger WHERE account=?", account).dec("b");
    }

    public BigDecimal balance(String account) {
        return db.tx(t -> balance(t, account));
    }

    public void openCustomer(String id, String name, String latinName, boolean corporate, String town, String account, String funds) {
        db.tx(t -> {
            t.run("INSERT INTO customers VALUES(?,?,?,?,?,?)", id, name, latinName, corporate, town, account);
            BigDecimal amount = new BigDecimal(funds);
            post(t, "open:" + id, Map.of("customer:" + id, amount, "external:funding", amount.negate()));
            return null;
        });
    }

    // ── 查询与对账 ─────────────────────────────────────────────

    public Row payment(String id) {
        List<Row> rows = db.query("SELECT * FROM payments WHERE id=?", id);
        if (rows.isEmpty()) throw new AppException("付款不存在");
        return rows.getFirst();
    }

    public Map<String, Object> detail(String id) {
        payment(id);
        return Map.of("events", db.query("SELECT at,type,detail FROM events WHERE payment_id=? ORDER BY seq", id).stream().map(Row::map).toList(),
                "attempts", db.query("SELECT seq,tx_id,channel,status,reason,message FROM attempts WHERE payment_id=? ORDER BY seq", id).stream().map(Row::map).toList());
    }

    public record Difference(String kind, String channel, String txId, String paymentId, String ours, String theirs) {
    }

    public record Reconciliation(int matched, List<Difference> differences) {
    }

    /** 以交易号逐笔核对我方已结算记录与通道对账单。任一方的结算时间落在时段内即纳入。 */
    public Reconciliation reconcile(long from, long to) {
        tick();
        int matched = 0;
        List<Difference> diffs = new java.util.ArrayList<>();
        for (Channel c : channels.values()) {
            String cid = c.spec().id();
            Map<String, Channel.StatementLine> theirs = new LinkedHashMap<>();
            for (var line : c.statement(0, clock.now() + 1)) theirs.put(line.txId(), line);
            for (Row a : db.query("SELECT * FROM attempts WHERE channel=? ORDER BY sent_at", cid)) {
                String txId = a.str("tx_id");
                var line = theirs.remove(txId);
                boolean settled = a.str("settled_at") != null;
                boolean inWindow = settled && within(a.num("settled_at"), from, to) || line != null && within(line.settledAt(), from, to);
                if (!inWindow) continue;
                String ours = settled ? a.str("currency") + " " + money(a) : "未记到账（" + a.str("status") + "）";
                String channelSide = line == null ? "无记录" : line.currency() + " " + line.amount().toPlainString();
                String kind = !settled ? "通道有、我方无" : line == null ? "我方有、通道无"
                        : line.amount().compareTo(a.dec("target")) != 0 || !line.currency().equals(a.str("currency")) ? "金额不符" : null;
                if (kind == null) matched++;
                else diffs.add(new Difference(kind, c.spec().name(), txId, a.str("payment_id"), ours, channelSide));
            }
            theirs.values().stream().filter(l -> within(l.settledAt(), from, to)).forEach(l ->
                    diffs.add(new Difference("通道有、我方无", c.spec().name(), l.txId(), null, "无记录", l.currency() + " " + l.amount().toPlainString())));
        }
        return new Reconciliation(matched, diffs);
    }

    private static boolean within(long at, long from, long to) {
        return at >= from && at < to;
    }

    public Map<String, Object> state() {
        long now = clock.now();
        return Map.of("now", now,
                "customers", db.query("SELECT c.id,c.name,c.corporate,(SELECT SUM(amount) FROM ledger l WHERE l.account='customer:'||c.id) balance FROM customers c ORDER BY c.corporate DESC").stream().map(Row::map).toList(),
                "payments", db.query("SELECT id,customer,request,target,status,channel,debit,proposed_debit,note,created_at,finished_at FROM payments ORDER BY seq DESC LIMIT 50").stream().map(Row::map).toList(),
                "channels", channels.values().stream().map(c -> Map.of("id", c.spec().id(), "name", c.spec().name(), "blocked", c.spec().blocked() != null,
                        "paused", health.paused(c.spec().id(), now), "successRate", health.successRate(c.spec().id()))).toList(),
                "balanced", db.query("SELECT COALESCE(SUM(amount),0) b FROM ledger").getFirst().dec("b").signum() == 0);
    }

    // ── 工具 ─────────────────────────────────────────────────

    private void event(Tx t, String id, String type, String detail) throws SQLException {
        t.run("INSERT INTO events(payment_id,at,type,detail) VALUES(?,?,?,?)", id, clock.now(), type, cut(detail, 1000));
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static <T> T read(String json, TypeReference<T> type) {
        try {
            return JSON.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
