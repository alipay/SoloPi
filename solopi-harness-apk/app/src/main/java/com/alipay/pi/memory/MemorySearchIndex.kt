package com.alipay.pi.memory

import com.alipay.pi.data.db.MemoryEntity
import java.util.Locale
import kotlin.math.ln
import kotlin.math.max

/** Local lexical ranking for memory search. */
internal object MemorySearchIndex {
    private val word = Regex("[a-z0-9]+")
    private val stopTerms = setOf(
        "帮我", "给我", "一下", "我的", "不要", "这个", "那个", "可以", "一个", "用户",
        "今天", "这次", "现在", "什么", "怎么", "我们", "一些", "看看",
        "the", "and", "for", "with", "what", "when", "this", "that", "please"
    )

    fun search(items: List<MemoryEntity>, query: String, limit: Int): List<MemoryEntity> {
        if (limit <= 0) return emptyList()
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return items.sortedByDescending { it.updatedAt }.take(limit)
        val terms = tokenize(normalized).distinct().filterNot { it in stopTerms }
        if (terms.isEmpty()) {
            return items.filter { item ->
                listOf(item.topic, item.content, item.keywords).any { it.contains(normalized, ignoreCase = true) }
            }.sortedByDescending { it.updatedAt }.take(limit)
        }

        val documents = items.map { item ->
            val counts = mutableMapOf<String, Int>()
            fun add(text: String, weight: Int) {
                tokenize(text.lowercase(Locale.ROOT)).forEach { counts[it] = (counts[it] ?: 0) + weight }
            }
            add(item.content, 1)
            add(item.topic, 2)
            add(item.keywords, 2)
            counts
        }
        if (documents.isEmpty()) return emptyList()
        val lengths = documents.map { it.values.sum() }
        val averageLength = lengths.average().coerceAtLeast(1.0)
        val frequencies = terms.associateWith { term -> documents.count { term in it } }
        val corpus = max(items.size, 50).toDouble()

        return items.indices.mapNotNull { index ->
            val item = items[index]
            val doc = documents[index]
            val matched = terms.filter { it in doc }
            val fields = listOf(item.topic, item.content, item.keywords).map { it.lowercase(Locale.ROOT) }
            val shortPhraseHit = normalized.length in 1..40 && fields.any { normalized in it }
            if (matched.isEmpty() && !shortPhraseHit) return@mapNotNull null
            val strong = matched.filterNot(::isSingleHan)
            val keywordHit = item.keywords.split(',', '，', ';', '；').asSequence()
                .map { it.trim().lowercase(Locale.ROOT) }.filter { it.length >= 2 }
                .any { it in normalized }
            val relevant = shortPhraseHit || keywordHit || strong.size >= 2 ||
                (strong.size == 1 && frequencies[strong.single()] == 1 &&
                    tokenize(item.keywords.lowercase(Locale.ROOT)).contains(strong.single())) ||
                (terms.size == 1 && (strong.isNotEmpty() || normalized.length == 1))
            if (!relevant) return@mapNotNull null

            val norm = 1.2 * (1 - 0.75 + 0.75 * lengths[index] / averageLength)
            val score = matched.sumOf { term ->
                val tf = doc.getValue(term)
                val df = frequencies.getValue(term)
                val idf = ln(1 + (corpus - df + 0.5) / (df + 0.5))
                idf * tf * 2.2 / (tf + norm)
            } + if (shortPhraseHit) 1.0 else 0.0
            item to score
        }.sortedWith(compareByDescending<Pair<MemoryEntity, Double>> { it.second }
            .thenByDescending { it.first.updatedAt }.thenBy { it.first.id })
            .take(limit).map { it.first }
    }

    fun searchTerms(normalized: String): Set<String> = tokenize(normalized)
        .filterNot { it in stopTerms || isSingleHan(it) }.toSet()

    private fun tokenize(text: String): List<String> {
        val result = mutableListOf<String>()
        val han = StringBuilder()
        fun flush() {
            if (han.length == 1) result += han.toString()
            else for (i in 0 until han.length - 1) result += han.substring(i, i + 2)
            han.clear()
        }
        var offset = 0
        while (offset < text.length) {
            val char = text[offset]
            if (Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN) {
                han.append(char)
                offset++
            } else {
                flush()
                val match = word.matchAt(text, offset)
                if (match == null) offset++ else {
                    result += match.value
                    offset = match.range.last + 1
                }
            }
        }
        flush()
        return result
    }

    private fun isSingleHan(term: String) = term.length == 1 &&
        Character.UnicodeScript.of(term[0].code) == Character.UnicodeScript.HAN
}
