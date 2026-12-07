package com.mini.bot.feature.agent.domain.tool

import com.minibot.tool.toTransportString as sharedToTransportString

typealias ToolResult = com.minibot.tool.ToolResult
typealias ToolParameter = com.minibot.tool.ToolParameter
typealias ParameterType = com.minibot.tool.ParameterType
typealias ToolPermissionPolicy = com.minibot.tool.ToolPermissionPolicy
typealias ToolCapability = com.minibot.tool.ToolCapability
typealias PendingToolPermission = com.minibot.tool.PendingToolPermission
typealias ToolCall = com.minibot.tool.ToolCall

fun ToolResult.toTransportString(): String = this.sharedToTransportString()
