package com.minibot.kernel

/**
 * 会话标题的共享规则。
 *
 * 本地会话列表与云端会话列表以前各写一套：本地先截断、再调用模型总结，云端直接叫「云端会话」。
 * 标题的截断长度、清理规则和总结提示词都属于产品口径，放在这里两端共用，
 * 模型调用本身仍由各自的提供商层完成。
 */
object TitlePolicy {
    /** 首条消息直接当标题时的最大字符数，与本地列表的显示宽度对齐。 */
    const val MAX_LENGTH = 20

    /** 模型返回的标题最多保留多少字符，防止超长标题把列表撑开。 */
    const val MAX_GENERATED_LENGTH = 50

    fun derive(request: String, fallback: String = "新对话"): String {
        val clean = request.trim().replace(Regex("\\s+"), " ")
        return if (clean.length <= MAX_LENGTH) clean.ifBlank { fallback }
        else clean.take(MAX_LENGTH) + "…"
    }

    /**
     * 清理模型返回的标题：去掉引号、书名号、列表符号和「标题：」前缀，
     * 压成一行后再按长度截断。清理完为空时返回 null，调用方保留原标题。
     */
    fun sanitize(raw: String): String? {
        var text = raw.trim()
        if (text.isEmpty()) return null
        text = text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
        text = text.removePrefix("标题：").removePrefix("标题:").removePrefix("Title:")
        text = text.trim().trim('"', '\'', '“', '”', '‘', '’', '《', '》', '#', '-', '*', ' ')
        text = text.replace(Regex("\\s+"), " ").trim()
        if (text.isEmpty()) return null
        return if (text.length <= MAX_GENERATED_LENGTH) text else text.take(MAX_GENERATED_LENGTH) + "…"
    }

    /** 标题总结的系统提示词；本地与云端都直接把它传给模型。 */
    val instruction: String = """
        You are a title generator. Output ONLY a thread title, nothing else.

        <task>
        Generate a brief title that helps the user find this conversation later.
        - One line, at most 50 characters, no explanations.
        - Follow <rules>; use <examples> as a guide.
        </task>

        <rules>
        - Use the same language as the user message.
        - Grammatically correct, reads naturally; no word salad.
        - No tool names (e.g. "read tool", "bash tool", "edit tool").
        - Focus on the main topic or question the user needs to retrieve.
        - Vary phrasing; avoid patterns like always starting with "Analyzing".
        - When a file is mentioned, focus on WHAT the user wants to do with it, not that they shared it.
        - Keep exact: technical terms, numbers, filenames, HTTP codes.
        - Remove: the, this, my, a, an.
        - Never assume the tech stack.
        - Never use tools.
        - Never respond to questions; only generate a title.
        - Never include "summarizing" or "generating" in the title.
        - Do not say you cannot generate a title or complain about the input; always output something meaningful, even for minimal input.
        - If the message is short or conversational (e.g. "hello", "lol", "what's up", "hey"), reflect the user's tone or intent (e.g. Greeting, Quick check-in, Light chat, Intro message).
        </rules>

        <examples>
        "debug 500 errors in production" → Debugging production 500 errors
        "refactor user service" → Refactoring user service
        "why is app.js failing" → app.js failure investigation
        "implement rate limiting" → Rate limiting implementation
        "how do I connect postgres to my API" → Postgres API connection
        "best practices for React hooks" → React hooks best practices
        "@src/auth.ts can you add refresh token support" → Auth refresh token support
        "@utils/parser.ts this is broken" → Parser bug fix
        "look at @config.json" → Config review
        "@App.tsx add dark mode toggle" → Dark mode toggle in App
        </examples>
    """.trimIndent()
}
