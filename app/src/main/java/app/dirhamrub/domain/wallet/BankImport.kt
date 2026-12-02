package app.dirhamrub.domain.wallet

import app.dirhamrub.domain.RuDates
import java.math.BigDecimal
import java.time.LocalDate

enum class BankOperation {
    PURCHASE, TRANSFER, REFUND, UNSUCCESSFUL, UNKNOWN;

    val blocked: Boolean get() = this == REFUND || this == UNSUCCESSFUL
}

data class BankImportCandidate(
    val operation: BankOperation,
    val counterpart: Money?,
    val onCard: Money?,
    val date: LocalDate?,
    val sourceLines: IntRange,
    val verifiedTotal: Boolean = false,
    val ambiguousYen: BigDecimal? = null,
    val inferredYear: Boolean = false,
)

/** Never combine amounts across detected operations or choose a maximum from ambiguous candidates. */
object BankImport {
    // Explicit Unicode classes work on both Android's ICU and the JVM. ICU rejects (?U).
    private const val SPACE = """[\s\p{Z}\u0085]"""
    private const val WORD = """[\p{L}\p{M}\p{N}\p{Pc}\u200C\u200D]"""

    private fun rowLabel(variants: String) = Regex("^$SPACE*(?:$variants)(?!$WORD)", RegexOption.IGNORE_CASE)
    private fun phrase(variants: String) = Regex("(?<!$WORD)(?:$variants)(?!$WORD)", RegexOption.IGNORE_CASE)

    private val purchase = rowLabel("покупка|оплата|purchase|payment")
    private val transfer = rowLabel("пополнение|перевод|обмен|top[ -]?up|transfer|exchange")
    private val refund = rowLabel("возврат|отмена|refund|reversal")
    private val total = rowLabel("итого|всего$SPACE+списано|total")
    private val debit = rowLabel("отправлено|отправили|списано|списали|sent|debited")
    private val charged = rowLabel("списано|списали|debited")
    private val credit = rowLabel("зачислено|получено|пришло|received|credited")
    private val fee = rowLabel("комиссия|fee")
    private val includedFee = phrase(
        """с$SPACE+уч[её]том$SPACE+комиссии|включая$SPACE+комиссию|комиссия$SPACE+включена|""" +
            """including$SPACE+(?:the$SPACE+)?fee|incl\.?$SPACE+fee|fee$SPACE+included""",
    )
    private val unsuccessful = phrase(
        """отклон[её]н[аоы]?|отмен[её]н[аоы]?|отказано|""" +
            """не$SPACE+(?:выполнен|провед[её]н|соверш[её]н|подтвержд[её]н)[аоы]?|""" +
            """не$SPACE+прош[её]л|не$SPACE+прошла|неуспешн\p{L}*|в$SPACE+обработке|""" +
            "declined|failed|unsuccessful|cancelled|canceled|pending",
    )
    private val datePattern = Regex("""\b(\d{1,2})[./](\d{1,2})[./](\d{4})\b|\b(\d{4})-(\d{2})-(\d{2})\b""")
    private val monthDatePattern = Regex(
        """(?<!$WORD)([0-9]{1,2})$SPACE+(${RuDates.monthNames.keys.joinToString("|")})\.?(?!$WORD)(?:$SPACE+([0-9]{4})(?!$WORD))?""",
        RegexOption.IGNORE_CASE,
    )
    private val dateRemainder = Regex("""[\s\p{Z},·–-]*(?:[0-9]{1,2}:[0-9]{2})?""")
    private val conversion = rowLabel("конвертация|conversion")
    private val conversionArrow = Regex("""→|⟶|⇒|➜|->|>""")
    private val negativeAmount = Regex("""^$SPACE*[-−–]$SPACE*[0-9]""")

    private fun operation(text: String): BankOperation = when {
        refund.containsMatchIn(text) -> BankOperation.REFUND
        purchase.containsMatchIn(text) -> BankOperation.PURCHASE
        transfer.containsMatchIn(text) -> BankOperation.TRANSFER
        else -> BankOperation.UNKNOWN
    }

    fun candidates(lines: List<String>, card: Currency, today: LocalDate = LocalDate.now()): List<BankImportCandidate> {
        val groups = mutableListOf<IntRange>()
        var first = 0
        val firstTitle = lines.indexOfFirst { operation(it) != BankOperation.UNKNOWN }
        val datesBeforeTitles = firstTitle > 0 && lines.take(firstTitle).any(::containsDate) &&
            ReceiptScanner.amounts(lines.take(firstTitle)).isEmpty()
        for ((index, line) in lines.withIndex()) {
            val kind = operation(line)
            if (index <= first || kind == BankOperation.UNKNOWN) continue
            // A repeated failure status can include the original amount. In ambiguous cases,
            // block the preceding receipt rather than importing an unsuccessful operation.
            if (kind != BankOperation.REFUND && unsuccessful.containsMatchIn(line)) {
                val amounts = ReceiptScanner.amounts(listOf(line))
                if (amounts.isEmpty()) continue
                val preceding = ReceiptScanner.amounts(lines.subList(first, index))
                if (amounts.any { a -> preceding.any { it.currency == a.currency && it.amount.compareTo(a.amount) == 0 } }) continue
            }
            if (datesBeforeTitles && index == firstTitle) continue
            val preceding = (index - 1 downTo first).firstOrNull { lines[it].isNotBlank() }
            val start = if (datesBeforeTitles && preceding != null && isDateHeader(lines[preceding])) preceding else index
            if (start > first) groups += first until start
            first = start
        }
        if (first < lines.size) groups += first..lines.lastIndex
        return groups.mapNotNull { range -> candidate(lines, range, card, today) }
    }

    private fun candidate(lines: List<String>, range: IntRange, card: Currency, today: LocalDate): BankImportCandidate? {
        val text = range.map(lines::get)
        val rows = text.map { line -> line to ReceiptScanner.amounts(listOf(line)) }
        val relevant = rows.filterNot { fee.containsMatchIn(it.first) }
        val all = relevant.flatMap { it.second }
        val yen = relevant.flatMap { ReceiptScanner.yenWithoutCurrency(it.first) }
            .distinctBy(BigDecimal::stripTrailingZeros).singleOrNull()
        if (all.isEmpty() && yen == null) return null
        fun unique(items: List<Money>): Money? = items.distinctBy { it.currency to it.amount.stripTrailingZeros() }.singleOrNull()
        fun marked(pattern: Regex, currency: (Currency) -> Boolean) =
            unique(relevant.filter { pattern.containsMatchIn(it.first) }.flatMap { it.second }.filter { currency(it.currency) })
        val detected = text.firstNotNullOfOrNull { operation(it).takeUnless { type -> type == BankOperation.UNKNOWN } }
            ?: BankOperation.UNKNOWN
        val otherAmount = unique(all.filter { it.currency != card })
        val cardAmount = unique(all.filter { it.currency == card })
        val kind = when {
            detected != BankOperation.REFUND && text.any { unsuccessful.containsMatchIn(it) } -> BankOperation.UNSUCCESSFUL
            detected == BankOperation.UNKNOWN && otherAmount != null && cardAmount != null &&
                matchesConversion(text, cardAmount, otherAmount) &&
                relevant.any { (line, amounts) ->
                    negativeAmount.containsMatchIn(line) && amounts.any {
                        it.currency == otherAmount.currency && it.amount.compareTo(otherAmount.amount) == 0
                    }
                } -> BankOperation.PURCHASE
            else -> detected
        }
        val exactTotal = marked(total) { it != card }
        val debitWithFee = unique(relevant.filter {
            debit.containsMatchIn(it.first) && includedFee.containsMatchIn(it.first)
        }.flatMap { it.second }.filter { it.currency != card })
        val chargedTotal = marked(charged) { it != card }
        val sent = marked(debit) { it != card }
        val sourceFee = sent?.let { base ->
            unique(rows.filter { fee.containsMatchIn(it.first) }.flatMap { it.second }.filter { it.currency == base.currency })
        }
        val other = when (kind) {
            BankOperation.TRANSFER -> exactTotal ?: debitWithFee ?: chargedTotal ?: sent?.let { amount ->
                sourceFee?.let { amount.copy(amount = amount.amount.add(it.amount)) } ?: amount
            }
            else -> null
        } ?: otherAmount
        val onCard = when (kind) {
            BankOperation.PURCHASE -> marked(debit) { it == card }
            BankOperation.TRANSFER -> marked(credit) { it == card }
            else -> null
        } ?: cardAmount
        val date = findDate(text, today)
        return BankImportCandidate(
            kind, other, onCard, date?.value, range,
            kind == BankOperation.TRANSFER && (exactTotal != null || debitWithFee != null || chargedTotal != null || sourceFee != null),
            ambiguousYen = yen.takeIf { other == null },
            inferredYear = date?.inferredYear == true,
        )
    }

    private fun containsDate(line: String): Boolean =
        datePattern.containsMatchIn(line) || monthDatePattern.containsMatchIn(line)

    private fun matchesConversion(lines: List<String>, debit: Money, price: Money): Boolean {
        fun Money.sameAmount(other: Money): Boolean = currency == other.currency && amount.compareTo(other.amount) == 0
        return lines.withIndex().any { (index, line) ->
            val arrow = conversionArrow.find(line)
            if (arrow != null) {
                // OCR may return the arrow and each amount in their own rows.
                val left = ReceiptScanner.amounts(listOf(line.substring(0, arrow.range.first)))
                    .ifEmpty { ReceiptScanner.amounts(listOfNotNull(lines.getOrNull(index - 1))) }
                val right = ReceiptScanner.amounts(listOf(line.substring(arrow.range.last + 1)))
                    .ifEmpty { ReceiptScanner.amounts(listOfNotNull(lines.getOrNull(index + 1))) }
                left.any { it.sameAmount(debit) } && right.any { it.sameAmount(price) }
            } else if (conversion.containsMatchIn(line)) {
                val details = lines.subList(index, (index + 4).coerceAtMost(lines.size))
                if (details.any(conversionArrow::containsMatchIn)) return@any false
                val amounts = ReceiptScanner.amounts(details)
                val charged = amounts.indexOfFirst { it.sameAmount(debit) }
                charged >= 0 && amounts.indexOfLast { it.sameAmount(price) } > charged
            } else false
        }
    }

    private fun isDateHeader(line: String): Boolean = containsDate(line) &&
        dateRemainder.matches(monthDatePattern.replace(datePattern.replace(line, ""), "").trim())

    private data class BankDate(val value: LocalDate, val inferredYear: Boolean = false)

    private fun findDate(lines: List<String>, today: LocalDate): BankDate? {
        val dates = lines.asSequence().flatMap { line ->
            datePattern.findAll(line).mapNotNull { parseDate(it)?.let(::BankDate) } +
                monthDatePattern.findAll(line).mapNotNull { parseMonthDate(it, today) }
        }.distinct().toList()
        val explicit = dates.filterNot { it.inferredYear }.singleOrNull()
        return dates.singleOrNull() ?: explicit?.takeIf { exact ->
            dates.all { it.value.month == exact.value.month && it.value.dayOfMonth == exact.value.dayOfMonth }
        }
    }

    private fun parseMonthDate(match: MatchResult, today: LocalDate): BankDate? {
        val (day, monthName, year) = match.destructured
        val month = RuDates.monthNames[monthName.lowercase()] ?: return null
        fun date(year: Int) = runCatching { LocalDate.of(year, month, day.toInt()) }.getOrNull()
        if (year.isNotEmpty()) return date(year.toInt())?.let(::BankDate)
        val inferred = date(today.year)?.takeUnless { it.isAfter(today) } ?: date(today.year - 1)
        return inferred?.let { BankDate(it, inferredYear = true) }
    }

    private fun parseDate(match: MatchResult): LocalDate? {
        val parts = match.groupValues
        return runCatching {
            if (parts[1].isNotEmpty()) LocalDate.of(parts[3].toInt(), parts[2].toInt(), parts[1].toInt())
            else LocalDate.of(parts[4].toInt(), parts[5].toInt(), parts[6].toInt())
        }.getOrNull()
    }
}
