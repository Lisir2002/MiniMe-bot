package com.minibot.control.plugin

import java.nio.file.Path

/**
 * 插件在容器内与宿主机卷上的固定位置。
 *
 * 一套插件同时有两个身份：容器内路径给插件进程用，宿主路径给控制面用（解包、读日志、比对指纹），
 * 两者指向同一份文件，因为 `.minibot` 目录从 profile 卷挂进容器。
 *
 * 容器内的 `.minibot` 固定挂在 root 的家目录下（`/root/.minibot`），与全局技能、
 * 工具日志用同一套挂载，插件和技能看到的是同一个 `.minibot`。
 * 容器进程实际以 `0:1000` 运行，exec 的身份就是 root，所以这里不能按 HOME 环境变量拼。
 */
object PluginPaths {
    /** 容器内 `.minibot` 的根：与全局技能、工具日志共用同一个挂载点。 */
    const val CONTAINER_MINIBOT = "/root/.minibot"
    /** 容器默认家目录，仅用于告诉插件"用户的 HOME 在哪"，不代表 `.minibot` 在该目录下。 */
    const val DEFAULT_CONTAINER_HOME = "/home/minibot"
    const val CONTAINER_WORKSPACE = "/workspace"

    fun containerRoot(): String = "$CONTAINER_MINIBOT/plugins"
    fun containerDir(pluginId: String): String = "${containerRoot()}/$pluginId"
    fun containerAppDir(pluginId: String): String = "${containerDir(pluginId)}/app"
    fun containerDataDir(pluginId: String): String = "${containerDir(pluginId)}/data"
    fun containerLogFile(pluginId: String): String = "${containerDir(pluginId)}/plugin.log"

    fun hostRoot(minibotHome: Path): Path = minibotHome.resolve("plugins")
    fun hostDir(minibotHome: Path, pluginId: String): Path = hostRoot(minibotHome).resolve(pluginId)
    fun hostAppDir(minibotHome: Path, pluginId: String): Path = hostDir(minibotHome, pluginId).resolve("app")
    fun hostDataDir(minibotHome: Path, pluginId: String): Path = hostDir(minibotHome, pluginId).resolve("data")
    fun hostLogFile(minibotHome: Path, pluginId: String): Path = hostDir(minibotHome, pluginId).resolve("plugin.log")
}
