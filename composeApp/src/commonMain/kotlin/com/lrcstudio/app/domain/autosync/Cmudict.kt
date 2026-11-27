package com.lrcstudio.app.domain.autosync

/**
 * HubertFA's `ds_cmudict-07b.txt`: one `word<TAB>phone phone …` entry per line,
 * lower-case ARPAbet phones.
 *
 * The dictionary that ships with the model (3.3 MiB) is parsed once and kept in
 * memory; a word's phones are looked up with its original spelling first and the
 * lower-cased spelling second, because the file itself is lower-case while
 * lyrics rarely are.
 */
class Cmudict private constructor(private val entries: Map<String, List<String>>) {

    val size: Int get() = entries.size

    fun phones(word: String): List<String>? = entries[word] ?: entries[word.lowercase()]

    companion object {
        fun parse(text: String): Cmudict {
            val entries = HashMap<String, List<String>>(200_000)
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim('\r', ' ', '\t')
                if (line.isEmpty()) continue
                val tab = line.indexOf('\t')
                if (tab <= 0) continue
                val word = line.substring(0, tab)
                val phones = line.substring(tab + 1).trim()
                if (phones.isEmpty()) continue
                entries[word] = phones.split(' ').filter { it.isNotEmpty() }
            }
            return Cmudict(entries)
        }
    }
}

/**
 * One line turned into the phone sequence the model aligns.
 *
 * [phones] is what the decoder walks: `SP` separators around every word and
 * phones prefixed by the model's language key (`en/hh`). [words] lists only the
 * words the dictionary knows; [phoneWordIndex] maps each phone to its index in
 * [words], or -1 for a separator. [missing] holds the tokens that had to be
 * skipped, so the caller can leave them without timings instead of guessing.
 */
data class PhoneSequence(
    val phones: List<String>,
    val words: List<String>,
    val phoneWordIndex: IntArray,
    val missing: List<String>
) {
    val nothingToAlign: Boolean get() = words.isEmpty()
}

/** Turns lyric tokens into the phone sequence with a CMU-style dictionary. */
object CmudictG2p {

    fun prepare(
        tokens: List<String>,
        dictionary: Cmudict,
        language: String = "en"
    ): PhoneSequence {
        val phones = ArrayList<String>(tokens.size * 4)
        val phoneWordIndex = ArrayList<Int>(tokens.size * 4)
        val words = ArrayList<String>(tokens.size)
        val missing = ArrayList<String>()
        phones += "SP"
        phoneWordIndex += -1

        for (token in tokens) {
            val pronunciation = dictionary.phones(token)
            if (pronunciation == null) {
                missing += token
                continue
            }
            val wordIndex = words.size
            words += token
            for (phone in pronunciation) {
                phones += if (language.isEmpty()) phone else "$language/$phone"
                phoneWordIndex += wordIndex
            }
            phones += "SP"
            phoneWordIndex += -1
        }
        return PhoneSequence(
            phones = phones,
            words = words,
            phoneWordIndex = phoneWordIndex.toIntArray(),
            missing = missing
        )
    }
}
