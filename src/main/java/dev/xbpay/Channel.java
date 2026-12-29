package dev.xbpay;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

/** 支付通道。报文以 XML 字符串进出，换成真实通道时只需替换实现。 */
public interface Channel {
    ChannelSpec spec();

    /** 发送 pacs.008，返回 pacs.002。通道必须按 TxId 去重。抛出 Timeout 时结果未知。 */
    String send(String creditTransfer) throws Timeout;

    /** 用 pacs.028 查询；空表示通道当前没有这笔记录，注意这不代表它以后不会到。 */
    Optional<String> query(String statusRequest) throws Timeout;

    /**
     * 作废一笔交易。返回 true 表示通道承诺：此后即使原报文迟到也不会执行。
     * 返回 false 表示已受理或已结算，不可撤销。（真实网络中对应 camt.056 / camt.029。）
     */
    boolean cancel(String txId) throws Timeout;

    /** 待处理的 pacs.004 退汇报文；可能重复送达。 */
    List<String> returns();

    /** 某时段内结算的明细，用于对账。 */
    List<StatementLine> statement(long from, long to);

    record StatementLine(String txId, BigDecimal amount, String currency, long settledAt) {
    }

    final class Timeout extends Exception {
        private static final long serialVersionUID = 1L;

        public Timeout() {
            super("通道响应超时");
        }
    }
}
