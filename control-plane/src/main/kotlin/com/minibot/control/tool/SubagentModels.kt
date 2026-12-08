package com.minibot.control.tool

data class SubagentTaskInput(
    val prompt: String,
    val description: String = "",
    val agent: String? = null,
    val tier: String? = null,
)

data class SubagentRequest(
    val action: String,
    val id: String = "",
    val description: String = "",
    val prompt: String = "",
    val agent: String? = null,
    val tier: String? = null,
    val tasks: List<SubagentTaskInput> = emptyList(),
    val message: String = "",
)
