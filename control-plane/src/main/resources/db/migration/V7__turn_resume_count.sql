-- 控制面重启后需要知道同一个轮次已经续跑过几次，
-- 超过上限就落 INTERRUPTED，避免某个轮次反复把进程带崩。
ALTER TABLE turns
    ADD COLUMN IF NOT EXISTS resume_count INTEGER NOT NULL DEFAULT 0;
