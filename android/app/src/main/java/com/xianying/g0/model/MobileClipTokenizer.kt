package com.xianying.g0.model

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale

class MobileClipTokenizer(
    bpeStream: InputStream,
    private val contextLength: Int = 77,
) {
    private val byteEncoder: Map<Int, Char> = bytesToUnicode()
    private val byteEncoderByByte = byteEncoder.toList().toMap()
    private val mergeRanks: Map<String, Int>
    private val encoder: Map<String, Int>
    private val cache = mutableMapOf<String, String>()
    private val pattern = Regex(
        """(?i)<start_of_text>|<end_of_text>|'s|'t|'re|'ve|'m|'ll|'d|[\p{L}]+|[\p{N}]|[^\s\p{L}\p{N}]+"""
    )

    init {
        val lines = BufferedReader(
            InputStreamReader(bpeStream, StandardCharsets.UTF_8)
        ).useLines { it.toList() }
        val mergeLines = lines.drop(1).take(49_152 - 256 - 2 + 1)
        val merges = mergeLines.map { line ->
            val parts = line.split(' ')
            require(parts.size == 2) { "invalid BPE merge line" }
            parts[0] to parts[1]
        }
        mergeRanks = merges.mapIndexed { index, pair ->
            "${pair.first}${pair.second}" to index
        }.toMap()

        val vocab = ArrayList<String>()
        vocab += byteEncoderByByte.values.map { it.toString() }
        vocab += byteEncoderByByte.values.map { "$it</w>" }
        merges.forEach { (first, second) -> vocab += "$first$second" }
        vocab += "<start_of_text>"
        vocab += "<end_of_text>"
        encoder = vocab.mapIndexed { index, token -> token to index }.toMap()
        cache["<start_of_text>"] = "<start_of_text>"
        cache["<end_of_text>"] = "<end_of_text>"
    }

    fun encode(text: String): LongArray {
        val cleaned = text.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
        val tokens = ArrayList<Int>()
        tokens += START_TOKEN_ID
        pattern.findAll(cleaned).forEach { match ->
            val encoded = buildString {
                match.value.toByteArray(StandardCharsets.UTF_8).forEach { byte ->
                    append(
                        byteEncoderByByte[byte.toInt() and 0xFF]
                            ?: error("missing byte encoder")
                    )
                }
            }
            val bpe = bpe(encoded)
            bpe.split(' ').forEach { piece ->
                tokens += encoder[piece] ?: UNK_TOKEN_ID
            }
        }
        tokens += END_TOKEN_ID
        if (tokens.size > contextLength) {
            while (tokens.size > contextLength) tokens.removeAt(tokens.lastIndex)
            tokens[tokens.lastIndex] = END_TOKEN_ID
        }
        val result = LongArray(contextLength)
        tokens.forEachIndexed { index, token -> result[index] = token.toLong() }
        return result
    }

    private fun bpe(token: String): String {
        cache[token]?.let { return it }
        var word: MutableList<String> = token.dropLast(1)
            .map { it.toString() }
            .toMutableList()
        word += token.last().toString() + "</w>"
        var pairs = pairs(word)
        if (pairs.isEmpty()) return "$token</w>"

        while (true) {
            val bigram = pairs.minByOrNull { pair ->
                mergeRanks["${pair.first}${pair.second}"] ?: Int.MAX_VALUE
            } ?: break
            val rank = mergeRanks["${bigram.first}${bigram.second}"]
            if (rank == null || rank == Int.MAX_VALUE) break

            val next = ArrayList<String>()
            var index = 0
            while (index < word.size) {
                if (
                    index < word.size - 1 &&
                    word[index] == bigram.first &&
                    word[index + 1] == bigram.second
                ) {
                    next += bigram.first + bigram.second
                    index += 2
                } else {
                    next += word[index]
                    index += 1
                }
            }
            word = next
            if (word.size == 1) break
            pairs = pairs(word)
        }
        val joined = word.joinToString(" ")
        cache[token] = joined
        return joined
    }

    private fun pairs(word: List<String>): Set<Pair<String, String>> {
        if (word.size < 2) return emptySet()
        return word.zipWithNext().toSet()
    }

    private fun bytesToUnicode(): Map<Int, Char> {
        val bytes = ArrayList<Int>()
        bytes += ('!'.code..'~'.code)
        bytes += ('¡'.code..'¬'.code)
        bytes += ('®'.code..'ÿ'.code)
        val chars = ArrayList<Int>()
        chars += bytes
        var extra = 0
        for (byte in 0..255) {
            if (byte !in bytes) {
                bytes += byte
                chars += 256 + extra
                extra += 1
            }
        }
        return bytes.zip(chars.map { it.toChar() }).toMap()
    }

    private companion object {
        const val START_TOKEN_ID = 49406
        const val END_TOKEN_ID = 49407
        const val UNK_TOKEN_ID = 0
    }
}
