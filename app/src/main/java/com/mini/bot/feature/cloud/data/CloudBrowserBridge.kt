package com.mini.bot.feature.cloud.data

import android.content.Context
import com.mini.bot.core.util.FileLogger
import com.mini.bot.feature.agent.domain.model.AgentContext
import com.mini.bot.feature.agent.domain.tool.browser.BrowserManager
import com.mini.bot.feature.agent.domain.tool.browser.BrowserTool
import com.minibot.tool.ToolImage
import com.minibot.tool.ToolResult
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 云端 browser 工具在 App 侧的执行器。
 *
 * 控制面把动作写入 browser.request 事件后，这里调用与本地完全相同的 BrowserTool，
 * 因此 ref/selector、React 兼容交互、无障碍树、截图、标签页和审批语义都保持一份实现。
 * 执行结果回写控制面；截图会先落到云端工作区，模型看到的是云端路径而不是宿主临时路径。
 */
@Singleton
class CloudBrowserBridge @Inject constructor(
    @ApplicationContext private val context: Context,
    @Named("cloudBrowserTool") private val browserTool: BrowserTool,
    @Named("cloudBrowserManager") private val browserManager: BrowserManager,
) {
    private val api = CloudSessionApi(context)
    private val json = Json { ignoreUnknownKeys = true }
    private val running = mutableSetOf<String>()
    private val lock = Any()
    private var activeWorkspaceId: String? = null

    suspend fun handle(request: CloudBrowserRequest) {
        if (request.id.isBlank() || request.action.isBlank()) return
        synchronized(lock) {
            if (!running.add(request.id)) return
        }
        try {
            // 历史回放/重连可能再次收到已完成的请求；先问服务端，避免重复操作页面。
            val latest = runCatching { api.browserRequest(request.sessionId, request.id) }.getOrNull()
            if (latest != null && latest.status != "PENDING" && latest.status != "RUNNING") return
            val result = runCatching { execute(request) }.getOrElse { error ->
                FileLogger.w(TAG, "执行浏览器动作失败: ${request.id}", error)
                CloudBrowserResult(
                    status = "failed",
                    errorCode = "browser_bridge_failed",
                    errorMessage = error.message ?: error.javaClass.simpleName,
                )
            }
            runCatching { api.respondBrowserRequest(request.id, result) }
                .onFailure { FileLogger.w(TAG, "回写浏览器结果失败: ${request.id}", it) }
        } finally {
            synchronized(lock) { running.remove(request.id) }
        }
    }

    private suspend fun execute(request: CloudBrowserRequest): CloudBrowserResult {
        val workspaceKey = request.workspaceId.orEmpty()
        if (activeWorkspaceId != workspaceKey) {
            // 云会话切换工作区或首次执行时清空标签，和本地 BrowserWorkspaceState 的切换语义一致。
            runCatching { browserManager.resetTabs() }
            activeWorkspaceId = workspaceKey
        }
        val args = runCatching { json.parseToJsonElement(request.argumentsJson).jsonObject }
            .getOrElse { return CloudBrowserResult("failed", errorCode = "invalid_arguments", errorMessage = "浏览器参数不是 JSON 对象") }
        val workspacePath = request.workspacePath?.takeIf { it.isNotBlank() } ?: "/workspace"
        val result = browserTool.executeWithContext(
            args = args,
            context = AgentContext(
                currentFile = null,
                selectedCode = null,
                projectRoot = workspacePath,
                language = null,
                browserWorkspaceToken = browserManager.currentBrowserToken(),
            ),
        )
        return when (result) {
            is ToolResult.Success -> {
                val uploaded = uploadScreenshots(request, args, result)
                CloudBrowserResult("completed", data = uploaded.toString())
            }
            is ToolResult.Partial -> CloudBrowserResult(
                "completed",
                data = result.data.toString(),
                errorCode = "partial",
                errorMessage = result.message,
            )
            is ToolResult.Error -> CloudBrowserResult(
                "failed",
                errorCode = result.code,
                errorMessage = result.message,
            )
        }
    }

    /**
     * 截图的 base64 是 BrowserTool 在本地 WebView 生成的真实图片；云端工作区不能直接
     * 访问宿主路径，因此在这里回传工作区，并把结果里的 filePath 改成模型可读的云端路径。
     */
    private suspend fun uploadScreenshots(
        request: CloudBrowserRequest,
        args: JsonObject,
        result: ToolResult.Success,
    ): JsonObject {
        if (result.images.isEmpty()) return result.data as? JsonObject ?: JsonObject(emptyMap())
        val workspaceId = request.workspaceId?.takeIf { it.isNotBlank() } ?: return result.data as? JsonObject
            ?: JsonObject(emptyMap())
        var data = result.data as? JsonObject ?: JsonObject(emptyMap())
        result.images.forEachIndexed { index, image ->
            val relative = screenshotPath(args, request.workspacePath, image, index)
            runCatching {
                val bytes = Base64.getDecoder().decode(image.base64Data)
                api.uploadWorkspaceFile(
                    profileId = request.profileId,
                    workspaceId = workspaceId,
                    path = relative,
                    input = ByteArrayInputStream(bytes),
                    overwrite = true,
                )
            }.onSuccess {
                data = rewriteFilePath(data, "${request.workspacePath?.trimEnd('/') ?: "/workspace"}/$relative")
            }.onFailure {
                FileLogger.w(TAG, "保存云端浏览器截图失败: $relative", it)
            }
        }
        return data
    }

    private fun screenshotPath(
        args: JsonObject,
        workspacePath: String?,
        image: ToolImage,
        index: Int,
    ): String {
        val custom = args["path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (custom.isNotBlank()) {
            var path = custom
            val root = workspacePath?.trimEnd('/').orEmpty()
            if (root.isNotBlank() && path.startsWith("$root/")) path = path.removePrefix("$root/")
            path = path.removePrefix("/workspace/").removePrefix("~/workspace/").trimStart('/')
            if (path.isNotBlank() && !path.contains("..") && path != "/") return path
        }
        val ext = when {
            image.mimeType.contains("png", true) -> "png"
            image.mimeType.contains("webp", true) -> "webp"
            else -> "jpg"
        }
        return ".minibot/browser-screenshots/cloud_${System.currentTimeMillis()}_$index.$ext"
    }

    private fun rewriteFilePath(data: JsonObject, cloudPath: String): JsonObject {
        val detail = data["detail"] as? JsonObject ?: return data
        val nextDetail = JsonObject(detail + ("filePath" to JsonPrimitive(cloudPath)))
        return JsonObject(data + ("detail" to nextDetail))
    }

    private companion object {
        const val TAG = "CloudBrowserBridge"
    }
}
