package dev.xbpay;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 通道模拟器：自带独立账本，可注入真实环境里常见的故障。 */
public final class SimulatedChannel implements Channel {
    public enum Fault {
        NONE("正常"),
        CHANNEL_REJECT("通道拒绝（对方行离线）"),
        ACCOUNT_REJECT("收款账户已注销"),
        TIMEOUT_EXECUTED("超时，但款已付出"),
        TIMEOUT_LOST("超时，报文丢失"),
        TIMEOUT_LATE("超时，报文迟到"),
        RETURNED_LATER("到账后退汇"),
        STATEMENT_MISSING("对账单漏记"),
        STATEMENT_AMOUNT("对账单金额不符");

        public final String label;

        Fault(String label) {
            this.label = label;
        }
    }

    private static final class Entry {
        final Iso20022.Transfer transfer;
        final long settleAt;
        final String rejectReason;
        final Fault fault;

        Entry(Iso20022.Transfer transfer, long settleAt, String rejectReason, Fault fault) {
            this.transfer = transfer;
            this.settleAt = settleAt;
            this.rejectReason = rejectReason;
            this.fault = fault;
        }
    }

    private record Late(String message, long arrivesAt) {
    }

    private static final long LATE_BY = 300;
    private static final long RETURN_AFTER = 3600;
    private final ChannelSpec spec;
    private final SimClock clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Set<String> voided = new HashSet<>();
    private final List<Late> late = new ArrayList<>();
    private final Deque<Fault> faults = new ArrayDeque<>();

    public SimulatedChannel(ChannelSpec spec, SimClock clock) {
        this.spec = spec;
        this.clock = clock;
    }

    @Override
    public ChannelSpec spec() {
        return spec;
    }

    /** 让接下来收到的一笔新交易出现指定故障。 */
    public synchronized void inject(Fault fault) {
        if (fault == Fault.NONE) faults.clear();
        else faults.add(fault);
    }

    public synchronized Fault nextFault() {
        return faults.isEmpty() ? Fault.NONE : faults.peek();
    }

    @Override
    public synchronized String send(String message) throws Timeout {
        deliverLate();
        String txId = Iso20022.parseTransfer(message).txId();
        if (entries.containsKey(txId) || voided.contains(txId)) return report(txId);
        Fault fault = faults.isEmpty() ? Fault.NONE : faults.poll();
        switch (fault) {
            case TIMEOUT_LOST -> throw new Timeout();
            case TIMEOUT_LATE -> {
                late.add(new Late(message, clock.now() + LATE_BY));
                throw new Timeout();
            }
            case TIMEOUT_EXECUTED -> {
                accept(message, fault);
                throw new Timeout();
            }
            default -> {
                accept(message, fault);
                return report(txId);
            }
        }
    }

    private void accept(String message, Fault fault) {
        Iso20022.Transfer t = Iso20022.parseTransfer(message);
        if (voided.contains(t.txId())) return; // 已作废的交易，迟到也不执行
        String reject = switch (fault) {
            case CHANNEL_REJECT -> "AB08";
            case ACCOUNT_REJECT -> "AC04";
            default -> null;
        };
        entries.putIfAbsent(t.txId(), new Entry(t, spec.settlesAt(clock.now()), reject, fault));
    }

    private void deliverLate() {
        late.removeIf(l -> {
            if (l.arrivesAt() > clock.now()) return false;
            accept(l.message(), Fault.NONE);
            return true;
        });
    }

    private String report(String txId) {
        Entry e = entries.get(txId);
        String status = e == null || e.rejectReason != null ? "RJCT" : settled(e) ? "ACSC" : "ACSP";
        String reason = e == null ? "CUST" : e.rejectReason; // CUST：应客户要求已作废
        return Iso20022.statusReport(new Iso20022.Status(txId, status, reason), clock.now());
    }

    private boolean settled(Entry e) {
        return e.rejectReason == null && clock.now() >= e.settleAt;
    }

    @Override
    public synchronized Optional<String> query(String statusRequest) {
        deliverLate();
        String txId = Iso20022.parseStatusRequest(statusRequest);
        return entries.containsKey(txId) || voided.contains(txId) ? Optional.of(report(txId)) : Optional.empty();
    }

    @Override
    public synchronized boolean cancel(String txId) {
        deliverLate();
        if (entries.containsKey(txId)) return false;
        voided.add(txId);
        return true;
    }

    private boolean returned(Entry e) {
        return e.fault == Fault.RETURNED_LATER && clock.now() >= e.settleAt + RETURN_AFTER;
    }

    @Override
    public synchronized List<String> returns() {
        return entries.values().stream().filter(this::returned)
                .map(e -> Iso20022.paymentReturn(new Iso20022.Return(e.transfer.txId(), e.transfer.amount(), e.transfer.currency(), "AC04"), clock.now()))
                .toList();
    }

    @Override
    public synchronized List<StatementLine> statement(long from, long to) {
        deliverLate();
        return entries.values().stream()
                .filter(e -> settled(e) && e.settleAt >= from && e.settleAt < to && e.fault != Fault.STATEMENT_MISSING)
                .map(e -> new StatementLine(e.transfer.txId(),
                        e.fault == Fault.STATEMENT_AMOUNT ? e.transfer.amount().subtract(BigDecimal.ONE) : e.transfer.amount(),
                        e.transfer.currency(), e.settleAt))
                .toList();
    }

    /** 仅供测试核对：真正付出且未退回的交易。 */
    synchronized List<String> paidOut() {
        deliverLate();
        return entries.values().stream().filter(e -> settled(e) && !returned(e)).map(e -> e.transfer.txId()).toList();
    }
}
