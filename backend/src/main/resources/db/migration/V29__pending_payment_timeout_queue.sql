-- 超时扫描按进入待支付状态的时间和订单号取下一批，避免排序全部历史订单。
CREATE INDEX idx_trade_orders_pending_payment_timeout
    ON trade_orders (updated_at, id)
    WHERE status = 'PENDING_PAYMENT';
