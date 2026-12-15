package com.minibot.control.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 清单校验失败；[code] 会原样回给设置页，界面按码给文案。 */
class PluginManifestException(val code: String, override val message: String) : RuntimeException(message)

/** 清单里的本地化文本：`default` 与可选中文。 */
data class PluginText(
    val default: String,
    val zh: String? = null,
) {
    /** 云端界面统一说中文，有中文就优先，缺失时退回默认语言。 */
    fun resolve(): String = zh?.takeIf { it.isNotBlank() } ?: default
}

/** 插件声明的 AI 工具；[inputSchemaPath] 是包内相对路径，读取时再校验。 */
data class PluginToolDecl(
    val id: String,
    val title: PluginText,
    val description: PluginText,
    val inputSchemaPath: String,
    val handler: String,
)

data class PluginRuntimeDecl(
    val type: String,
    val entry: String,
    val command: List<String> = emptyList(),
)

/**
 * 云端可用的插件清单子集。
 *
 * 只解析云端真正能执行的部分：工具与进程运行时。界面挂载点、浮层、主题、补全、
 * 语言服务器、Shizuku 这些依赖手机界面的贡献在云端不生效，声明了也照常忽略，
 * 由设置页统一提示"仅本地可用"，避免同一份包在两端报不同的错。
 */
data class PluginManifest(
    val id: String,
    val name: PluginText,
    val description: PluginText,
    val version: String,
    val publisher: String,
    val license: String,
    val icon: String?,
    val pluginApi: String,
    val runtime: PluginRuntimeDecl?,
    val tools: List<PluginToolDecl>,
    /** 清单里存在但云端不支持的贡献类型，用于界面提示。 */
    val unsupportedContributions: List<String>,
) {
    val requiresRuntime: Boolean get() = tools.isNotEmpty()
}

object PluginManifestParser {
    const val FILE_NAME = "plugin.json"

    private val ID = Regex("^[a-z][a-z0-9-]{0,31}\\.[a-z][a-z0-9-]{0,31}$")
    private val VERSION = Regex("^\\d+\\.\\d+\\.\\d+([-+][0-9A-Za-z.-]+)?$")
    private val LOCAL_ID = Regex("^[A-Za-z][A-Za-z0-9_-]{0,63}$")
    private val HANDLER = Regex("^[A-Za-z][A-Za-z0-9_.-]{0,63}$")
    private val PACKAGE_PATH = Regex("^(?!/)(?!.*\\.\\.)(?!.*\\\\)[^\\u0000]+$")

    private val KNOWN_CONTRIBUTIONS = setOf(
        "configPage",
        "themes",
        "skills",
        "agents",
        "languages",
        "completions",
        "languageServers",
        "mcp",
        "tools",
        "hooks",
        "uiEntries",
        "workspaceTools",
        "providers",
        "executionBackends",
        "workflows",
        "sessions",
        "shizuku",
        "backup",
        "modelAccess",
        "overlay",
    )

    /** 云端不执行的贡献：依赖手机界面、系统权限或宿主编辑器。 */
    private val CLOUD_UNSUPPORTED = setOf(
        "themes",
        "languages",
        "completions",
        "languageServers",
        "uiEntries",
        "workspaceTools",
        "shizuku",
        "backup",
        "overlay",
        "configPage",
    )

    fun parse(json: JsonObject): PluginManifest {
        val manifestVersion = json.intOrNull("manifestVersion")
        if (manifestVersion != 1) {
            throw PluginManifestException("unsupported_manifest", "清单版本必须是 1，实际为 ${manifestVersion ?: "缺失"}")
        }
        val id = json.text("id")
            ?: throw PluginManifestException("invalid_manifest", "清单缺少 id")
        if (!ID.matches(id)) {
            throw PluginManifestException("invalid_manifest", "插件 id 必须形如 publisher.name，全部小写：$id")
        }
        val version = json.text("version")
            ?: throw PluginManifestException("invalid_manifest", "清单缺少 version")
        if (!VERSION.matches(version)) {
            throw PluginManifestException("invalid_manifest", "版本号必须是语义化版本：$version")
        }
        val engines = json["engines"] as? JsonObject
            ?: throw PluginManifestException("invalid_manifest", "清单缺少 engines.pluginApi")
        val pluginApi = engines.text("pluginApi")
            ?: throw PluginManifestException("invalid_manifest", "清单缺少 engines.pluginApi")
        if (!apiCompatible(pluginApi)) {
            throw PluginManifestException(
                "incompatible_api",
                "插件要求宿主 API $pluginApi，云端当前为 $HOST_PLUGIN_API",
            )
        }

        val contributes = json["contributes"] as? JsonObject ?: JsonObject(emptyMap())
        val unsupported = contributes.keys
            .filter { it in CLOUD_UNSUPPORTED }
            .sorted()
        // 只声明了不支持的贡献时没有任何可执行内容，提前说清楚，别等装完才说跑不了。
        val unknownKeys = contributes.keys.filterNot { it in KNOWN_CONTRIBUTIONS }
        if (unknownKeys.isNotEmpty()) {
            throw PluginManifestException(
                "invalid_manifest",
                "清单包含未知贡献：${unknownKeys.joinToString("、")}",
            )
        }

        val tools = (contributes["tools"] as? kotlinx.serialization.json.JsonArray)
            ?.map { element ->
                val tool = element as? JsonObject
                    ?: throw PluginManifestException("invalid_manifest", "tools 条目必须是对象")
                val toolId = tool.text("id")
                    ?: throw PluginManifestException("invalid_manifest", "工具缺少 id")
                if (!LOCAL_ID.matches(toolId)) {
                    throw PluginManifestException("invalid_manifest", "工具 id 不合法：$toolId")
                }
                val schemaPath = tool.text("inputSchema")
                    ?: throw PluginManifestException("invalid_manifest", "工具 $toolId 缺少 inputSchema")
                if (!PACKAGE_PATH.matches(schemaPath)) {
                    throw PluginManifestException("invalid_manifest", "工具 $toolId 的 inputSchema 必须是包内相对路径")
                }
                val handler = tool.text("handler")
                    ?: throw PluginManifestException("invalid_manifest", "工具 $toolId 缺少 handler")
                if (!HANDLER.matches(handler)) {
                    throw PluginManifestException("invalid_manifest", "工具 $toolId 的 handler 不合法：$handler")
                }
                PluginToolDecl(
                    id = toolId,
                    title = tool.textObject("title") ?: PluginText(toolId),
                    description = tool.textObject("description") ?: PluginText(""),
                    inputSchemaPath = schemaPath,
                    handler = handler,
                )
            }
            ?.also { list ->
                val duplicates = list.groupBy { it.id }.filterValues { it.size > 1 }.keys
                if (duplicates.isNotEmpty()) {
                    throw PluginManifestException("invalid_manifest", "工具 id 重复：${duplicates.joinToString("、")}")
                }
            }
            ?: emptyList()

        val runtime = (json["runtime"] as? JsonObject)?.let { raw ->
            val type = raw.text("type")
                ?: throw PluginManifestException("invalid_manifest", "runtime 缺少 type")
            if (type !in RUNTIME_TYPES) {
                throw PluginManifestException("unsupported_runtime", "云端暂不支持 $type 运行时")
            }
            val entry = raw.text("entry")
                ?: throw PluginManifestException("invalid_manifest", "runtime 缺少 entry")
            if (!PACKAGE_PATH.matches(entry)) {
                throw PluginManifestException("invalid_manifest", "runtime.entry 必须是包内相对路径")
            }
            val command = (raw["command"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList()
            PluginRuntimeDecl(type = type, entry = entry, command = command)
        }

        if (tools.isNotEmpty() && runtime == null) {
            throw PluginManifestException("invalid_manifest", "声明了工具却没有 runtime，云端无法执行")
        }

        return PluginManifest(
            id = id,
            name = json.textObject("name") ?: PluginText(id),
            description = json.textObject("description") ?: PluginText(""),
            version = version,
            publisher = json.text("publisher") ?: id.substringBefore('.'),
            license = json.text("license") ?: "",
            icon = json.text("icon"),
            pluginApi = pluginApi,
            runtime = runtime,
            tools = tools,
            unsupportedContributions = unsupported,
        )
    }

    /** 宿主插件 API 版本；与 SDK 的 `1.0.0` 对齐，云端只按主版本兼容判断。 */
    const val HOST_PLUGIN_API = "1.0.0"
    const val HOST_PLUGIN_MAJOR = 1

    private val RUNTIME_TYPES = setOf("javascript", "python")

    /**
     * 只做区间包含判断：`^1.0.0`、`~1.0.0`、`>=1.0.0 <2.0.0`、`1.0.0` 四种写法。
     * 云端不执行任意 npm 语义，超出这几种就明确拒绝，免得"以为兼容"跑出诡异错误。
     */
    private fun apiCompatible(range: String): Boolean {
        val value = range.trim()
        val parsed = VERSION_PREFIX.find(value)?.groupValues?.getOrNull(1)?.split('.')
            ?: return false
        val major = parsed.getOrNull(0)?.toIntOrNull() ?: return false
        return major == HOST_PLUGIN_MAJOR
    }

    private val VERSION_PREFIX = Regex("^(?:\\^|~|>=|=)?(\\d+\\.\\d+\\.\\d+)")

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    /** 文本字段既可能是纯字符串，也可能是 `{default, "zh-CN": …}` 对象。 */
    private fun JsonObject.textObject(key: String): PluginText? = when (val value: JsonElement? = this[key]) {
        is JsonPrimitive -> PluginText(value.contentOrNull.orEmpty())
        is JsonObject -> {
            val default = (value["default"] as? JsonPrimitive)?.contentOrNull
            // 本地插件的多语言键用过 zh / zh-CN 两种写法，两种都认，界面上才不会退回英文。
            val zh = (value["zh-CN"] as? JsonPrimitive)?.contentOrNull
                ?: (value["zh-cn"] as? JsonPrimitive)?.contentOrNull
                ?: (value["zh"] as? JsonPrimitive)?.contentOrNull
            val fallback = default
                ?: (value["en"] as? JsonPrimitive)?.contentOrNull
                ?: value.values.firstOrNull { it is JsonPrimitive }?.let { (it as JsonPrimitive).contentOrNull }
            fallback?.let { PluginText(it, zh) }
        }

        else -> null
    }
}