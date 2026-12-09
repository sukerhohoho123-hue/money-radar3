package com.moneyradar.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.round

object NaverFinanceRepository {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val executor = Executors.newFixedThreadPool(8)
    private val cacheStore = ConcurrentHashMap<String, Pair<Long, String>>()
    private val eucKr: Charset = Charset.forName("EUC-KR")

    private const val CACHE_TTL_MS = 12_000L
    private const val ALL_STOCKS_TTL_MS = 60_000L

    private val SECTOR_KEYWORDS: Map<String, List<String>> = mapOf(
        "반도체" to listOf("삼성전자", "SK하이닉스", "한미반도체", "리노공업", "이수페타시스", "테크윙", "HPSP", "주성엔지니어링", "DB하이텍", "피에스케이", "유진테크", "원익IPS", "가온칩스", "제주반도체", "디아이", "와이씨", "하나마이크론", "네오셈", "티씨케이", "솔브레인"),
        "2차전지" to listOf("LG에너지솔루션", "에코프로", "에코프로비엠", "포스코퓨처엠", "삼성SDI", "엘앤에프", "엔켐", "코스모신소재", "금양", "포스코홀딩스", "POSCO홀딩스", "천보", "에코프로머티", "대주전자재료", "나노신소재", "중앙첨단소재"),
        "바이오/제약" to listOf("삼성바이오로직스", "셀트리온", "알테오젠", "HLB", "유한양행", "리가켐바이오", "삼천당제약", "펩트론", "한미약품", "SK바이오팜", "에이비엘바이오", "오스코텍", "보로노이", "에스티팜", "파마리서치", "휴젤", "클래시스", "디앤디파마텍"),
        "조선/방산" to listOf("HD현대중공업", "한화오션", "삼성중공업", "HD한국조선해양", "한화에어로스페이스", "현대로템", "LIG넥스원", "한국항공우주", "한화시스템", "HD현대마린", "HD현대미포", "풍산", "STX엔진", "한화엔진", "세진중공업"),
        "자동차/모빌리티" to listOf("현대차", "기아", "현대모비스", "현대위아", "HL만도", "성우하이텍", "에스엘", "서연이화", "현대글로비스", "화신", "명신산업"),
        "전력/원전" to listOf("HD현대일렉트릭", "효성중공업", "LS ELECTRIC", "LS", "두산에너빌리티", "제룡전기", "산일전기", "일진전기", "한국전력", "가온전선", "대한전선", "우리기술", "비에이치아이", "한전기술", "한전KPS", "보성파워텍"),
        "AI/로봇/SW" to listOf("NAVER", "카카오", "레인보우로보틱스", "두산로보틱스", "루닛", "뷰노", "솔트룩스", "코난테크놀로지", "크래프톤", "엔씨소프트", "더존비즈온", "유일로보틱스", "로보티즈", "티로보틱스", "삼현", "하이젠알앤엠", "폴라리스오피스", "이스트소프트"),
        "금융/지주" to listOf("KB금융", "신한지주", "하나금융지주", "우리금융지주", "메리츠금융지주", "삼성생명", "삼성화재", "미래에셋증권", "키움증권", "삼성물산", "SK", "LG", "한화", "두산", "카카오뱅크", "NH투자증권", "한국금융지주"),
        "화장품/엔터/소비" to listOf("아모레퍼시픽", "실리콘투", "에이피알", "한국콜마", "코스맥스", "하이브", "에스엠", "JYP Ent.", "와이지엔터테인먼트", "삼양식품", "농심", "CJ제일제당", "오리온")
    )

    private val ETF_PREFIXES = listOf("KODEX", "TIGER", "ACE", "RISE", "SOL", "PLUS", "HANARO", "KIWOOM", "TIMEFOLIO", "WON", "ETN", "KBSTAR", "ARIRANG", "KOSEF")

    private fun isEtfName(name: String): Boolean {
        val upper = name.uppercase(Locale.US)
        return ETF_PREFIXES.any { upper.startsWith(it) } || upper.contains("ETN")
    }

    private fun classifySector(name: String): String {
        if (isEtfName(name)) return "ETF/ETN"
        for ((sector, keywords) in SECTOR_KEYWORDS) {
            for (kw in keywords) {
                if (name.contains(kw)) return sector
            }
        }
        return "기타/개별주"
    }

    private fun parseNumber(text: String?, defaultVal: Double = 0.0): Double {
        if (text.isNullOrBlank()) return defaultVal
        val cleaned = text.replace(Regex("[^0-9.\\-+]"), "")
        if (cleaned.isEmpty() || cleaned == "+" || cleaned == "-" || cleaned == ".") return defaultVal
        return cleaned.toDoubleOrNull() ?: defaultVal
    }

    private fun getCached(key: String, ttlMs: Long): String? {
        val item = cacheStore[key] ?: return null
        return if (System.currentTimeMillis() - item.first < ttlMs) item.second else null
    }

    private fun setCached(key: String, data: String) {
        cacheStore[key] = Pair(System.currentTimeMillis(), data)
    }

    private fun httpGetBytes(url: String): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
            .header("Referer", "https://finance.naver.com/")
            .header("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw RuntimeException("HTTP ${res.code}")
            return res.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun httpGetUtf8(url: String): String = String(httpGetBytes(url), Charsets.UTF_8)
    private fun httpGetEucKr(url: String): String = String(httpGetBytes(url), eucKr)

    private fun nowString(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())

    private fun parseMobileStockItem(s: JSONObject, market: String): JSONObject {
        val code = s.optString("itemCode", "")
        val name = s.optString("stockName", "")
        val price = parseNumber(s.optString("closePrice", "0")).toInt()
        var rate = parseNumber(s.optString("fluctuationsRatio", "0"))
        var diff = parseNumber(s.optString("compareToPreviousClosePrice", "0")).toInt()
        val cmpCode = s.optJSONObject("compareToPreviousPrice")?.optString("code", "") ?: ""
        if (cmpCode == "4" || cmpCode == "5") {
            if (rate > 0) rate = -rate
            if (diff > 0) diff = -diff
        }
        val rawVal = parseNumber(s.optString("accumulatedTradingValue", "0"))
        val amountEok = if (rawVal > 0) round(rawVal / 10.0) / 10.0 else 0.0
        val vol = parseNumber(s.optString("accumulatedTradingVolume", "0")).toLong()
        val marketCap = parseNumber(s.optString("marketValue", "0")).toLong()
        val capText = s.optString("marketValueHangeul", "").ifBlank {
            if (marketCap > 0) String.format(Locale.KOREA, "%,d억", marketCap) else "-"
        }
        return JSONObject().apply {
            put("code", code)
            put("name", name)
            put("sector", classifySector(name))
            put("market", market)
            put("price", price)
            put("diff", diff)
            put("change", rate)
            put("amount", amountEok)
            put("volume", vol)
            put("marketCap", marketCap)
            put("marketCapText", capText)
            put("isEtf", isEtfName(name))
        }
    }

    private fun fetchIndexBasic(code: String): JSONObject {
        val d = JSONObject(httpGetUtf8("https://m.stock.naver.com/api/index/$code/basic"))
        val price = parseNumber(d.optString("closePrice", "0"))
        var rate = parseNumber(d.optString("fluctuationsRatio", "0"))
        var diff = parseNumber(d.optString("compareToPreviousClosePrice", "0"))
        val cmpCode = d.optJSONObject("compareToPreviousPrice")?.optString("code", "") ?: ""
        if (cmpCode == "4" || cmpCode == "5") {
            if (diff > 0) diff = -diff
            if (rate > 0) rate = -rate
        }
        return JSONObject().apply {
            put("code", code)
            put("price", price)
            put("diff", diff)
            put("rate", rate)
            put("status", d.optString("marketStatus", ""))
            put("localTradedAt", d.optString("localTradedAt", ""))
        }
    }

    private fun fetchUsdKrw(): JSONObject {
        return try {
            val root = JSONObject(httpGetUtf8("https://m.stock.naver.com/front-api/marketIndex/productDetail?category=exchange&reutersCode=FX_USDKRW"))
            val d = root.optJSONObject("result") ?: JSONObject()
            val price = parseNumber(d.optString("calcPrice", d.optString("closePrice", "0")))
            var rate = parseNumber(d.optString("fluctuationsRatio", "0"))
            val fType = d.optJSONObject("fluctuationsType")?.optString("code", "") ?: ""
            if ((fType == "4" || fType == "5") && rate > 0) rate = -rate
            JSONObject().apply {
                put("title", "원/달러 환율")
                put("val", String.format(Locale.KOREA, "%,.2f원", price))
                put("chg", rate)
            }
        } catch (_: Exception) {
            JSONObject().put("title", "원/달러 환율").put("val", "조회 대기").put("chg", 0.0)
        }
    }

    private fun fetchWorldIndex(symbol: String, title: String): JSONObject {
        return try {
            val d = JSONObject(httpGetUtf8("https://api.stock.naver.com/index/$symbol/basic"))
            val price = parseNumber(d.optString("closePrice", "0"))
            var rate = parseNumber(d.optString("fluctuationsRatio", "0"))
            val cmpCode = d.optJSONObject("compareToPreviousPrice")?.optString("code", "") ?: ""
            if ((cmpCode == "4" || cmpCode == "5") && rate > 0) rate = -rate
            JSONObject().apply {
                put("title", title)
                put("val", String.format(Locale.KOREA, "%,.2f", price))
                put("chg", rate)
            }
        } catch (_: Exception) {
            JSONObject().put("title", title).put("val", "조회 대기").put("chg", 0.0)
        }
    }

    private fun fetchQuantPage(sosok: Int): List<JSONObject> {
        val market = if (sosok == 0) "KOSPI" else "KOSDAQ"
        val html = httpGetEucKr("https://finance.naver.com/sise/sise_quant.naver?sosok=$sosok")
        val doc = Jsoup.parse(html)
        val rows = doc.select("table.type_2 tr")
        val items = mutableListOf<JSONObject>()
        val codeRegex = Regex("code=(\\d{6})")
        for (tr in rows) {
            val tds = tr.select("td")
            if (tds.size < 7) continue
            val link = tds[1].selectFirst("a") ?: continue
            val m = codeRegex.find(link.attr("href")) ?: continue
            val code = m.groupValues[1]
            val name = link.text().trim()
            val price = parseNumber(tds[2].text()).toInt()
            val change = parseNumber(tds[4].text())
            val volume = parseNumber(tds[5].text()).toLong()
            val amountMillion = parseNumber(tds[6].text())
            val amountEok = round(amountMillion / 10.0) / 10.0
            items.add(JSONObject().apply {
                put("code", code)
                put("name", name)
                put("sector", classifySector(name))
                put("market", market)
                put("price", price)
                put("diff", 0)
                put("change", change)
                put("amount", amountEok)
                put("volume", volume)
                put("marketCap", 0)
                put("marketCapText", "-")
                put("isEtf", isEtfName(name))
            })
        }
        return items
    }

    private fun fetchMobileRank(kind: String, market: String, pageSize: Int = 30): List<JSONObject> {
        val data = JSONObject(httpGetUtf8("https://m.stock.naver.com/api/stocks/$kind/$market?page=1&pageSize=$pageSize"))
        val arr = data.optJSONArray("stocks") ?: return emptyList()
        val items = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            if (s.optString("itemCode").isBlank() || s.optString("stockName").isBlank()) continue
            items.add(parseMobileStockItem(s, market))
        }
        return items
    }

    private fun fetchNaverThemes(): JSONArray {
        val html = httpGetEucKr("https://finance.naver.com/sise/theme.naver")
        val doc = Jsoup.parse(html)
        val rows = doc.select("table.type_1 tr")
        val themes = JSONArray()
        for (tr in rows) {
            val tds = tr.select("td")
            if (tds.size < 7) continue
            val aTheme = tds[0].selectFirst("a") ?: continue
            val name = aTheme.text().trim()
            val rate = parseNumber(tds[1].text())
            val lead1 = tds[6].text().trim()
            val lead2 = if (tds.size > 7) tds[7].text().trim() else ""
            val leaders = JSONArray().apply {
                if (lead1.isNotEmpty()) put(lead1)
                if (lead2.isNotEmpty()) put(lead2)
            }
            themes.put(JSONObject().apply {
                put("name", name)
                put("rate", rate)
                put("leaders", leaders)
                put("url", "https://finance.naver.com" + aTheme.attr("href"))
            })
            if (themes.length() >= 12) break
        }
        return themes
    }

    private fun fetchMarketBreadth(code: String): Triple<Int, Int, Int> {
        return try {
            val html = httpGetEucKr("https://finance.naver.com/sise/sise_index.naver?code=$code")
            val doc = Jsoup.parse(html)
            val vals = doc.select("dl.lst_kos_info dd.dn").map { parseNumber(it.text()).toInt() }
            if (vals.size >= 5) Triple(vals[0] + vals[1], vals[2], vals[3] + vals[4])
            else Triple(0, 0, 0)
        } catch (_: Exception) {
            Triple(0, 0, 0)
        }
    }

    private fun fetchInvestorSupply(sosok: String): JSONArray {
        val today = SimpleDateFormat("yyyyMMdd", Locale.KOREA).format(Date())
        val html = httpGetEucKr("https://finance.naver.com/sise/investorDealTrendDay.naver?bizdate=$today&sosok=$sosok&page=1")
        val doc = Jsoup.parse(html)
        val rows = doc.select("table.type_1 tr")
        val dateRegex = Regex("\\d{2}\\.\\d{2}\\.\\d{2}")
        val arr = JSONArray()
        for (tr in rows) {
            val tds = tr.select("td")
            if (tds.size < 4) continue
            val dt = tds[0].text().trim()
            if (!dateRegex.matches(dt)) continue
            arr.put(JSONObject().apply {
                put("date", dt)
                put("personal", parseNumber(tds[1].text()).toInt())
                put("foreign", parseNumber(tds[2].text()).toInt())
                put("institution", parseNumber(tds[3].text()).toInt())
            })
            if (arr.length() >= 10) break
        }
        return arr
    }

    private fun <T> safeCall(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (_: Exception) {
            fallback
        }
    }

    fun getSnapshotJson(): String {
        getCached("snapshot", CACHE_TTL_MS)?.let { return it }

        val fKospi = executor.submit(Callable { safeCall(JSONObject().put("code", "KOSPI").put("price", 0).put("diff", 0).put("rate", 0).put("status", "ERROR")) { fetchIndexBasic("KOSPI") } })
        val fKosdaq = executor.submit(Callable { safeCall(JSONObject().put("code", "KOSDAQ").put("price", 0).put("diff", 0).put("rate", 0).put("status", "ERROR")) { fetchIndexBasic("KOSDAQ") } })
        val fUsd = executor.submit(Callable { fetchUsdKrw() })
        val fIxic = executor.submit(Callable { fetchWorldIndex(".IXIC", "나스닥 종합") })
        val fInx = executor.submit(Callable { fetchWorldIndex(".INX", "S&P 500") })
        val fDji = executor.submit(Callable { fetchWorldIndex(".DJI", "다우존스") })
        val fQuantKp = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchQuantPage(0) } })
        val fQuantKq = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchQuantPage(1) } })
        val fUpKp = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("up", "KOSPI", 25) } })
        val fUpKq = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("up", "KOSDAQ", 25) } })
        val fDownKp = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("down", "KOSPI", 25) } })
        val fDownKq = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("down", "KOSDAQ", 25) } })
        val fCapKp = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("marketValue", "KOSPI", 30) } })
        val fCapKq = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchMobileRank("marketValue", "KOSDAQ", 30) } })
        val fThemes = executor.submit(Callable { safeCall(JSONArray()) { fetchNaverThemes() } })
        val fBreadthKp = executor.submit(Callable { fetchMarketBreadth("KOSPI") })
        val fBreadthKq = executor.submit(Callable { fetchMarketBreadth("KOSDAQ") })

        val merged = LinkedHashMap<String, JSONObject>()
        val buckets = listOf(
            fQuantKp.get(), fQuantKq.get(),
            fUpKp.get(), fUpKq.get(),
            fDownKp.get(), fDownKq.get(),
            fCapKp.get(), fCapKq.get()
        )
        for (bucket in buckets) {
            for (s in bucket) {
                val code = s.optString("code")
                if (!merged.containsKey(code)) {
                    merged[code] = s
                } else {
                    val exist = merged[code]!!
                    if (exist.optDouble("amount", 0.0) == 0.0 && s.optDouble("amount", 0.0) > 0.0) {
                        exist.put("amount", s.optDouble("amount", 0.0))
                    }
                }
            }
        }

        val sortedStocks = merged.values.sortedByDescending { it.optDouble("amount", 0.0) }
        val stocksArr = JSONArray()
        for (s in sortedStocks) stocksArr.put(s)

        val bKp = fBreadthKp.get()
        val bKq = fBreadthKq.get()

        val payload = JSONObject().apply {
            put("ok", sortedStocks.isNotEmpty())
            put("updatedAt", nowString())
            put("kospi", fKospi.get())
            put("kosdaq", fKosdaq.get())
            put("macros", JSONArray().apply {
                put(fUsd.get())
                put(fIxic.get())
                put(fInx.get())
                put(fDji.get())
            })
            put("breadth", JSONObject().apply {
                put("up", bKp.first + bKq.first)
                put("steady", bKp.second + bKq.second)
                put("down", bKp.third + bKq.third)
            })
            put("themes", fThemes.get())
            put("stocks", stocksArr)
        }.toString()

        if (sortedStocks.isNotEmpty()) {
            setCached("snapshot", payload)
        }
        return payload
    }

    private fun fetchAllMarketStocks(market: String): List<JSONObject> {
        val pageSize = 100
        val firstData = JSONObject(httpGetUtf8("https://m.stock.naver.com/api/stocks/marketValue/$market?page=1&pageSize=$pageSize"))
        val totalCount = firstData.optInt("totalCount", 0)
        val rawList = mutableListOf<JSONObject>()
        val firstArr = firstData.optJSONArray("stocks")
        if (firstArr != null) {
            for (i in 0 until firstArr.length()) {
                firstArr.optJSONObject(i)?.let { rawList.add(it) }
            }
        }

        val totalPages = if (totalCount > pageSize) min(35, ceil(totalCount.toDouble() / pageSize).toInt()) else 1
        if (totalPages > 1) {
            val futures = (2..totalPages).map { page ->
                executor.submit(Callable {
                    safeCall(emptyList<JSONObject>()) {
                        val d = JSONObject(httpGetUtf8("https://m.stock.naver.com/api/stocks/marketValue/$market?page=$page&pageSize=$pageSize"))
                        val arr = d.optJSONArray("stocks") ?: return@safeCall emptyList<JSONObject>()
                        val batch = mutableListOf<JSONObject>()
                        for (i in 0 until arr.length()) {
                            arr.optJSONObject(i)?.let { batch.add(it) }
                        }
                        batch
                    }
                })
            }
            for (f in futures) {
                rawList.addAll(f.get())
            }
        }

        val seen = HashSet<String>()
        val parsed = mutableListOf<JSONObject>()
        for (s in rawList) {
            val code = s.optString("itemCode", "")
            val name = s.optString("stockName", "")
            if (code.isBlank() || name.isBlank() || !seen.add(code)) continue
            parsed.add(parseMobileStockItem(s, market))
        }
        return parsed
    }

    fun getAllStocksJson(force: Boolean): String {
        if (!force) {
            getCached("all_stocks", ALL_STOCKS_TTL_MS)?.let { return it }
        }
        val fKp = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchAllMarketStocks("KOSPI") } })
        val fKq = executor.submit(Callable { safeCall(emptyList<JSONObject>()) { fetchAllMarketStocks("KOSDAQ") } })
        val kpList = fKp.get()
        val kqList = fKq.get()
        val combined = (kpList + kqList).sortedByDescending { it.optLong("marketCap", 0L) }
        val arr = JSONArray()
        for (s in combined) arr.put(s)

        val payload = JSONObject().apply {
            put("ok", combined.isNotEmpty())
            put("updatedAt", nowString())
            put("kospiCount", kpList.size)
            put("kosdaqCount", kqList.size)
            put("totalCount", combined.size)
            put("stocks", arr)
        }.toString()

        if (combined.isNotEmpty()) {
            setCached("all_stocks", payload)
        }
        return payload
    }

    fun getSupplyJson(market: String): String {
        val sosok = when (market.uppercase(Locale.US)) {
            "KOSDAQ" -> "02"
            "FUTURES" -> "03"
            else -> "01"
        }
        val key = "supply_$sosok"
        getCached(key, CACHE_TTL_MS)?.let { return it }

        val payload = try {
            val rows = fetchInvestorSupply(sosok)
            JSONObject().apply {
                put("ok", true)
                put("market", market)
                put("rows", rows)
            }.toString()
        } catch (e: Exception) {
            JSONObject().apply {
                put("ok", false)
                put("market", market)
                put("error", e.message ?: "error")
                put("rows", JSONArray())
            }.toString()
        }
        setCached(key, payload)
        return payload
    }
}
