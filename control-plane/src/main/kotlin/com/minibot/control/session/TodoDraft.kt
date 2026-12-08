package com.minibot.control.session

data class TodoDraft(
    val subject: String,
    val description: String = "",
    val status: String = "pending",
    val priority: Int = 0,
)
