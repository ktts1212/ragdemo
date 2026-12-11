-- P2-D2b-A: server-trusted conversation ownership for evidence validation.
-- Additive; historical conversations are backfilled only when a run proves ownership.

ALTER TABLE chat_conversations ADD COLUMN IF NOT EXISTS principal_id VARCHAR(128);

UPDATE chat_conversations c
SET principal_id = src.principal_id
FROM (
    SELECT conversation_id, MIN(principal_id) AS principal_id, COUNT(DISTINCT principal_id) AS owners
    FROM agent_runs
    WHERE principal_id IS NOT NULL AND conversation_id IS NOT NULL
    GROUP BY conversation_id
) src
WHERE c.id = src.conversation_id AND c.principal_id IS NULL AND src.owners = 1;


CREATE INDEX IF NOT EXISTS idx_conversations_principal
    ON chat_conversations (principal_id);
