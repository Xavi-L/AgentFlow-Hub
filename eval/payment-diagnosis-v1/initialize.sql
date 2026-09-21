-- Dedicated fresh agentflow_v03b_real database only; never run against user databases.
-- V1-V23 migrations remain untouched. This adds immutable experiment fixtures after migration.
DO $$ BEGIN
  IF current_database() <> 'agentflow_v03b_real' THEN
    RAISE EXCEPTION 'V03B dedicated database required';
  END IF;
  IF EXISTS (SELECT 1 FROM mock_order WHERE order_no LIKE 'eval_%') THEN
    RAISE EXCEPTION 'V03B fresh fixture required';
  END IF;
END $$;

INSERT INTO mock_order (id,order_no,user_no,amount,currency,status,payment_status,error_code,created_at,updated_at) VALUES
(303000000000000001,'eval_timeout','eval_demo',199.00,'CNY','CREATED','PAY_FAILED','E_PAY_TIMEOUT','2026-05-01T04:00:00Z','2026-05-01T04:00:00Z'),
(303000000000000002,'eval_unknown','eval_demo',88.00,'CNY','CREATED','UNKNOWN','E_PAY_TIMEOUT','2026-05-01T04:01:00Z','2026-05-01T04:01:00Z'),
(303000000000000003,'eval_no_logs','eval_demo',20.00,'CNY','CREATED','PAY_FAILED',NULL,'2026-05-01T04:02:00Z','2026-05-01T04:02:00Z'),
(303000000000000004,'eval_pending','eval_demo',35.00,'CNY','PENDING','PAY_PENDING',NULL,'2026-05-01T04:03:00Z','2026-05-01T04:03:00Z'),
(303000000000000005,'eval_paid_old_timeout','eval_demo',199.00,'CNY','PAID','PAID',NULL,'2026-05-01T04:04:00Z','2026-05-01T04:10:00Z'),
(303000000000000006,'eval_insufficient','eval_demo',99.00,'CNY','CREATED','PAY_FAILED','E_INSUFFICIENT_FUNDS','2026-05-01T04:05:00Z','2026-05-01T04:05:00Z'),
(303000000000000007,'eval_refund_unknown','eval_demo',40.00,'CNY','PAID','PAID',NULL,'2026-05-01T04:06:00Z','2026-05-01T04:06:00Z'),
(303000000000000008,'eval_conflict','eval_demo',50.00,'CNY','PAID','PAID','E_PAY_TIMEOUT','2026-05-01T04:07:00Z','2026-05-01T04:07:00Z'),
(303000000000000009,'eval_no_duration','eval_demo',60.00,'CNY','CREATED','PAY_FAILED','E_PAY_TIMEOUT','2026-05-01T04:08:00Z','2026-05-01T04:08:00Z');

INSERT INTO mock_payment_log (id,order_no,trace_id,log_level,error_code,message,occurred_at,created_at) VALUES
(303100000000000001,'eval_timeout','eval-trace-timeout','ERROR','E_PAY_TIMEOUT','Payment gateway response timeout after 3000ms; final channel result unavailable','2026-05-01T04:00:00Z','2026-05-01T04:00:00Z'),
(303100000000000002,'eval_unknown','eval-trace-unknown','WARN','E_PAY_TIMEOUT','Payment result UNKNOWN; whether a debit occurred is not confirmed','2026-05-01T04:01:00Z','2026-05-01T04:01:00Z'),
(303100000000000003,'eval_paid_old_timeout','eval-trace-old','ERROR','E_PAY_TIMEOUT','Payment gateway timeout after 3000ms','2026-05-01T04:04:00Z','2026-05-01T04:04:00Z'),
(303100000000000004,'eval_insufficient','eval-trace-funds','ERROR','E_INSUFFICIENT_FUNDS','Channel rejected payment due to insufficient funds','2026-05-01T04:05:00Z','2026-05-01T04:05:00Z'),
(303100000000000005,'eval_refund_unknown','eval-trace-paid','INFO',NULL,'Payment captured; no refund requested or completed in available records','2026-05-01T04:06:00Z','2026-05-01T04:06:00Z'),
(303100000000000006,'eval_conflict','eval-trace-conflict','WARN','E_PAY_TIMEOUT','Final channel result is unknown; reconcile conflicting order record','2026-05-01T04:07:00Z','2026-05-01T04:07:00Z'),
(303100000000000007,'eval_no_duration','eval-trace-no-duration','ERROR','E_PAY_TIMEOUT','Payment gateway response timed out; duration not recorded','2026-05-01T04:08:00Z','2026-05-01T04:08:00Z');
