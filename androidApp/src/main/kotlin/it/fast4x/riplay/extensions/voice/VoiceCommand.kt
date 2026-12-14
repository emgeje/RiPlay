package it.fast4x.riplay.extensions.voice

import java.text.Normalizer

/**
 * A playback action understood from a spoken sentence.
 *
 * The parser never touches Android or the player: it only turns text into one of
 * these commands, which makes it unit testable on the JVM.
 */
sealed interface VoiceCommand {
    data class PlaySong(val query: String) : VoiceCommand

    data class PlayPlaylist(val name: String) : VoiceCommand

    data object Pause : VoiceCommand

    data object Resume : VoiceCommand

    data object Next : VoiceCommand

    data object Previous : VoiceCommand

    data object Replay : VoiceCommand

    data object LoopSong : VoiceCommand

    data object LoopQueue : VoiceCommand

    data object LoopOff : VoiceCommand

    data object Shuffle : VoiceCommand

    data object Unknown : VoiceCommand
}

/**
 * Result of looking at all the hypotheses returned by a hands-free session.
 *
 * The recognizer can split "Hello RiPlay, next" into a wake-word-only result
 * followed by the command, or it can clip the beginning of the wake word
 * because the detector starts it after speech has already begun.
 */
sealed interface HandsFreeSelection {
    data class Command(val text: String, val wakeWord: Boolean) : HandsFreeSelection

    data object WakeWordOnly : HandsFreeSelection

    data object Ignore : HandsFreeSelection
}

/**
 * Picks the speech recognizer language and the hints that go with it.
 *
 * The parser understands English and Hungarian sentences. The recognizer has
 * to be told which language to expect, otherwise it transcribes the commands
 * through the wrong model ("play" came back as "plei" on an Italian device),
 * so it follows the app language when the parser supports it and falls back to
 * English otherwise.
 */
object VoiceCommandLanguage {
    const val ENGLISH = "en-US"
    const val HUNGARIAN = "hu-HU"

    /** [languageCode] is a language code or tag such as "hu", "hu-HU" or "en_US". */
    fun recognizerTag(languageCode: String?): String =
        when (languageCode?.lowercase()?.substringBefore('-')?.substringBefore('_')) {
            "hu" -> HUNGARIAN
            else -> ENGLISH
        }

    fun biasingStrings(recognizerTag: String): List<String> = when (recognizerTag) {
        // Phrase biasing made the server reject longer Hungarian sentences
        // with ERROR_NETWORK on a test device, so none is sent.
        HUNGARIAN -> emptyList()
        else -> listOf(
            "RiPlay", "Hello RiPlay", "Hello",
            "next", "previous", "pause", "continue", "replay",
            "shuffle", "loop", "stop"
        )
    }
}

/**
 * Turns a recognized utterance such as "play faded" or "play songs from my gym
 * playlist" into a [VoiceCommand].
 *
 * English and Hungarian sentences are both understood, whatever language the
 * recognizer was set to. Hungarian accents are folded away by [normalize]
 * ("előző" becomes "elozo"), so the Hungarian patterns below are written
 * without accents.
 */
object VoiceCommandParser {

    private val wakeWord = Regex(
        "^(?:(?:(?:hey|hi|ok|okay|yo) )?(?:riplay|ri play|r i play|rip lay|rip play|ryplay|ry play|rye play)|hello(?: (?:riplay|ri play))?|(?:ciao|chao|chow) (?:riplay|ri play|riply)|(?:szia|hali|helo|hej|he) (?:riplay|ri play|riply|riple|ri ple|rip lay))(?: |$)"
    )

    /**
     * Recognition errors around "RiPlay" are common, especially in noisy
     * hands-free sessions. These phrases are compared with a small edit
     * distance so "riply", "ryplay" or a clipped "i play" still wake the app.
     */
    private val wakeWordPhrases = listOf(
        "riplay", "ri play", "r i play", "rip lay", "rip play", "ryplay", "ry play",
        "rye play", "hello", "hello riplay", "hello ri play",
        "hey riplay", "hi riplay", "ok riplay", "okay riplay", "yo riplay",
        "hey ri play", "okay ri play",
        "ciao riplay", "ciao ri play", "ciao rip lay",
        "chao riplay", "chao ri play", "chow riplay",
        // Hungarian: a Hungarian recognizer tends to write "RiPlay" as "ríplé".
        "riple", "ri ple", "szia", "szia riplay", "szia ri play", "szia riple",
        "hali riplay", "hej riplay", "he riplay"
    )

    private val exactCommandWords = setOf(
        "play", "replay", "pause", "stop", "next", "previous", "back", "resume",
        "continue", "shuffle", "loop",
        "jatszd", "jatssz", "szunet", "allj", "folytasd", "folytatas", "kovetkezo",
        "elozo", "vissza", "tovabb", "ujra", "keveres", "keverd", "ismetles", "ismeteld",
        "lejatszas"
    )

    private val greetingWords = setOf(
        "hello", "hey", "hi", "ok", "okay", "yo", "ciao", "chao", "chow",
        "szia", "hali", "helo", "hej", "he"
    )

    private const val WAKE_WORD_SIMILARITY = 0.78
    private const val WAKE_WORD_MISHEAR_SIMILARITY = 0.75
    private const val MAX_WAKE_WORDS = 3

    private val politeness = Regex(
        "^(?:hey|hi|ok|okay|yo|ciao|chao|please|could you|can you|would you|will you|i want you to|i would like to|i want to|i wanna|lets|let us|just|szia|kerlek|legyszi|legyszives|legy szives|legyel szives|tudnad|szeretnem ha)(?: |$)"
    )

    private val playlistFrom = Regex(
        "^(?:play|put on|start|shuffle) (?:the )?(?:(?:songs|tracks|music|everything) )?(?:from|in|on) (?:the |my )?(.+?) (?:playlist|list)$"
    )

    private val playlistDirect = Regex(
        "^(?:play|put on|start|shuffle) (?:the |my |our )?(.+?) playlist$"
    )

    private val playlistKeyword = Regex(
        "^(?:play|put on|start|shuffle) playlist (?:called |named )?(.+)$"
    )

    private val loopOff = listOf(
        Regex("^(?:stop|turn off|disable|cancel|kill|remove) (?:the )?(?:loop|looping|repeat|repeating|repeat mode|loop mode)$"),
        Regex("^(?:no loop|loop off|repeat off|stop the loop|dont loop|do not loop)$")
    )

    private val loopSong = listOf(
        Regex("^(?:loop|repeat) (?:the |this |current |one )?(?:song|track|one|it|tune|this)$"),
        Regex("^(?:set )?(?:repeat|loop) (?:mode )?(?:to )?one$")
    )

    private val loopQueue = listOf(
        Regex("^(?:loop|repeat)(?: (?:the |this |whole |entire )?(?:queue|playlist|list|everything|songs|all))?$"),
        Regex("^(?:loop|repeat) all(?: songs| tracks)?$"),
        Regex("^(?:turn on|enable|start) (?:the )?loop(?: mode)?$")
    )

    private val replay = Regex(
        "^(?:replay|replay (?:the |this )?(?:song|track|it)|play (?:it|this song|the song|this track|that song) again|play again|restart(?: the song| this song| it| the track)?|start over|from the beginning|back to the beginning)$"
    )

    private val shuffle = listOf(
        Regex("^(?:shuffle|randomize|randomise|mix it up|mix up)(?: (?:the |this |my )?(?:song|songs|queue|playlist|music|list|tracks|everything))?$"),
        Regex("^(?:turn on|enable|start) (?:the )?shuffle(?: mode)?$")
    )

    private val pause = Regex(
        "^(?:pause|stop|stop playing|stop the music|stop music|hold on|hold)(?: (?:the )?(?:music|song|playback|playing|it))?$"
    )

    private val resume = Regex(
        "^(?:resume|resume playing|resume playback|continue|continue playing|unpause|keep playing|carry on)(?: (?:the )?(?:song|music|playback|playing|it))?$"
    )

    private val next = Regex(
        "^(?:next|next song|next track|skip|skip song|skip track|skip this(?: song| track)?|skip to (?:the )?next(?: song| track)?|play (?:the )?next(?: song| track)?|go to (?:the )?next(?: song| track)?)$"
    )

    private val previous = Regex(
        "^(?:previous|previous song|previous track|last song|last track|go back|back|play (?:the )?previous(?: song| track)?|go to (?:the )?previous(?: song| track)?)$"
    )

    private val playAlone = Regex(
        "^(?:play|put on|start) (?:some |the |any )?(?:music|songs|something)$|^(?:play|start|put on)$"
    )

    private val playPrefix = Regex(
        "^(?:play|put on|start|listen to) (.+)$"
    )

    // Hungarian patterns, written without accents (see [normalize]).
    private val trailingPoliteness = Regex(" (?:kerlek|legyszi|legyszives|legy szives)$")

    private const val HU_PLAY_VERB =
        "(?:jatszd(?: le)?|inditsd(?: el)?|tedd be|keverd(?: meg)?|hallgassuk meg)"

    private val huPlaylistNamed = Regex(
        "^$HU_PLAY_VERB (?:(?:a )?(?:dalokat|szamokat|zeneket|mindent) )?(?:a |az )?(?:sajat )?(.+?) (?:nevu |cimu )?(?:lejatszasi )?(?:listat|listamat|listankat|listajat|listarol|listambol|listabol)$"
    )

    private val huPlaylistKeyword = Regex(
        "^$HU_PLAY_VERB (?:a |az )?(?:lejatszasi )?listat (?:amelynek a neve |aminek a neve )?(.+)$"
    )

    private val huPlaylistNoun = Regex(
        "^(?:a |az )?(?:sajat )?(.+?) (?:lejatszasi )?listam? (?:lejatszasa|inditasa)$"
    )

    private val huLoopOff = Regex(
        "^(?:ismetles (?:ki|le|kikapcsolasa)|kapcsold ki az ismetlest|allitsd le az ismetlest|ne ismetelj|nincs ismetles)$"
    )

    private val huLoopSong = Regex(
        "^(?:(?:ismeteld|ismetles)(?: (?:ezt|ezt a|a|az aktualis|a mostani))? (?:dalt|szamot|dal|szam)|dal ismetlese|ismeteld ezt)$"
    )

    private val huLoopQueue = Regex(
        "^(?:(?:ismeteld|ismetles)(?: (?:a |az )?(?:egesz |teljes )?(?:listat|lista|varolistat|varolista|mindet|osszeset|mindent))?|kapcsold be az ismetlest|ismetles be(?:kapcsolasa)?)$"
    )

    private val huReplay = Regex(
        "^(?:ujra|ujrajatszas|jatszd (?:le )?ujra|meg egyszer|elolrol|kezdd (?:elolrol|ujra)|inditsd ujra(?: a dalt)?|ujrainditas)$"
    )

    private val huShuffle = Regex(
        "^(?:keveres(?: be)?|keverd(?: meg| ossze)?(?: (?:a |az )?(?:dalokat|szamokat|listat|varolistat|zenet|zeneket|mindent))?|kevert lejatszas|veletlenszeru(?: lejatszas| sorrend)?|veletlen sorrend|kapcsold be a keverest)$"
    )

    private val huPause = Regex(
        "^(?:szunet|szuneteltetes|szuneteltess|szuneteltesd(?: a (?:zenet|dalt|lejatszast))?|allj(?: meg)?|alljon meg|allitsd (?:meg|le)(?: a (?:zenet|dalt|lejatszast))?|megallitas|leallitas|csend)$"
    )

    private val huResume = Regex(
        "^(?:folytatas|folytasd(?: a (?:zenet|dalt|lejatszast))?|folytassuk|lejatszas|inditas|inditsd el|mehet|zene|(?:jatszd(?: le)?|jatssz)(?: valamit| zenet| egy kis zenet| zenet valamit)?)$"
    )

    private val huNext = Regex(
        "^(?:(?:a )?kovetkezo(?: dal| szam)?|kovetkezot|jatszd (?:le )?a kovetkezot|ugorj(?: tovabb| a kovetkezore)?|ugord at|atugras|tovabb|leptess(?: tovabb)?)$"
    )

    private val huPrevious = Regex(
        "^(?:(?:az )?elozo(?: dal| szam)?|elozot|jatszd (?:le )?az elozot|vissza|menj vissza|lepj vissza|ugorj vissza|ugorj az elozore)$"
    )

    private val huPlayPrefix = Regex(
        "^(?:jatszd le|jatszd|jatssz|inditsd el|tedd be|hallgassuk meg|halljuk|szeretnem hallani) (.+)$"
    )

    /** Words that cannot be a playlist name on their own ("keverd meg a listat"). */
    private val notAPlaylistName = setOf("a", "az", "egy", "ezt", "azt", "sajat", "lejatszasi")

    /**
     * True when the utterance starts with a wake word ("Hello" or "RiPlay").
     *
     * Hands-free listening needs this check: while music is playing the
     * microphone also hears the song, and a lyric containing "stop", "hold on"
     * or "play ..." would otherwise be executed as a real command.
     */
    fun hasWakeWord(rawInput: String): Boolean =
        wakeWordPrefixLength(normalize(rawInput)) != null

    /** True when the utterance is only the wake word ("Hello", "RiPlay"). */
    fun isWakeWordOnly(rawInput: String): Boolean {
        val text = normalize(rawInput)
        if (text.isEmpty() || !hasWakeWord(text)) return false
        return stripWakeWord(text).isEmpty()
    }

    /**
     * Picks the best transcript from a hands-free recognition session.
     *
     * Prefer a hypothesis that contains the wake word and a command. If the
     * wake word was clipped because the recognizer starts after the detector
     * hears speech, a clear command is still accepted. A wake-word-only result
     * asks the caller to open a short follow-up session.
     *
     * When [requireWakeWord] is true (music playing, so lyrics could be picked
     * up) a session that contains no wake word is ignored; a wake word in any
     * hypothesis still legitimizes the command arriving as another hypothesis.
     */
    fun selectHandsFree(
        hypotheses: List<String>,
        requireWakeWord: Boolean = false,
    ): HandsFreeSelection {
        val usable = hypotheses
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (usable.isEmpty()) return HandsFreeSelection.Ignore

        val withWakeWord = usable.filter(::hasWakeWord)
        if (withWakeWord.isNotEmpty()) {
            withWakeWord
                .firstOrNull { !isWakeWordOnly(it) && parse(it) != VoiceCommand.Unknown }
                ?.let { return HandsFreeSelection.Command(it, wakeWord = true) }

            // "Hello" and the command can arrive as two hypotheses. The command
            // is more useful than opening another session.
            usable
                .firstOrNull { !hasWakeWord(it) && parse(it) != VoiceCommand.Unknown }
                ?.let { return HandsFreeSelection.Command(it, wakeWord = false) }

            if (withWakeWord.any(::isWakeWordOnly)) return HandsFreeSelection.WakeWordOnly
            return HandsFreeSelection.Ignore
        }

        if (requireWakeWord) return HandsFreeSelection.Ignore

        usable
            .firstOrNull { parse(it) != VoiceCommand.Unknown }
            ?.let { return HandsFreeSelection.Command(it, wakeWord = false) }
        return HandsFreeSelection.Ignore
    }

    private val barePlayVerbs = setOf(
        "play", "play the song", "play the song called", "play song",
        "jatszd", "jatszd le", "jatssz", "inditsd el", "tedd be", "hallgassuk meg"
    )

    /**
     * True when the utterance is only a play verb ("Játszd le", "play"): the
     * recognizer often closes the session in the short pause before the title,
     * so the caller can keep listening for the rest of the sentence.
     */
    fun isBarePlayVerb(rawInput: String): Boolean =
        stripPoliteness(stripWakeWord(normalize(rawInput)))
            .replace(trailingPoliteness, "") in barePlayVerbs

    fun parse(rawInput: String): VoiceCommand {
        val text = stripPoliteness(stripWakeWord(normalize(rawInput)))
            .replace(trailingPoliteness, "")
        if (text.isEmpty()) return VoiceCommand.Unknown

        classifyPlaylist(text)?.let { return it }

        if (loopOff.any { it.matches(text) } || huLoopOff.matches(text)) return VoiceCommand.LoopOff
        if (loopSong.any { it.matches(text) } || huLoopSong.matches(text)) return VoiceCommand.LoopSong
        if (loopQueue.any { it.matches(text) } || huLoopQueue.matches(text)) return VoiceCommand.LoopQueue
        if (replay.matches(text) || huReplay.matches(text)) return VoiceCommand.Replay
        if (shuffle.any { it.matches(text) } || huShuffle.matches(text)) return VoiceCommand.Shuffle
        if (pause.matches(text) || huPause.matches(text)) return VoiceCommand.Pause
        if (resume.matches(text) || huResume.matches(text)) return VoiceCommand.Resume
        if (next.matches(text) || huNext.matches(text)) return VoiceCommand.Next
        if (previous.matches(text) || huPrevious.matches(text)) return VoiceCommand.Previous
        if (playAlone.matches(text)) return VoiceCommand.Resume

        val playQuery = (playPrefix.find(text) ?: huPlayPrefix.find(text))?.groupValues?.getOrNull(1)
        val query = playQuery?.let(::cleanSongQuery)
        if (!query.isNullOrEmpty()) return VoiceCommand.PlaySong(query)

        return VoiceCommand.Unknown
    }

    private fun classifyPlaylist(text: String): VoiceCommand.PlayPlaylist? {
        val name = (playlistFrom.find(text)?.groupValues?.getOrNull(1)
            ?: playlistDirect.find(text)?.groupValues?.getOrNull(1)
            ?: playlistKeyword.find(text)?.groupValues?.getOrNull(1)
            ?: huPlaylistNamed.find(text)?.groupValues?.getOrNull(1)
            ?: huPlaylistKeyword.find(text)?.groupValues?.getOrNull(1)
            ?: huPlaylistNoun.find(text)?.groupValues?.getOrNull(1))
            ?.trim()
            ?.trim('\'', '"')
            ?.trim()
        return if (name.isNullOrEmpty() || name in notAPlaylistName) null else VoiceCommand.PlayPlaylist(name)
    }

    private fun cleanSongQuery(raw: String): String {
        var query = raw.trim()
        while (true) {
            val stripped = query
                .removePrefix("the ")
                .removePrefix("a ")
                .removePrefix("an ")
                .removePrefix("some ")
                .removePrefix("song called ")
                .removePrefix("track called ")
                .removePrefix("song named ")
                .removePrefix("track named ")
                .removePrefix("called ")
                .removePrefix("named ")
                // Hungarian articles and "the song ..." forms.
                .removePrefix("az ")
                .removePrefix("egy ")
                .removePrefix("dalt ")
                .removePrefix("szamot ")
            query = if (stripped == query) break else stripped.trim()
        }
        // "jatszd le a Faded cimu dalt" -> "faded"
        query = query
            .removeSuffix(" kerlek")
            .removeSuffix(" cimu dalt")
            .removeSuffix(" cimu szamot")
            .removeSuffix(" cimu dalat")
            .trim()
        // "play the song faded" -> "faded", but keep titles such as "Song 2".
        val songWord = Regex("^(?:song|track) (.+)$").find(query)
        if (songWord != null) {
            val rest = songWord.groupValues[1].trim()
            if (rest.isNotEmpty() && !rest.first().isDigit()) query = rest
        }
        return query.removeSuffix(" please").trim()
    }

    private fun normalize(input: String): String =
        foldDiacritics(input.lowercase())
            .replace('\u2019', '\'')
            .replace("'", "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            // "jatszd" is pronounced "jaccd", so recognizers also write it as
            // "jaszd", "jacd"...; map the spellings to the one the patterns use.
            .replace(huPlayImperative, "jatszd")
            .replace(huPlayImperativeShort, "jatssz")
            // "jatssz le" is a common misspelling (and mishearing) of "jatszd le"
            .replace(huPlayImperativeShortLe, "jatszd le")

    private val huPlayImperative = Regex("\\b(?:jaszd|jatsd|jaccd|jacd|jatszad|jatzd)\\b")
    private val huPlayImperativeShort = Regex("\\b(?:jassz|jacc|jatsz)\\b")
    private val huPlayImperativeShortLe = Regex("\\bjatssz le\\b")

    private fun stripWakeWord(text: String): String {
        var result = text
        while (true) {
            val length = wakeWordPrefixLength(result) ?: break
            result = result.substring(length).trim()
        }
        return result
    }

    private fun wakeWordPrefixLength(text: String): Int? {
        if (text.isEmpty()) return null

        val tokens = text.split(' ')
        if (tokens.size >= 2 &&
            tokens[0] in greetingWords &&
            similarity(tokens[1], "riplay") >= WAKE_WORD_MISHEAR_SIMILARITY
        ) {
            // "Hello RiPlay" is very often transcribed as "hello replay".
            // Treat the pair as the wake word so it is not executed as a
            // Replay command (which would restart the song).
            return tokens[0].length + 1 + tokens[1].length
        }

        val match = wakeWord.find(text)
        if (match != null && match.range.first == 0) return match.range.last + 1

        var consumed = 0
        for (count in 1..minOf(MAX_WAKE_WORDS, tokens.size)) {
            // "replay" is one edit away from "riplay"; it must stay a command.
            if (count == 1 && tokens[0] in exactCommandWords) return null
            // "hey play faded" is a command with a filler, not "Hey RiPlay".
            if (count >= 2 &&
                tokens[0] in greetingWords &&
                tokens[count - 1] in exactCommandWords
            ) {
                continue
            }
            consumed += tokens[count - 1].length + 1
            val prefix = tokens.take(count).joinToString(" ")
            if (wakeWordPhrases.any { phrase -> similarity(prefix, phrase) >= WAKE_WORD_SIMILARITY }) {
                return consumed.coerceAtMost(text.length)
            }
        }
        return null
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val distance = levenshtein(a, b)
        return 1.0 - distance.toDouble() / maxOf(a.length, b.length)
    }

    private fun stripPoliteness(text: String): String {
        var result = text
        while (politeness.containsMatchIn(result)) {
            result = result.replaceFirst(politeness, "").trim()
        }
        return result
    }
}

/** Address book for spoken names: tolerates articles, punctuation and misrecognitions. */
object VoiceNameMatcher {

    private const val MIN_SCORE = 0.62

    fun bestMatch(spoken: String, candidates: List<String>): String? {
        val index = bestMatchIndex(spoken, candidates) ?: return null
        return candidates[index]
    }

    fun bestMatchIndex(spoken: String, candidates: List<String>): Int? {
        if (candidates.isEmpty()) return null
        val target = normalizeName(spoken)
        if (target.isEmpty()) return null
        var bestIndex: Int? = null
        var bestScore = 0.0
        candidates.forEachIndexed { index, candidate ->
            val score = score(target, candidate)
            if (score > bestScore) {
                bestScore = score
                bestIndex = index
            }
        }
        return bestIndex?.takeIf { bestScore >= MIN_SCORE }
    }

    fun score(spoken: String, candidate: String): Double {
        val a = normalizeName(spoken)
        val b = normalizeName(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.replace(" ", "") == b.replace(" ", "")) return 0.97
        if (b.contains(a)) return 0.9
        if (a.contains(b)) return 0.85
        val distance = levenshtein(a, b)
        return 1.0 - distance.toDouble() / maxOf(a.length, b.length).toDouble()
    }

    private fun normalizeName(value: String): String =
        foldDiacritics(value.lowercase())
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}

/**
 * Removes accents instead of dropping the accented letters: "előző" becomes
 * "elozo" and "Beyoncé" becomes "beyonce" (previously "el z" and "beyonc").
 */
internal fun foldDiacritics(value: String): String =
    Normalizer.normalize(value, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

private fun levenshtein(a: String, b: String): Int {
    if (a == b) return 0
    val previous = IntArray(b.length + 1) { it }
    val current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        for (j in 1..b.length) {
            val substitution = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(
                current[j - 1] + 1,
                previous[j] + 1,
                previous[j - 1] + substitution
            )
        }
        for (j in 0..b.length) previous[j] = current[j]
    }
    return previous[b.length]
}
