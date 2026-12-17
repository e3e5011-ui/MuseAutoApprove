package com.jinping.museauto

import android.graphics.Rect
import java.util.Locale

/**
 * 与数据来源无关的判定逻辑：无障碍节点树和 OCR 结果都会先转成 [Element] 列表再交给这里。
 */
data class Element(val text: String, val bounds: Rect, val ref: Any? = null)

sealed class Decision {
    data class Click(val target: Element, val label: String, val cardText: String, val domains: List<String>) : Decision()
    data class Skip(val reason: String, val cardText: String) : Decision()
    object None : Decision()
}

/** Matcher 只需要这几项设置；无障碍版用 Prefs，模块版用 XSharedPreferences。 */
interface MatchCfg {
    val preferAlways: Boolean
    val whitelistMode: Boolean
    fun blocked(): List<String>
    fun whitelistDomains(): List<String>
}

object Matcher {
    private val ALWAYS = listOf("总是允许此站点", "总是允许", "始终允许", "一律允许", "always allow")
    private val ALLOW = listOf("允许", "允许一次", "仅此一次", "批准", "allow", "allow once", "approve")
    private val DENY = listOf("拒绝", "不允许", "deny", "don't allow", "dont allow", "decline", "reject")
    private val TITLE = listOf("允许muse", "allow muse", "需要批准", "needs approval", "needs review", "想要", "wants to")
    private val DOMAIN = Regex("""(?i)\b([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,24}\b""")

    private fun norm(s: String) = s.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    private fun isAlways(t: String): Boolean { val n = norm(t); return ALWAYS.any { n == it || (n.startsWith(it) && n.length <= it.length + 24) } }
    private fun isAllow(t: String): Boolean { val n = norm(t); return ALLOW.any { n == it } }
    private fun isDeny(t: String): Boolean { val n = norm(t); return DENY.any { n == it } }

    fun decide(elements: List<Element>, prefs: MatchCfg, screenHeight: Int): Decision {
        val always = elements.filter { isAlways(it.text) }
        val allow = elements.filter { isAllow(it.text) }
        val deny = elements.filter { isDeny(it.text) }
        if (always.isEmpty() && allow.isEmpty()) return Decision.None

        val anyButton = (always + allow).maxByOrNull { it.bounds.top } ?: return Decision.None
        val titles = elements.filter { e -> val n = norm(e.text); TITLE.any { n.contains(it) } && e.bounds.top <= anyButton.bounds.top }
        // 必须像一张批准卡：要么同屏有“拒绝”，要么按钮上方有标题
        if (deny.isEmpty() && titles.isEmpty()) return Decision.None

        val buttons = always + allow + deny
        val bottom = buttons.maxOf { it.bounds.bottom }
        val firstButtonTop = buttons.minOf { it.bounds.top }
        val title = titles.filter { it.bounds.top < firstButtonTop }.maxByOrNull { it.bounds.top }
        val top = title?.bounds?.top ?: (firstButtonTop - (screenHeight * 0.30).toInt())

        val cardText = elements
            .filter { it.bounds.centerY() in top..bottom }
            .filterNot { isAlways(it.text) || isAllow(it.text) || isDeny(it.text) }
            .joinToString(" ") { it.text.trim() }
            .take(600)
        val domains = DOMAIN.findAll(cardText).map { it.value.lowercase(Locale.ROOT) }.distinct().toList()

        // 安全闸门：关键词
        val lower = cardText.lowercase(Locale.ROOT)
        prefs.blocked().firstOrNull { kw -> keywordHit(lower, kw.lowercase(Locale.ROOT)) }?.let {
            return Decision.Skip("命中关键词「$it」", cardText)
        }
        // 白名单
        if (prefs.whitelistMode) {
            val wl = prefs.whitelistDomains()
            val ok = domains.isNotEmpty() && domains.any { d -> wl.any { w -> d == w || d.endsWith(".$w") } }
            if (!ok) return Decision.Skip("不在白名单（${domains.joinToString().ifEmpty { "未识别到域名" }}）", cardText)
        }

        val target = if (prefs.preferAlways && always.isNotEmpty()) always.maxBy { it.bounds.top }
        else allow.maxByOrNull { it.bounds.top } ?: return Decision.Skip("只有“总是允许”按钮，而你关闭了总是允许", cardText)
        return Decision.Click(target, target.text.trim(), cardText, domains)
    }

    // ---- 底部「N项任务需要审核 … 审核」条：卡片没直接弹出时先点它 ----
    private val REVIEW_BTN = listOf("审核", "去审核", "查看", "review", "view")
    private val REVIEW_BAR = Regex("""(?i)(\d+\s*项?任务需要审核|需要审核|待审核|needs? (your )?review|awaiting (your )?(review|approval)|pending approval)""")

    /** 找到“审核”按钮且同一行（或紧挨着）有“需要审核”提示时返回按钮，否则 null。 */
    fun findReviewTrigger(elements: List<Element>): Element? {
        val bars = elements.filter { REVIEW_BAR.containsMatchIn(it.text) }
        if (bars.isEmpty()) return null
        val btns = elements.filter { e -> val n = norm(e.text); REVIEW_BTN.any { n == it } }
        for (b in btns) for (bar in bars) {
            if (b === bar) continue
            val sameRow = kotlin.math.abs(b.bounds.centerY() - bar.bounds.centerY()) <= maxOf(bar.bounds.height(), b.bounds.height(), 80)
            if (sameRow) return b
        }
        // 提示和按钮是同一个可点元素（整条可点）的情况
        return bars.firstOrNull { it.text.length <= 40 && norm(it.text).let { n -> REVIEW_BTN.any { k -> n.endsWith(k) } } }
    }

    // ---- 软授权：AI 在聊天里按固定模板请求批准（动作 / 拦截 / 批准后 / 回复词：批准，继续） ----
    private val SOFT_REPLY_LINE = Regex("""回复词\s*[:：]\s*批准\s*[,，]\s*继续""")
    private val SOFT_ACTION_LINE = Regex("""动作\s*[:：]""")
    private val SOFT_BTN = setOf("批准，继续", "批准,继续", "批准， 继续", "批准, 继续")
    const val SOFT_REPLY = "批准，继续"

    data class Soft(val button: Element?, val anchor: Element, val cardText: String, val sig: String, val isLast: Boolean)
    sealed class SoftDecision {
        data class Act(val soft: Soft) : SoftDecision()
        data class Skip(val reason: String, val soft: Soft) : SoftDecision()
        object None : SoftDecision()
    }

    /**
     * 找最下面一条软授权模板。按钮=文字恰好是「批准，继续」且在模板下方的元素。
     * isLast=模板下面除了按钮/输入框提示/短标签外没有别的聊天内容（说明它是最新一条）。
     */
    fun findSoft(elements: List<Element>, prefs: MatchCfg): SoftDecision {
        val replies = elements.filter { SOFT_REPLY_LINE.containsMatchIn(it.text) }
        if (replies.isEmpty()) return SoftDecision.None
        val anchor = replies.maxBy { it.bounds.bottom }
        val btn = elements.filter { norm(it.text) in SOFT_BTN.map { b -> norm(b) } && it.bounds.top >= anchor.bounds.bottom - 8 }
            .minByOrNull { it.bounds.top }
        // 模板起点：锚点上方最近的「动作：」
        val start = elements.filter { SOFT_ACTION_LINE.containsMatchIn(it.text) && it.bounds.top <= anchor.bounds.top }
            .maxByOrNull { it.bounds.top } ?: anchor
        val card = elements.filter { it.bounds.top >= start.bounds.top && it.bounds.bottom <= anchor.bounds.bottom + 4 }
            .map { it.text.trim() }.distinct().joinToString("\n").take(600)
        if (!card.contains("动作") ) return SoftDecision.None
        val below = elements.filter { it.bounds.top >= anchor.bounds.bottom - 4 && it !== btn && it !== anchor }
        val isLast = below.none { it.text.trim().length > 14 && !it.text.contains("发消息") && !it.text.contains("message", true) }
        val key = card.lines().filter { it.contains("动作") || it.contains("拦截") || it.contains("批准后") }.joinToString("|").ifEmpty { card }
        val s = Soft(btn, anchor, card, key.hashCode().toString(), isLast)
        val lower = card.lowercase(Locale.ROOT)
        prefs.blocked().firstOrNull { kw -> keywordHit(lower, kw.lowercase(Locale.ROOT)) }?.let {
            return SoftDecision.Skip("软授权命中关键词「$it」", s)
        }
        return SoftDecision.Act(s)
    }

    /** 发送按钮（输入框旁）：文字或描述是“发送/Send” */
    fun findSend(elements: List<Element>): Element? =
        elements.filter { val n = norm(it.text); n == "发送" || n == "send" || n == "send message" || n == "发送消息" }
            .maxByOrNull { it.bounds.bottom }

    private fun keywordHit(text: String, kw: String): Boolean {
        if (kw.isEmpty()) return false
        return if (kw.all { it.code < 128 }) Regex("(?<![a-z0-9])" + Regex.escape(kw) + "(?![a-z0-9])").containsMatchIn(text)
        else text.contains(kw)
    }
}
