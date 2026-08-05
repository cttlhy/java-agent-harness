/**
 * Feishu / Lark channel integration (WebSocket long connection).
 * <p>
 * 入口由 {@link com.javaagentharness.feishu.IntentFilter} 做确定性意图拦截，
 * 群聊闲聊不唤醒 Main Loop。
 */
package com.javaagentharness.feishu;
