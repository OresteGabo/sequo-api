create index idx_payment_webhook_reconciliation_due
    on payment_webhook_events (reconciliation_status, reconciled_at, received_at);
