-- 云端上下文压缩：只追加压缩检查点，不改写、不删除原始消息。
-- 模型上下文由「最新摘要 + 截断点之后的消息」组成，UI 与搜索仍看到完整历史。

-- 旧消息按创建时间回填稳定顺序：直接 ADD COLUMN BIGSERIAL 会让已有行的 seq
-- 取决于物理扫描顺序，压缩截断点可能错位。这里显式回填后再接管新增消息。
ALTER TABLE messages ADD COLUMN IF NOT EXISTS seq BIGINT;
CREATE SEQUENCE IF NOT EXISTS messages_seq_seq;

WITH ordered AS (
    SELECT id, row_number() OVER (ORDER BY created_at ASC, id ASC) AS rn
    FROM messages
    WHERE seq IS NULL
)
UPDATE messages m
SET seq = ordered.rn
FROM ordered
WHERE m.id = ordered.id;

SELECT setval(
    'messages_seq_seq',
    GREATEST((SELECT COALESCE(MAX(seq), 0) FROM messages), 1),
    true
);

ALTER TABLE messages ALTER COLUMN seq SET DEFAULT nextval('messages_seq_seq');
ALTER TABLE messages ALTER COLUMN seq SET NOT NULL;
CREATE INDEX IF NOT EXISTS idx_messages_session_seq
    ON messages (session_id, seq);

ALTER TABLE sessions ADD COLUMN IF NOT EXISTS compaction_model_binding_id TEXT;

ALTER TABLE model_calls ADD COLUMN IF NOT EXISTS kind TEXT NOT NULL DEFAULT 'chat';

CREATE TABLE IF NOT EXISTS session_compactions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    session_id UUID NOT NULL REFERENCES sessions (id) ON DELETE CASCADE,
    summary TEXT NOT NULL,
    covers_message_id UUID REFERENCES messages (id) ON DELETE CASCADE,
    covers_seq BIGINT NOT NULL DEFAULT 0,
    covered_message_count INTEGER NOT NULL DEFAULT 0,
    tokens_before INTEGER NOT NULL DEFAULT 0,
    tokens_after INTEGER NOT NULL DEFAULT 0,
    summary_tokens INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_session_compactions_session
    ON session_compactions (session_id, created_at DESC);
