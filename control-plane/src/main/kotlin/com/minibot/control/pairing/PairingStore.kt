package com.minibot.control.pairing

import java.time.Instant

interface PairingStore {
    fun ensureServer(serverName: String, timezone: String): String

    fun seedPairingToken(tokenHash: String, expiresAt: Instant)

    fun activeDevice(): DeviceRecord?

    fun claimDevice(
        device: DeviceRecord,
        tokenHash: String,
        now: Instant,
    ): ClaimStoreResult

    fun findDeviceByTokenHash(tokenHash: String): DeviceRecord?

    /** 撤销当前绑定设备，返回受影响的行数。用于服务器本地换绑。 */
    fun revokeActiveDevice(): Int
}
