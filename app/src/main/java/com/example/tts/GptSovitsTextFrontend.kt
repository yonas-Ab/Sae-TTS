package com.example.tts

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class GptSovitsEncodedText(
    val phonemeIds: LongArray,
    val symbols: List<String>,
    val word2ph: IntArray,
)

/**
 * Offline G2P and phoneme-ID tokenizer for GPT-SoVITS v2 / v2ProPlus ONNX bundles.
 *
 * Uses zero network access: reads `onnx/symbols.json` (or `tokens.txt`), optional `onnx/zh_pinyin.json`,
 * optional `onnx/en_lexicon.json`, and the local `shared/lexicon-en-us.txt` if present.
 */
class GptSovitsTextFrontend(
    private val symbolToId: Map<String, Long>,
    private val enLexicon: Map<String, List<String>>,
    private val zhCharPinyin: Map<String, List<String>>,
) {
    private val unkId: Long = symbolToId["UNK"] ?: symbolToId["<unk>"] ?: symbolToId["SP"] ?: 0L
    private val commaId: Long = symbolToId[","] ?: unkId
    private val periodId: Long = symbolToId["."] ?: unkId

    fun encode(text: String, language: String): GptSovitsEncodedText {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            return GptSovitsEncodedText(longArrayOf(periodId), listOf("."), intArrayOf(1))
        }

        val lang = language.lowercase(Locale.ROOT)
        val symbols = mutableListOf<String>()
        val word2ph = mutableListOf<Int>()

        when (lang) {
            "zh" -> tokenizeChinese(cleaned, symbols, word2ph)
            "ja" -> tokenizeJapanese(cleaned, symbols, word2ph)
            else -> tokenizeEnglish(cleaned, symbols, word2ph)
        }

        if (symbols.isEmpty()) {
            symbols += "."
            word2ph += 1
        }

        val ids = LongArray(symbols.size) { idx ->
            val sym = symbols[idx]
            symbolToId[sym]
                ?: symbolToId[normalizeFallbackSymbol(sym)]
                ?: unkId
        }

        return GptSovitsEncodedText(
            phonemeIds = ids,
            symbols = symbols,
            word2ph = word2ph.toIntArray(),
        )
    }

    private fun tokenizeEnglish(
        text: String,
        outSymbols: MutableList<String>,
        outWord2Ph: MutableList<Int>,
    ) {
        val tokens = Regex("[A-Za-z']+|[0-9]+|[.,!?;:—\\-]").findAll(text).map { it.value }.toList()
        for (tok in tokens) {
            when {
                tok.length == 1 && tok[0] in PUNCT_TO_GPT_SOVITS -> {
                    val mapped = PUNCT_TO_GPT_SOVITS.getValue(tok[0])
                    outSymbols += mapped
                    outWord2Ph += 1
                }
                tok.all { it.isDigit() } -> {
                    val spoken = digitsToWords(tok)
                    for (w in spoken) {
                        val phones = wordToArpabet(w)
                        outSymbols += phones
                        outWord2Ph += phones.size
                    }
                }
                else -> {
                    val phones = wordToArpabet(tok)
                    outSymbols += phones
                    outWord2Ph += phones.size
                }
            }
        }
    }

    private fun tokenizeJapanese(
        text: String,
        outSymbols: MutableList<String>,
        outWord2Ph: MutableList<Int>,
    ) {
        val normalized = katakanaToHiragana(text)
        var i = 0
        while (i < normalized.length) {
            val ch = normalized[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (ch in PUNCT_TO_GPT_SOVITS) {
                outSymbols += PUNCT_TO_GPT_SOVITS.getValue(ch)
                outWord2Ph += 1
                i++
                continue
            }
            if (ch == 'ー') {
                // Lengthen previous vowel if possible
                val prevVowel = outSymbols.lastOrNull { it in setOf("a", "i", "u", "e", "o") }
                if (prevVowel != null) {
                    outSymbols += prevVowel
                    outWord2Ph += 1
                }
                i++
                continue
            }
            if (i + 1 < normalized.length) {
                val digraph = normalized.substring(i, i + 2)
                val phones = JA_DIGRAPHS[digraph]
                if (phones != null) {
                    outSymbols += phones
                    outWord2Ph += phones.size
                    i += 2
                    continue
                }
            }
            val mono = JA_MONOS[ch]
            if (mono != null) {
                outSymbols += mono
                outWord2Ph += mono.size
                i++
                continue
            }
            if (ch.code in 0x4E00..0x9FFF) {
                // Fallback if Kanji appears without a kanji dictionary: emit ZH/pinyin if known or short pause
                val zh = zhCharPinyin[ch.toString()]
                if (zh != null && zh.isNotEmpty()) {
                    outSymbols += zh
                    outWord2Ph += zh.size
                } else {
                    outSymbols += ","
                    outWord2Ph += 1
                }
                i++
                continue
            }
            if (ch.isLetter()) {
                val wordEnd = generateSequence(i) { idx ->
                    val next = idx + 1
                    if (next < normalized.length && normalized[next].isLetter() && normalized[next].code < 128) next else null
                }.last() + 1
                val word = normalized.substring(i, wordEnd)
                val phones = wordToArpabet(word)
                outSymbols += phones
                outWord2Ph += phones.size
                i = wordEnd
                continue
            }
            i++
        }
    }

    private fun tokenizeChinese(
        text: String,
        outSymbols: MutableList<String>,
        outWord2Ph: MutableList<Int>,
    ) {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (ch in PUNCT_TO_GPT_SOVITS) {
                outSymbols += PUNCT_TO_GPT_SOVITS.getValue(ch)
                outWord2Ph += 1
                i++
                continue
            }
            val key = ch.toString()
            val mapped = zhCharPinyin[key]
            if (!mapped.isNullOrEmpty()) {
                outSymbols += mapped
                outWord2Ph += mapped.size
                i++
                continue
            }
            if (ch.isLetter() && ch.code < 128) {
                val wordEnd = generateSequence(i) { idx ->
                    val next = idx + 1
                    if (next < text.length && text[next].isLetter() && text[next].code < 128) next else null
                }.last() + 1
                val phones = wordToArpabet(text.substring(i, wordEnd))
                outSymbols += phones
                outWord2Ph += phones.size
                i = wordEnd
                continue
            }
            if (ch.isDigit()) {
                val spoken = digitsToWords(key)
                for (w in spoken) {
                    val phones = wordToArpabet(w)
                    outSymbols += phones
                    outWord2Ph += phones.size
                }
            }
            i++
        }
    }

    private fun wordToArpabet(rawWord: String): List<String> {
        val clean = rawWord.lowercase(Locale.ROOT).trim('\'')
        if (clean.isEmpty()) return emptyList()
        enLexicon[clean]?.let { return it }

        // Rule-based English -> ARPAbet fallback (produces GPT-SoVITS v2 ARPAbet tokens)
        val out = mutableListOf<String>()
        var i = 0
        while (i < clean.length) {
            val rest = clean.substring(i)
            when {
                rest.startsWith("tion") -> { out += listOf("SH", "AH0", "N"); i += 4 }
                rest.startsWith("sion") -> { out += listOf("ZH", "AH0", "N"); i += 4 }
                rest.startsWith("igh") -> { out += "AY1"; i += 3 }
                rest.startsWith("ch") -> { out += "CH"; i += 2 }
                rest.startsWith("sh") -> { out += "SH"; i += 2 }
                rest.startsWith("th") -> { out += "TH"; i += 2 }
                rest.startsWith("ph") -> { out += "F"; i += 2 }
                rest.startsWith("ng") -> { out += "NG"; i += 2 }
                rest.startsWith("qu") -> { out += listOf("K", "W"); i += 2 }
                rest.startsWith("ee") || rest.startsWith("ea") -> { out += "IY1"; i += 2 }
                rest.startsWith("oo") -> { out += "UW1"; i += 2 }
                rest.startsWith("ai") || rest.startsWith("ay") -> { out += "EY1"; i += 2 }
                rest.startsWith("oi") || rest.startsWith("oy") -> { out += "OY1"; i += 2 }
                rest.startsWith("ou") || rest.startsWith("ow") -> { out += "AW1"; i += 2 }
                rest.startsWith("er") || rest.startsWith("ir") || rest.startsWith("ur") -> { out += "ER0"; i += 2 }
                rest.startsWith("ar") -> { out += listOf("AA1", "R"); i += 2 }
                rest.startsWith("or") -> { out += listOf("AO1", "R"); i += 2 }
                else -> {
                    when (clean[i]) {
                        'a' -> out += if (i == 0) "AE1" else "AH0"
                        'b' -> out += "B"
                        'c' -> out += if (i + 1 < clean.length && clean[i + 1] in "eiy") "S" else "K"
                        'd' -> out += "D"
                        'e' -> if (i != clean.lastIndex || clean.length <= 2) out += "EH1"
                        'f' -> out += "F"
                        'g' -> out += "G"
                        'h' -> out += "HH"
                        'i' -> out += "IH1"
                        'j' -> out += "JH"
                        'k' -> out += "K"
                        'l' -> out += "L"
                        'm' -> out += "M"
                        'n' -> out += "N"
                        'o' -> out += "AO1"
                        'p' -> out += "P"
                        'q' -> out += "K"
                        'r' -> out += "R"
                        's' -> out += "S"
                        't' -> out += "T"
                        'u' -> out += "AH1"
                        'v' -> out += "V"
                        'w' -> out += "W"
                        'x' -> out += listOf("K", "S")
                        'y' -> out += if (i == 0) "Y" else "IY0"
                        'z' -> out += "Z"
                    }
                    i++
                }
            }
        }
        return if (out.isEmpty()) listOf("AH0") else out
    }

    private fun normalizeFallbackSymbol(sym: String): String {
        if (sym.length >= 3 && sym.last().isDigit()) {
            val base = sym.dropLast(1)
            for (stress in listOf("0", "1", "2")) {
                if (symbolToId.containsKey("$base$stress")) return "$base$stress"
            }
            if (symbolToId.containsKey(base)) return base
        }
        return when (sym) {
            "—", ";" -> ","
            ":" -> ","
            else -> sym
        }
    }

    private fun digitsToWords(digits: String): List<String> {
        return digits.mapNotNull { ch ->
            when (ch) {
                '0' -> "zero"
                '1' -> "one"
                '2' -> "two"
                '3' -> "three"
                '4' -> "four"
                '5' -> "five"
                '6' -> "six"
                '7' -> "seven"
                '8' -> "eight"
                '9' -> "nine"
                else -> null
            }
        }
    }

    private fun katakanaToHiragana(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch in '\u30A1'..'\u30F6') {
                sb.append((ch.code - 0x60).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    companion object {
        private val PUNCT_TO_GPT_SOVITS = mapOf(
            ',' to ",",
            '，' to ",",
            '、' to ",",
            '.' to ".",
            '。' to ".",
            '!' to "!",
            '！' to "!",
            '?' to "?",
            '？' to "?",
            ';' to ",",
            '；' to ",",
            ':' to ",",
            '：' to ",",
            '-' to "-",
            '—' to "—",
            '…' to "…",
        )

        private val JA_DIGRAPHS: Map<String, List<String>> = mapOf(
            "きゃ" to listOf("ky", "a"), "きゅ" to listOf("ky", "u"), "きょ" to listOf("ky", "o"),
            "ぎゃ" to listOf("gy", "a"), "ぎゅ" to listOf("gy", "u"), "ぎょ" to listOf("gy", "o"),
            "しゃ" to listOf("sh", "a"), "しゅ" to listOf("sh", "u"), "しょ" to listOf("sh", "o"),
            "じゃ" to listOf("j", "a"), "じゅ" to listOf("j", "u"), "じょ" to listOf("j", "o"),
            "ちゃ" to listOf("ch", "a"), "ちゅ" to listOf("ch", "u"), "ちょ" to listOf("ch", "o"),
            "にゃ" to listOf("ny", "a"), "にゅ" to listOf("ny", "u"), "にょ" to listOf("ny", "o"),
            "ひゃ" to listOf("hy", "a"), "ひゅ" to listOf("hy", "u"), "ひょ" to listOf("hy", "o"),
            "びゃ" to listOf("by", "a"), "びゅ" to listOf("by", "u"), "びょ" to listOf("by", "o"),
            "ぴゃ" to listOf("py", "a"), "ぴゅ" to listOf("py", "u"), "ぴょ" to listOf("py", "o"),
            "みゃ" to listOf("my", "a"), "みゅ" to listOf("my", "u"), "みょ" to listOf("my", "o"),
            "りゃ" to listOf("ry", "a"), "りゅ" to listOf("ry", "u"), "りょ" to listOf("ry", "o"),
        )

        private val JA_MONOS: Map<Char, List<String>> = mapOf(
            'あ' to listOf("a"), 'い' to listOf("i"), 'う' to listOf("u"), 'え' to listOf("e"), 'お' to listOf("o"),
            'ぁ' to listOf("a"), 'ぃ' to listOf("i"), 'ぅ' to listOf("u"), 'ぇ' to listOf("e"), 'ぉ' to listOf("o"),
            'か' to listOf("k", "a"), 'き' to listOf("k", "i"), 'く' to listOf("k", "u"), 'け' to listOf("k", "e"), 'こ' to listOf("k", "o"),
            'が' to listOf("g", "a"), 'ぎ' to listOf("g", "i"), 'ぐ' to listOf("g", "u"), 'げ' to listOf("g", "e"), 'ご' to listOf("g", "o"),
            'さ' to listOf("s", "a"), 'し' to listOf("sh", "i"), 'す' to listOf("s", "u"), 'せ' to listOf("s", "e"), 'そ' to listOf("s", "o"),
            'ざ' to listOf("z", "a"), 'じ' to listOf("j", "i"), 'ず' to listOf("z", "u"), 'ぜ' to listOf("z", "e"), 'ぞ' to listOf("z", "o"),
            'た' to listOf("t", "a"), 'ち' to listOf("ch", "i"), 'つ' to listOf("ts", "u"), 'て' to listOf("t", "e"), 'と' to listOf("t", "o"),
            'だ' to listOf("d", "a"), 'ぢ' to listOf("j", "i"), 'づ' to listOf("z", "u"), 'で' to listOf("d", "e"), 'ど' to listOf("d", "o"),
            'な' to listOf("n", "a"), 'に' to listOf("n", "i"), 'ぬ' to listOf("n", "u"), 'ね' to listOf("n", "e"), 'の' to listOf("n", "o"),
            'は' to listOf("h", "a"), 'ひ' to listOf("h", "i"), 'ふ' to listOf("f", "u"), 'へ' to listOf("h", "e"), 'ほ' to listOf("h", "o"),
            'ば' to listOf("b", "a"), 'び' to listOf("b", "i"), 'ぶ' to listOf("b", "u"), 'べ' to listOf("b", "e"), 'ぼ' to listOf("b", "o"),
            'ぱ' to listOf("p", "a"), 'ぴ' to listOf("p", "i"), 'ぷ' to listOf("p", "u"), 'ぺ' to listOf("p", "e"), 'ぽ' to listOf("p", "o"),
            'ま' to listOf("m", "a"), 'み' to listOf("m", "i"), 'む' to listOf("m", "u"), 'め' to listOf("m", "e"), 'も' to listOf("m", "o"),
            'や' to listOf("y", "a"), 'ゆ' to listOf("y", "u"), 'よ' to listOf("y", "o"),
            'ら' to listOf("r", "a"), 'り' to listOf("r", "i"), 'る' to listOf("r", "u"), 'れ' to listOf("r", "e"), 'ろ' to listOf("r", "o"),
            'わ' to listOf("w", "a"), 'を' to listOf("o"), 'ん' to listOf("N"), 'っ' to listOf("cl"),
        )

        fun loadFromDirectory(onnxDir: File, sharedLexiconFile: File?): GptSovitsTextFrontend {
            val symbolsMap = loadSymbols(onnxDir)
            val enLexicon = loadEnglishLexicon(onnxDir, sharedLexiconFile)
            val zhMap = loadZhPinyinMap(onnxDir)
            return GptSovitsTextFrontend(symbolsMap, enLexicon, zhMap)
        }

        private fun loadSymbols(onnxDir: File): Map<String, Long> {
            val out = linkedMapOf<String, Long>()
            val jsonFile = File(onnxDir, "symbols.json")
            if (jsonFile.exists() && jsonFile.isFile) {
                runCatching {
                    val raw = jsonFile.readText(Charsets.UTF_8).trim()
                    if (raw.startsWith("[")) {
                        val arr = JSONArray(raw)
                        for (i in 0 until arr.length()) {
                            out[arr.getString(i)] = i.toLong()
                        }
                    } else if (raw.startsWith("{")) {
                        val obj = JSONObject(raw)
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            out[k] = obj.getLong(k)
                        }
                    }
                }
            }
            if (out.isEmpty()) {
                val tokensFile = File(onnxDir, "tokens.txt")
                if (tokensFile.exists() && tokensFile.isFile) {
                    tokensFile.forEachLine(Charsets.UTF_8) { line ->
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            val id = parts.last().toLongOrNull()
                            if (id != null) out[parts.dropLast(1).joinToString(" ")] = id
                        }
                    }
                }
            }
            return out
        }

        private fun loadEnglishLexicon(onnxDir: File, sharedLexiconFile: File?): Map<String, List<String>> {
            val map = hashMapOf<String, List<String>>()
            val jsonLex = File(onnxDir, "en_lexicon.json")
            if (jsonLex.exists() && jsonLex.isFile) {
                runCatching {
                    val obj = JSONObject(jsonLex.readText(Charsets.UTF_8))
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val word = keys.next().lowercase(Locale.ROOT)
                        val arr = obj.optJSONArray(word) ?: continue
                        val phones = List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotEmpty() }
                        if (phones.isNotEmpty()) map[word] = phones
                    }
                }
            }
            if (map.isEmpty() && sharedLexiconFile != null && sharedLexiconFile.exists()) {
                runCatching {
                    sharedLexiconFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        var count = 0
                        for (line in lines) {
                            if (count >= 45_000) break
                            val trimmed = line.trim()
                            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                            val idx = trimmed.indexOf(' ')
                            if (idx <= 0) continue
                            val word = trimmed.substring(0, idx).lowercase(Locale.ROOT)
                            val phones = trimmed.substring(idx + 1).trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                            if (phones.isNotEmpty()) {
                                map[word] = phones
                                count++
                            }
                        }
                    }
                }
            }
            return map
        }

        private fun loadZhPinyinMap(onnxDir: File): Map<String, List<String>> {
            val file = File(onnxDir, "zh_pinyin.json")
            if (!file.exists() || !file.isFile) return emptyMap()
            return runCatching {
                val obj = JSONObject(file.readText(Charsets.UTF_8))
                val map = hashMapOf<String, List<String>>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val ch = keys.next()
                    val arr = obj.optJSONArray(ch) ?: continue
                    val list = List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotEmpty() }
                    if (list.isNotEmpty()) map[ch] = list
                }
                map
            }.getOrDefault(emptyMap())
        }
    }
}
