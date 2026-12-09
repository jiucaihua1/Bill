package com.xiaohe.ledger

import com.xiaohe.ledger.AutoBillParser.ParsedBill
import kotlin.math.roundToLong

/** Shared draft metadata and pairing for all Android capture sources. */
internal object AutoBillRules {
    private const val BANK_WINDOW_MS = 75_000L
    private const val SHOPPING_WINDOW_MS = 120_000L
    private const val MAX_RECENT = 64
    private val unnamedCard = Regex("""(?:银行卡|储蓄卡|借记卡)(?:\(\d{4}\)|尾号\d{4})""")

    private val recent = mutableListOf<Capture>()
    private val categoryKeywords = mapOf(
        "dining" to Regex("星巴克|瑞幸|库迪|麦当劳|肯德基|海底捞|饿了么|美团外卖"),
        "transport" to Regex("滴滴出行|高德打车|曹操出行|铁路12306|地铁乘车|公交乘车"),
        "housing" to Regex("物业费|电费充值|燃气费|自来水费"),
        "entertainment" to Regex("哔哩哔哩|爱奇艺|腾讯视频|网易云音乐|网易云|猫眼电影"),
        "medical" to Regex("医院挂号|医院门诊|大药房|药店"),
    )

    private class Capture(val pkg: String, var bill: ParsedBill, val time: Long, val draftId: String) {
        var bankPaired = false
        var shoppingPaired = false
    }

    fun categoryHint(text: String, shoppingPlatform: String?): String =
        categoryKeywords.entries.singleOrNull { it.value.containsMatchIn(text) }?.key
            ?: if (shoppingPlatform == null) "" else "shopping"

    fun platformTag(platform: String?): String = when (platform) {
        "京东", "拼多多" -> platform
        else -> ""
    }

    fun note(bill: ParsedBill): String = listOfNotNull(bill.merchant, bill.product)
        .map(String::trim).filter(String::isNotEmpty).distinct().joinToString(" · ").ifBlank { bill.note }

    // Invoked under the draft-store lock, with the same monotonic clock as the draft cache.
    fun takeDuplicate(pkg: String, bill: ParsedBill, now: Long, wallTime: Long): String? {
        expire(now)
        val bank = if (isRecentBankCandidate(pkg, bill, wallTime)) recent.filter { other ->
            !other.bankPaired && now - other.time < BANK_WINDOW_MS &&
                (pkg == AutoBillParser.PKG_CCB) != (other.pkg == AutoBillParser.PKG_CCB) &&
                isRecentBankCandidate(other.pkg, other.bill, wallTime) && compatibleAmount(bill, other.bill) &&
                (bill.bankLast4 == null || other.bill.bankLast4 == null || bill.bankLast4 == other.bill.bankLast4)
        } else emptyList()
        val bankMatch = bank.filter { bill.bankLast4 != null && bill.bankLast4 == it.bill.bankLast4 }
            .ifEmpty { bank }.singleOrNull()
        val shopping = recent.filter {
            !it.shoppingPaired && compatibleAmount(bill, it.bill) && isShoppingPair(pkg, bill, it)
        }
        val shoppingMatch = shopping.singleOrNull { bill.orderNumber != null && bill.orderNumber == it.bill.orderNumber }
            ?: shopping.singleOrNull()
        val draftId = (bankMatch ?: shoppingMatch)?.draftId ?: return null
        val current = Capture(pkg, bill, now, draftId)
        bankMatch?.bankPaired = true
        shoppingMatch?.shoppingPaired = true
        current.bankPaired = bankMatch != null
        current.shoppingPaired = shoppingMatch != null
        add(current)
        return draftId
    }

    fun remember(pkg: String, bill: ParsedBill, now: Long, wallTime: Long, draftId: String) {
        if (bill.shoppingPlatform == null && !isRecentBankCandidate(pkg, bill, wallTime)) return
        add(Capture(pkg, bill, now, draftId))
    }

    private fun add(capture: Capture) {
        if (recent.size >= MAX_RECENT) recent.removeAt(0)
        recent.add(capture)
    }

    fun clear() = recent.clear()

    fun updateWechatCapture(draftId: String, bill: ParsedBill) {
        recent.firstOrNull { it.pkg == AutoBillParser.PKG_WECHAT && it.draftId == draftId }?.bill = bill
    }

    private fun expire(now: Long) = recent.removeAll { now - it.time >= SHOPPING_WINDOW_MS }

    private fun isRecentBankCandidate(pkg: String, bill: ParsedBill, wallTime: Long): Boolean {
        if (bill.occurredAt?.let { wallTime - it !in 0L..BANK_WINDOW_MS } == true) return false
        return when (pkg) {
            AutoBillParser.PKG_CCB -> true
            AutoBillParser.PKG_ALIPAY, AutoBillParser.PKG_WECHAT -> {
                if (pkg == AutoBillParser.PKG_WECHAT && bill.note != "微信支付") return false
                val method = bill.paymentMethod.orEmpty().filterNot(Char::isWhitespace)
                "信用卡" !in method && (method.isEmpty() || method.startsWith("中国建设银行") ||
                    method.startsWith("建设银行") || method.startsWith("建行") ||
                    bill.bankLast4 != null && unnamedCard.matches(method))
            }
            else -> false
        }
    }

    private fun compatibleAmount(a: ParsedBill, b: ParsedBill): Boolean =
        a.type == b.type && (a.amount * 100).roundToLong() == (b.amount * 100).roundToLong()

    private fun isShoppingPair(pkg: String, a: ParsedBill, second: Capture): Boolean {
        val b = second.bill
        return a.shoppingPlatform != null && a.shoppingPlatform == b.shoppingPlatform &&
            AutoBillParser.isShoppingApp(pkg) != AutoBillParser.isShoppingApp(second.pkg) &&
            (a.orderNumber == null || b.orderNumber == null || a.orderNumber == b.orderNumber)
    }
}
