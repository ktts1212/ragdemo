-- V11: Agent Durable Run 生命周期（P1-C）
-- 新增：绝对截止时间、取消请求、恢复次数；状态机扩展 TIMED_OUT / CANCELLED。
-- 只新增列/宽化约束，不改既有数据；旧记录 deadline_at/cancel_requested_at 为 NULL（语义：无限制/未请求取消）。

ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS deadline_at TIMESTAMP;
ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS cancel_requested_at TIMESTAMP;
ALTER TABLE agent_runs ADD COLUMN IF NOT EXISTS resume_count INTEGER NOT NULL DEFAULT 0;

ALTER TABLE agent_runs DROP CONSTRAINT IF EXISTS agent_runs_status_check;
ALTER TABLE agent_runs ADD CONSTRAINT agent_runs_status_check
    CHECK (status IN ('CREATED', 'RUNNING', 'INTERRUPTED', 'COMPLETED', 'FAILED', 'TIMED_OUT', 'CANCELLED'));

CREATE INDEX IF NOT EXISTS idx_agent_runs_deadline ON agent_runs (status, deadline_at);
CREATE INDEX IF NOT EXISTS idx_agent_runs_cancel ON agent_runs (status, cancel_requested_at);
