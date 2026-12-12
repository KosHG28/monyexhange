package app.dirhamrub.domain.wallet

/**
 * Поиск в выборе валюты: по названию, сокращению или ISO-коду страны, городу, острову или курорту,
 * названию валюты, коду и знаку. «руп» — все рупии, «бали» — Индонезия, «AED» — ОАЭ.
 */
object CurrencySearch {
    private val separators = Regex("[\\s\\p{Zs}\\p{Pd}‘’'(),]+")

    /** Распространённые варианты, которых нет в русских названиях Unicode CLDR. */
    private val COUNTRY_ALIASES = mapOf(
        "AE" to listOf("Объединённые Арабские Эмираты", "Эмираты", "United Arab Emirates", "UAE"),
        "AU" to listOf("Australia"),
        "BY" to listOf("Белоруссия", "Belarus"),
        "CA" to listOf("Canada"),
        "CD" to listOf("ДРК", "Демократическая Республика Конго"),
        "CF" to listOf("ЦАР", "Центральноафриканская Республика"),
        "CG" to listOf("Республика Конго"),
        "CI" to listOf("Кот дивуар", "Берег Слоновой Кости"),
        "CN" to listOf("КНР", "Китайская Народная Республика", "China", "PRC"),
        "CZ" to listOf("Чешская Республика", "Czechia", "Czech Republic"),
        "DE" to listOf("ФРГ", "Федеративная Республика Германия", "Germany"),
        "DO" to listOf("Доминикана", "Dominican Republic"),
        "EG" to listOf("Egypt"),
        "ES" to listOf("Spain", "España", "Espana"),
        "FR" to listOf("France"),
        "GB" to listOf("Соединённое Королевство", "Англия", "Шотландия", "Уэльс", "Северная Ирландия", "United Kingdom", "UK", "England"),
        "GE" to listOf("Сакартвело", "Georgia"),
        "GR" to listOf("Greece"),
        "HK" to listOf("Hong Kong"),
        "ID" to listOf("Indonesia"),
        "IN" to listOf("India"),
        "IT" to listOf("Italy", "Italia"),
        "JP" to listOf("Japan"),
        "KG" to listOf("Кыргызстан", "Кыргызская Республика", "Kyrgyzstan"),
        "KP" to listOf("Корейская Народно-Демократическая Республика", "North Korea"),
        "KR" to listOf("РК", "South Korea"),
        "KZ" to listOf("Kazakhstan"),
        "LK" to listOf("Цейлон", "Sri Lanka"),
        "MA" to listOf("Morocco", "Maroc"),
        "MD" to listOf("Молдавия", "Moldova"),
        "ME" to listOf("Montenegro"),
        "MK" to listOf("Македония", "North Macedonia"),
        "MM" to listOf("Myanmar", "Burma"),
        "MN" to listOf("Mongolia"),
        "MO" to listOf("Макау", "Macau", "Macao"),
        "MV" to listOf("Мальдивские острова", "Maldives"),
        "NL" to listOf("Голландия", "Netherlands", "Holland"),
        "NZ" to listOf("New Zealand"),
        "PL" to listOf("Poland", "Polska"),
        "PT" to listOf("Portugal"),
        "RU" to listOf("РФ", "Российская Федерация", "Russia"),
        "SA" to listOf("КСА", "Королевство Саудовская Аравия", "Saudi Arabia"),
        "SC" to listOf("Сейшелы", "Сейшельские острова", "Seychelles"),
        "SG" to listOf("Singapore"),
        "SZ" to listOf("Свазиленд", "Eswatini", "Swaziland"),
        "TH" to listOf("Тайланд", "Сиам", "Thailand"),
        "TR" to listOf("Turkey", "Türkiye", "Turkiye"),
        "US" to listOf("Америка", "Соединённые Штаты Америки", "United States", "USA"),
        "UZ" to listOf("Uzbekistan"),
        "VN" to listOf("Вьет Нам", "Vietnam", "Viet Nam"),
        "ZA" to listOf("ЮАР", "Южная Африка", "Южноафриканская Республика", "South Africa", "ZAF"),
    )

    /** Курорты, города и острова → страна: по ним ищут чаще, чем по названию страны. */
    private val PLACES: Map<String, String> = mapOf(
        "бали" to "ID", "ломбок" to "ID", "джакарта" to "ID", "ява" to "ID",
        "пхукет" to "TH", "паттайя" to "TH", "самуи" to "TH", "бангкок" to "TH", "краби" to "TH", "чиангмай" to "TH",
        "дубай" to "AE", "абу-даби" to "AE", "шарджа" to "AE", "рас-эль-хайма" to "AE", "фуджейра" to "AE",
        "шарм-эль-шейх" to "EG", "хургада" to "EG", "каир" to "EG", "марса-алам" to "EG",
        "анталья" to "TR", "стамбул" to "TR", "аланья" to "TR", "кемер" to "TR", "бодрум" to "TR", "каппадокия" to "TR",
        "гоа" to "IN", "дели" to "IN", "мумбаи" to "IN", "керала" to "IN",
        "нячанг" to "VN", "фукуок" to "VN", "ханой" to "VN", "хошимин" to "VN", "дананг" to "VN", "фантьет" to "VN",
        "тбилиси" to "GE", "батуми" to "GE", "ереван" to "AM", "баку" to "AZ",
        "алматы" to "KZ", "астана" to "KZ", "ташкент" to "UZ", "самарканд" to "UZ", "бухара" to "UZ", "бишкек" to "KG",
        "иссык-куль" to "KG", "минск" to "BY",
        "пекин" to "CN", "шанхай" to "CN", "хайнань" to "CN", "санья" to "CN", "гуанчжоу" to "CN", "харбин" to "CN",
        "сеул" to "KR", "пусан" to "KR", "токио" to "JP", "киото" to "JP", "осака" to "JP", "окинава" to "JP",
        "мале" to "MV", "коломбо" to "LK", "катманду" to "NP",
        "куала-лумпур" to "MY", "лангкави" to "MY", "пенанг" to "MY", "манила" to "PH", "боракай" to "PH", "себу" to "PH",
        "канкун" to "MX", "гавана" to "CU", "варадеро" to "CU", "пунта-кана" to "DO", "занзибар" to "TZ",
        "тенерифе" to "ES", "барселона" to "ES", "мадрид" to "ES", "париж" to "FR", "ницца" to "FR", "рим" to "IT",
        "милан" to "IT", "прага" to "CZ", "будапешт" to "HU", "белград" to "RS", "будва" to "ME", "тиват" to "ME",
        "лондон" to "GB", "нью-йорк" to "US", "майами" to "US", "доха" to "QA", "маскат" to "OM",
        "эр-рияд" to "SA", "тель-авив" to "IL", "иерусалим" to "IL", "эйлат" to "IL",
        "марракеш" to "MA", "агадир" to "MA", "касабланка" to "MA", "рабат" to "MA", "танжер" to "MA",
        "кейптаун" to "ZA", "йоханнесбург" to "ZA", "претория" to "ZA", "дурбан" to "ZA",
        "сидней" to "AU", "мельбурн" to "AU", "брисбен" to "AU", "голд-кост" to "AU", "перт" to "AU",
        "кипр" to "CY", "лимасол" to "CY", "пафос" to "CY", "крит" to "GR", "родос" to "GR", "афины" to "GR",
    ).mapKeys { (place, _) -> normalize(place) }

    private data class CurrencyTerms(val name: String, val words: List<String>, val code: String, val symbol: String) {
        fun matches(query: String): Boolean = name.startsWith(query) || words.any { it.startsWith(query) } || code.startsWith(query) || symbol == query
    }

    private data class CountryTerms(
        val country: Country,
        val name: String,
        val words: List<String>,
        val aliases: List<String>,
        val aliasWords: List<String>,
    ) {
        fun matchesExact(query: String): Boolean =
            name == query || country.iso.equals(query, ignoreCase = true) || query in aliases

        fun matchesName(query: String): Boolean = name.startsWith(query) || words.any { it.startsWith(query) }

        fun matchesAlias(query: String, places: Set<String>): Boolean =
            country.iso in places || aliases.any { it.startsWith(query) } || aliasWords.any { it.startsWith(query) }
    }

    private val currencyTerms by lazy {
        Currency.entries.map {
            val name = normalize(it.nameRu)
            CurrencyTerms(name, words(name), it.code.lowercase(), normalize(it.symbol))
        }
    }

    private val countryTerms by lazy {
        Countries.all.sortedBy { it.nameRu }.map { country ->
            val name = normalize(country.nameRu)
            val aliases = (country.alias.split(',') + COUNTRY_ALIASES[country.iso].orEmpty())
                .map(::normalize).filter(String::isNotEmpty).distinct()
            CountryTerms(country, name, words(name), aliases, aliases.flatMap(::words).distinct())
        }
    }

    /** Страны, подходящие под запрос; пустой запрос — ничего, точные совпадения — первыми. */
    fun countries(query: String): List<Country> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        return findCountries(q)
    }

    private fun matchingPlaces(query: String): Set<String> {
        val places = HashSet<String>()
        for ((place, iso) in PLACES) {
            if (place.startsWith(query) || query.length >= 4 && place.contains(query)) places += iso
        }
        return places
    }

    private fun findCountries(q: String): List<Country> {
        val places = matchingPlaces(q)
        val exact = ArrayList<Country>()
        val names = ArrayList<Country>()
        val aliases = ArrayList<Country>()
        val currencies = ArrayList<Country>()
        for (row in countryTerms) {
            when {
                row.matchesExact(q) -> exact += row.country
                row.matchesName(q) -> names += row.country
                row.matchesAlias(q, places) -> aliases += row.country
                currencyTerms[row.country.currency.ordinal].matches(q) -> currencies += row.country
            }
        }
        exact.addAll(names)
        exact.addAll(aliases)
        exact.addAll(currencies)
        return exact
    }

    /** Валюты из [among], подходящие под запрос: по названию, коду, знаку или стране, где ими платят. */
    fun currencies(query: String, among: List<Currency>): List<Currency> {
        val q = normalize(query)
        if (q.isEmpty()) return if (query.isBlank()) among else emptyList()
        val places = matchingPlaces(q)
        val byCountry = java.util.EnumSet.noneOf(Currency::class.java)
        for (row in countryTerms) {
            val currency = row.country.currency
            if (currency !in byCountry && (row.matchesExact(q) || row.matchesName(q) || row.matchesAlias(q, places))) {
                byCountry += currency
            }
        }
        val explicit = ArrayList<Currency>()
        val implicit = ArrayList<Currency>()
        for (currency in among) {
            if (currencyTerms[currency.ordinal].matches(q)) explicit += currency
            else if (currency in byCountry) implicit += currency
        }
        explicit.addAll(implicit)
        return explicit
    }

    private fun words(normalized: String): List<String> = normalized.split(' ').filter(String::isNotEmpty)

    private fun normalize(s: String): String = s.lowercase().replace('ё', 'е').replace(".", "")
        .replace(separators, " ").trim()
}
