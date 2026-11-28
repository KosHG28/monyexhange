package app.dirhamrub.data

import app.dirhamrub.domain.wallet.UnionPayParser
import app.dirhamrub.domain.wallet.UnionPayRates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Курсы UnionPay — файл, который загружает их страница курсов (`m.unionpayintl.com/ru/rate/`):
 * `jfimg/ГГГГММДД.json`, ~140 КБ (сжатый — меньше). Это не официальный API: если файл переедет,
 * приложение останется на сохранённых курсах, а без них — на ЦБ и чеках.
 */
object UnionPayClient {
    private const val URL_FORMAT = "https://m.unionpayintl.com/jfimg/%s.json"
    private const val DAYS_BACK = 6L
    private val BEIJING = ZoneId.of("Asia/Shanghai")

    /**
     * Последние курсы: файл за сегодня по пекинскому времени, а если его нет (выходные — действует
     * пятничный курс, праздники, ещё не вышел) — за предыдущие дни. Сетевая ошибка — null сразу.
     */
    suspend fun fetch(): UnionPayRates? = fetchOn(LocalDate.now(BEIJING))

    suspend fun fetchOn(today: LocalDate): UnionPayRates? = withContext(Dispatchers.IO) {
        for (back in 0L..DAYS_BACK) {
            val date = today.minusDays(back)
            val day = date.format(DateTimeFormatter.BASIC_ISO_DATE)
            val (code, body) = readHttp(URL_FORMAT.format(day)) ?: return@withContext null
            when (code) {
                // Файл не официальный: что бы в нём ни пришло, разбор не должен ронять приложение.
                HttpURLConnection.HTTP_OK -> {
                    val rates = recoverable { UnionPayParser.parse(String(body, Charsets.UTF_8)) }
                    if (rates?.date == date) return@withContext rates
                }
                HttpURLConnection.HTTP_NOT_FOUND -> continue
                else -> return@withContext null
            }
        }
        null
    }

}
