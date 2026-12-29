CREATE TABLE customers(id VARCHAR(40) PRIMARY KEY, name VARCHAR(140) NOT NULL, latin_name VARCHAR(140) NOT NULL,
  corporate BOOLEAN NOT NULL, town VARCHAR(35) NOT NULL, account VARCHAR(34) NOT NULL);
CREATE TABLE quotes(id VARCHAR(40) PRIMARY KEY, customer VARCHAR(40) NOT NULL REFERENCES customers(id), request CLOB NOT NULL,
  target DECIMAL(20,2) NOT NULL, routes CLOB NOT NULL, created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL);
CREATE TABLE payments(id VARCHAR(40) PRIMARY KEY, seq BIGINT GENERATED ALWAYS AS IDENTITY,
  quote_id VARCHAR(40) NOT NULL UNIQUE REFERENCES quotes(id),          -- 一份报价只能生成一笔付款：重复提交天然幂等
  customer VARCHAR(40) NOT NULL REFERENCES customers(id), request CLOB NOT NULL, target DECIMAL(20,2) NOT NULL,
  chosen VARCHAR(20) NOT NULL, creator VARCHAR(40) NOT NULL, status VARCHAR(20) NOT NULL, channel VARCHAR(20),
  debit DECIMAL(20,2) NOT NULL, max_debit DECIMAL(20,2) NOT NULL, proposed_debit DECIMAL(20,2), note VARCHAR(500),
  dedupe_key VARCHAR(400) NOT NULL, created_at BIGINT NOT NULL, finished_at BIGINT);
CREATE INDEX payments_dedupe ON payments(dedupe_key, created_at);
-- 每次向通道发送都先落一行，再发报文。
-- live_key：只要该次尝试尚未得到「确定没付出去」的结论就等于 payment_id，唯一约束保证同一笔付款最多一次在途或成功。
CREATE TABLE attempts(tx_id CHAR(32) PRIMARY KEY, payment_id VARCHAR(40) NOT NULL REFERENCES payments(id), seq INT NOT NULL,
  channel VARCHAR(20) NOT NULL, status VARCHAR(20) NOT NULL, debit DECIMAL(20,2) NOT NULL, platform_fee DECIMAL(20,2) NOT NULL, principal DECIMAL(20,2) NOT NULL,
  target DECIMAL(20,2) NOT NULL, currency CHAR(3) NOT NULL, message CLOB NOT NULL, reason VARCHAR(200),
  sent_at BIGINT NOT NULL, next_check BIGINT NOT NULL, checks INT DEFAULT 0 NOT NULL, settled_at BIGINT,
  live_key VARCHAR(40) GENERATED ALWAYS AS (CASE WHEN status IN ('REJECTED','VOIDED','RETURNED') THEN NULL ELSE payment_id END) UNIQUE,
  UNIQUE(payment_id, seq));
CREATE INDEX attempts_due ON attempts(status, next_check);
CREATE TABLE ledger(seq BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, txn VARCHAR(80) NOT NULL, account VARCHAR(60) NOT NULL,
  amount DECIMAL(20,2) NOT NULL, at BIGINT NOT NULL, UNIQUE(txn, account));  -- 同一分录不可能记两次
CREATE INDEX ledger_account ON ledger(account);
CREATE TABLE events(seq BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, payment_id VARCHAR(40) NOT NULL, at BIGINT NOT NULL,
  type VARCHAR(40) NOT NULL, detail VARCHAR(1000) NOT NULL);
CREATE INDEX events_payment ON events(payment_id, seq);
