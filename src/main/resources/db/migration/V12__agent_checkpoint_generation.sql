-- V12: Agent Checkpoint 执行代际保护（P1-Final-F2，唯一安装来源）
-- 机制：BEFORE INSERT 触发器在**同一事务**内锁定 agent_runs 行；
--       写入方的执行代际来自 Checkpoint 状态内 agentFencingToken（随状态快照持久化，
--       与写入线程无关 ⇒ 不依赖 Session 变量/ThreadLocal 跨线程传播）。
-- fail-closed：映射到 RUNNING 的 Agent Run 时，缺少/非法/过期 Token 一律拒绝。
-- 兼容：非 Agent 线程（thread_name 不映射 agent_runs）不校验；非 RUNNING 的历史/引擎
--       写入仅在显式携带不匹配 Token 时拒绝。

DO $$
BEGIN
    IF to_regclass('public.lg4jcheckpoint') IS NULL THEN
        RETURN;  -- 全新库：LG4J 表尚未由 Saver 创建，稍后由安装器执行同一脚本
    END IF;

    EXECUTE 'ALTER TABLE lg4jcheckpoint ADD COLUMN IF NOT EXISTS run_generation BIGINT';

    EXECUTE $fn$
        CREATE OR REPLACE FUNCTION lg4j_checkpoint_fence() RETURNS trigger AS $body$
        DECLARE
            ar RECORD;
            writer_token TEXT;
        BEGIN
            SELECT a.fencing_token, a.status, a.lease_owner, a.lease_expires_at,
                   a.cancel_requested_at, a.deadline_at
              INTO ar
              FROM agent_runs a
              JOIN lg4jthread t ON t.thread_name = 'agent-' || a.run_id
             WHERE t.thread_id = NEW.thread_id
             FOR UPDATE OF a;

            IF NOT FOUND THEN
                RETURN NEW;  -- 非 Agent 图（ingestion-*/PoC）不参与该保护
            END IF;

            writer_token := NEW.state_data::jsonb ->> 'agentFencingToken';

            IF ar.status = 'RUNNING' THEN
                IF writer_token IS NULL OR writer_token !~ '^[0-9]+$' THEN
                    RAISE EXCEPTION 'CHECKPOINT_REJECTED_TOKEN_MISSING: run=%', ar.fencing_token;
                END IF;
                IF writer_token::BIGINT <> ar.fencing_token THEN
                    RAISE EXCEPTION 'CHECKPOINT_REJECTED_STALE_GENERATION: writer=% current=%',
                        writer_token, ar.fencing_token;
                END IF;
                IF ar.cancel_requested_at IS NOT NULL THEN
                    RAISE EXCEPTION 'CHECKPOINT_REJECTED_CANCELLED';
                END IF;
                IF ar.deadline_at IS NOT NULL AND ar.deadline_at <= NOW() THEN
                    RAISE EXCEPTION 'CHECKPOINT_REJECTED_TIMEOUT';
                END IF;
                IF ar.lease_owner IS NULL OR ar.lease_expires_at IS NULL OR ar.lease_expires_at < NOW() THEN
                    RAISE EXCEPTION 'CHECKPOINT_REJECTED_LEASE_EXPIRED';
                END IF;
            ELSIF writer_token IS NOT NULL AND writer_token ~ '^[0-9]+$'
                  AND writer_token::BIGINT <> ar.fencing_token THEN
                RAISE EXCEPTION 'CHECKPOINT_REJECTED_STALE_GENERATION: writer=% current=%',
                    writer_token, ar.fencing_token;
            END IF;

            NEW.run_generation := ar.fencing_token;
            RETURN NEW;
        END;
        $body$ LANGUAGE plpgsql
    $fn$;

    EXECUTE 'DROP TRIGGER IF EXISTS trg_lg4j_checkpoint_fence ON lg4jcheckpoint';
    EXECUTE 'CREATE TRIGGER trg_lg4j_checkpoint_fence BEFORE INSERT ON lg4jcheckpoint '
         || 'FOR EACH ROW EXECUTE FUNCTION lg4j_checkpoint_fence()';
    EXECUTE 'CREATE INDEX IF NOT EXISTS idx_lg4jcheckpoint_thread_generation '
         || 'ON lg4jcheckpoint (thread_id, run_generation, saved_at DESC)';
END
$$;
