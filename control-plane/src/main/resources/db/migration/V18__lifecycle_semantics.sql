-- 容器生命周期分层：暂停（可随时启动）、归档（保留记录与卷，超期销毁）、销毁（立即清除）。
-- 归档不再物理删除 profile，因此需要记录归档时间，回收器按它计算保留期。
ALTER TABLE container_profiles
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ;

-- 工作区跟随容器归档：归档期间记录保留，会话的工作区归属不会因此断链。
ALTER TABLE workspaces
    ADD COLUMN IF NOT EXISTS archived_at TIMESTAMPTZ;

-- 暂停原因：手动暂停与空闲自动暂停对用户是两件事，界面文案要能区分。
ALTER TABLE container_instances
    ADD COLUMN IF NOT EXISTS pause_reason TEXT;

-- 空闲判定依赖最近活动时间；历史上从未写过活动的运行中实例先补一个起点，
-- 否则它们会被判成"永远空闲"而在第一次回收时就停掉。
UPDATE container_instances
SET last_activity_at = COALESCE(last_activity_at, updated_at)
WHERE phase = 'RUNNING'
  AND last_activity_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_container_instances_running_activity
    ON container_instances (last_activity_at)
    WHERE phase = 'RUNNING';

CREATE INDEX IF NOT EXISTS idx_container_profiles_archived
    ON container_profiles (archived_at)
    WHERE archived_at IS NOT NULL;

-- 回合检查点会随每轮对话增长，回收器按更新时间清理陈旧记录。
CREATE INDEX IF NOT EXISTS idx_turn_checkpoints_updated
    ON turn_checkpoints (updated_at);
