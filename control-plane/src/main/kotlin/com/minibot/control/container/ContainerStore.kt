package com.minibot.control.container

interface ContainerStore {
    fun createProfile(profile: ContainerProfile): ContainerProfile

    fun findProfile(profileId: String): ContainerProfile?

    fun listProfiles(): List<ContainerProfile>

    fun findInstance(profileId: String): ContainerInstance?

    fun saveInstance(instance: ContainerInstance)

    fun updateInstance(
        profileId: String,
        phase: ContainerPhase,
        containerId: String? = null,
        lastError: String? = null,
        pauseReason: String? = null,
    )

    /**
     * 状态跃迁的唯一入口：只有当前阶段在 [from] 内才允许改成 [to]。
     *
     * 返回 true 表示本次调用抢到了跃迁权。多个实例或并发请求同时操作同一个容器时，
     * 只有拿到这一行的调用方继续往下做，其余立刻失败退出，不需要额外的分布式锁。
     */
    fun transition(
        profileId: String,
        from: Set<ContainerPhase>,
        to: ContainerPhase,
        containerId: String? = null,
        lastError: String? = null,
        pauseReason: String? = null,
    ): Boolean {
        val current = findInstance(profileId) ?: return false
        if (current.phase !in from) return false
        updateInstance(profileId, to, containerId, lastError, pauseReason)
        return true
    }

    /** 刷新最近活动时间；空闲自动暂停据此判断容器是否真的没人用。 */
    fun touchActivity(profileId: String) {
        findInstance(profileId)?.let { updateInstance(profileId, it.phase) }
    }

    /** 记录镜像的不可变引用；部署时写一次，之后建容器都按它固定运行时。 */
    fun updateImageDigest(profileId: String, digest: String?) {
        val profile = findProfile(profileId) ?: return
        replaceProfile(profile.copy(imageDigest = digest))
    }

    /** 标记归档；记录与卷保留，等保留期结束再销毁。 */
    fun markArchived(profileId: String, archivedAt: String) {
        val profile = findProfile(profileId) ?: return
        replaceProfile(profile.copy(archivedAt = archivedAt))
    }

    /** 撤销归档；恢复可用时清掉归档时间。 */
    fun clearArchived(profileId: String) {
        val profile = findProfile(profileId) ?: return
        if (profile.archivedAt == null) return
        replaceProfile(profile.copy(archivedAt = null))
    }

    /** 覆盖 profile 的可变字段；实现必须只更新这一行，不能级联删除关联记录。 */
    fun replaceProfile(profile: ContainerProfile)

    fun setPinned(profileId: String, pinned: Boolean)

    fun deleteProfile(profileId: String)
}
