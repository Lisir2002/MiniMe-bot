package com.mini.bot.feature.agent.presentation.notification

/**
 * 通知条目的来源。
 *
 * 本地会话与云端会话共用同一条实时通知 / 审批通知，两个来源各自维护一份列表，
 * 渲染时合并；这样云端轮次不会把本地正在跑的会话从通知里挤掉，反之亦然。
 */
enum class NotificationSource { LOCAL, CLOUD }
