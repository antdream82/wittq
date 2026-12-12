package com.fortq.wittq


/** Targets in the book are fractions. Decisions in the UI and D-base are percentages. */
data class IntentAtClose(val target: Double, val blockBuy: Boolean, val catchup: Boolean)

data class Fill(
    val quantity: Double, // signed
    val price: Double,
    val fee: Double,
    val gross: Double,
    val equityBefore: Double,
    val catchup: Boolean,
)

data class Account(
    val cash: Double = 100_000.0,
    val quantity: Double = 0.0,
    val average: Double = 0.0,
    val applied: Double = 0.0,
    val deferred: Boolean = false,
) {
    fun equity(close: Double) = cash + quantity * close
    fun exposure(close: Double) = quantity * close / equity(close)

    fun execute(order: IntentAtClose?, close: Double): Pair<Account, Fill?> {
        if (order == null) return this to null
        val before = equity(close)
        val change = order.target * before / close - quantity
        val tolerance = ROUNDING * before / close
        if (order.blockBuy && change > tolerance) return copy(deferred = true) to null

        val next: Account
        val fill: Fill
        if (change > tolerance && cash > ROUNDING * before) {
            val price = close * (1 + SLIPPAGE)
            val bought = minOf(change, cash / (price * (1 + FEE)))
            val cost = bought * price
            val fee = cost * FEE
            val remainder = cash - (cost + fee)
            check(remainder >= -ROUNDING * cash)
            next = Account(maxOf(0.0, remainder), quantity + bought,
                (quantity * average + cost) / (quantity + bought), order.target)
            fill = Fill(bought, price, fee, 0.0, before, order.catchup)
        } else if (change < -tolerance && !order.catchup) {
            val sold = minOf(-change, quantity)
            val price = close * (1 - SLIPPAGE)
            val fee = sold * price * FEE
            val left = (quantity - sold).takeIf { it >= 1e-10 } ?: 0.0
            next = Account(cash + (sold * price - fee), left,
                if (left == 0.0) 0.0 else average, order.target)
            fill = Fill(-sold, price, fee, sold * (price - average), before, false)
        } else {
            return copy(applied = if (order.catchup) applied else order.target, deferred = false) to null
        }
        check(next.cash >= 0 && next.quantity >= 0 && next.equity(close).isFinite())
        return next to fill
    }

    fun schedule(previous: Double, target: Double, wasBlocked: Boolean, blocked: Boolean) = when {
        previous != target -> IntentAtClose(target, blocked, false)
        deferred && wasBlocked && !blocked -> IntentAtClose(target, false, true)
        else -> null
    }

    companion object {
        val ROUNDING = 8 * Math.ulp(1.0)
        private const val FEE = 0.0005
        private const val SLIPPAGE = 0.0005
    }
}

/** Marks before the new decision, including handoff of sufficient existing inventory. */
internal fun Account.entryMark(prior: Dd4d76State, close: Double): Double? {
    if (!prior.ownerIntent || quantity <= 0) return null
    prior.entryMark?.let { return it }
    val weight = exposure(close)
    val tolerance = Account.ROUNDING * 8
    return close.takeIf {
        weight + tolerance >= prior.previousFinalTarget / 100 &&
            weight > prior.previousBaseTarget / 100 + tolerance
    }
}

internal fun List<Dd4d76Signal>.trailingPercent(months: Long): Double? {
    val end = lastOrNull() ?: return null
    val cutoff = end.date.minusMonths(months)
    val start = lastOrNull { it.date <= cutoff } ?: return null
    return (end.equity / start.equity - 1.0) * 100
}
