package com.minibot.control.container

import com.minibot.control.api.DeploymentComponentOption
import com.minibot.control.api.DeploymentImageOption
import com.minibot.control.api.DeploymentOptionsResponse
import com.minibot.control.api.ResourcePreset
import org.slf4j.LoggerFactory

class DeploymentCatalog(
    private val imageRegistry: String = "ghcr.io/lisir2002/minibot-base",
    private val registryUsername: String? = null,
    private val registryToken: String? = null,
    private val tagsProvider: (String) -> Set<String>? = { reference ->
        RegistryTagProbe.list(reference, registryUsername, registryToken)
    },
    private val cacheTtlMs: Long = 300_000,
) {
    private val logger = LoggerFactory.getLogger(DeploymentCatalog::class.java)

    @Volatile
    private var cachedTags: Set<String>? = null

    @Volatile
    private var cachedAtMs: Long = 0

    fun options(): DeploymentOptionsResponse {
        val knownTags = availableTags()
        val images = allImages().filter { image ->
            // 探测不到标签时退回完整列表：宁可多给几个选项，也不要在网络抖动时把界面清空。
            knownTags == null || knownTags.isEmpty() || image.id in knownTags
        }
        if (knownTags != null && images.isEmpty()) {
            logger.warn("Registry has no matching image for {}, deploy options will be empty", imageRegistry)
        }

        return DeploymentOptionsResponse(
            images = images,
            components = components(),
            packageManagers = listOf(
                "apt",
                "apk",
                "npm",
                "pnpm",
                "yarn",
                "pip",
                "uv",
                "cargo",
                "gem",
                "composer",
                "go",
            ),
            presets = presets(),
        )
    }

    private fun allImages(): List<DeploymentImageOption> {
        val distros = listOf(
            "debian" to "Debian stable",
            "ubuntu" to "Ubuntu LTS",
            "alpine" to "Alpine",
        )
        val architectures = listOf("amd64", "arm64")
        return distros.flatMap { (distro, display) ->
            architectures.map { architecture ->
                DeploymentImageOption(
                    id = "$distro-$architecture",
                    displayName = "$display / $architecture",
                    imageRef = "$imageRegistry:$distro-$architecture",
                    architecture = architecture,
                    distro = distro,
                )
            }
        }
    }

    /** 返回镜像仓库里真实存在的标签；读取失败返回 null。缓存一段时间，避免每次打开页面都访问仓库。 */
    @Synchronized
    private fun availableTags(): Set<String>? {
        val now = System.currentTimeMillis()
        val cached = cachedTags
        if (cached != null && now - cachedAtMs < cacheTtlMs) return cached

        val probed = tagsProvider(imageRegistry)
        // 探测失败但之前成功过，继续用上一次结果，避免选项突然消失。
        val resolved = probed ?: cached
        if (resolved == null) return null

        cachedTags = resolved
        cachedAtMs = now
        return resolved
    }

    private fun presets(): List<ResourcePreset> = listOf(
        ResourcePreset(
            id = "small",
            displayName = "小 / 1C 1G",
            resourcePolicy = ResourcePolicy(cpuCores = 1.0, memoryMb = 1024, diskMb = 10240),
        ),
        ResourcePreset(
            id = "medium",
            displayName = "中 / 2C 2G",
            resourcePolicy = ResourcePolicy(cpuCores = 2.0, memoryMb = 2048, diskMb = 20480),
        ),
        ResourcePreset(
            id = "large",
            displayName = "大 / 4C 4G",
            resourcePolicy = ResourcePolicy(cpuCores = 4.0, memoryMb = 4096, diskMb = 40960),
        ),
    )

    private fun components(): List<DeploymentComponentOption> = listOf(
        DeploymentComponentOption("node", "Node.js", "runtime", "Node.js 运行时与 npm"),
        DeploymentComponentOption("python", "Python", "runtime", "Python 运行时与 pip"),
        DeploymentComponentOption("jdk", "JDK", "runtime", "OpenJDK 运行时"),
        DeploymentComponentOption("android-sdk", "Android SDK", "mobile", "Android 构建工具与平台"),
        DeploymentComponentOption("flutter", "Flutter", "mobile", "Flutter SDK"),
        DeploymentComponentOption("go", "Go", "runtime", "Go 工具链"),
        DeploymentComponentOption("rust", "Rust", "runtime", "Rust 工具链"),
        DeploymentComponentOption("php", "PHP", "runtime", "PHP 运行时与 Composer"),
    )
}
