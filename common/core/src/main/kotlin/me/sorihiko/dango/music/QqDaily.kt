package me.sorihiko.dango.music

import com.google.gson.JsonArray
import com.google.gson.JsonObject

/**
 * QQ 音乐的"每日 30 首"：它是每个账号每天一张的私人歌单，没有单独的接口。
 * 在首页推荐流里找到那张卡片（subtype 510），卡片的 id 就是歌单的 disstid，之后当普通歌单读。
 */
internal object QqDaily {
    class Card(val disstid: Long, val cover: String)

    /** 推荐流只认部分客户端类型：按顺序试，哪个给出了卡片就用哪个 */
    private val profiles = listOf(Triple(19, 2201, ""), Triple(24, 4747474, ""), Triple(20, 2241, "wk_v17"))
    private val title = Regex("每日\\s*30\\s*首")

    // 同一个账号几分钟内不重复找（打开歌单、首页卡片会连着要）
    private class Cached(val user: String, val at: Long, val day: Long, val card: Card)
    @Volatile private var cached: Cached? = null
    private const val TTL_MS = 10 * 60_000L

    /** 今天的卡片；找不到返回 null，请求都失败了抛最后一个错误 */
    fun find(account: NativeAccount): Card? {
        val now = System.currentTimeMillis()
        val day = today()
        cached?.let { if (it.user == account.userId && it.day == day && now - it.at < TTL_MS) return it.card }
        var failure: Exception? = null
        var answered = false
        for ((ct, cv, platform) in profiles) {
            val data = try {
                QqMusicSource.musicu("music.recommend.RecommendFeed", "get_recommend_feed", JsonObject().apply {
                    addProperty("direction", 0); addProperty("page", 1); addProperty("s_num", 0)
                    add("v_cache", JsonArray()); add("v_uniq", JsonArray())
                }, account, ct, cv, platform)
            } catch (e: Exception) {
                failure = e
                continue
            }
            answered = true
            val card = pick(data) ?: continue
            cached = Cached(account.userId, now, day, card)
            return card
        }
        if (!answered && failure != null) throw failure
        return null
    }

    /** 在推荐流里找"每日 30 首"：v_shelf → v_niche → v_card，subtype 510，或者标题是"每日30首" */
    private fun pick(data: JsonObject): Card? {
        val cards = data.array("v_shelf").asSequence()
            .mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            .flatMap { it.array("v_niche").asSequence() }
            .mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            .flatMap { it.array("v_card").asSequence() }
            .mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            .toList()
        val card = cards.firstOrNull { it.number("subtype") == 510L }
            ?: cards.firstOrNull { title.containsMatchIn(it.text("title")) }
            ?: return null
        val id = card.text("id").toLongOrNull()?.takeIf { it > 0 }
            ?: card.obj("miscellany")?.text("dirid")?.toLongOrNull()?.takeIf { it > 0 }
            ?: return null
        return Card(id, card.text("cover").takeIf { it.startsWith("http") }.orEmpty())
    }

    /** 北京时间的第几天（每日推荐按这个换） */
    private fun today(): Long = (System.currentTimeMillis() + 8 * 3_600_000L) / 86_400_000L
}
