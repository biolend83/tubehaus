package app.tubehaus.engine

/** the app's languages (as InnerTube.hl) whose "3 days ago" [SearchRefine.ago] reads in every unit */
private val READ = setOf("es", "ja", "de", "zh-CN", "zh-TW", "pt", "fr", "ru", "id", "tr", "uk")

/** "6:00 PM", "15:00", "15h00"; not the colon of Korean's "스트리밍 시간: 3일 전" (streamed 3 days ago) */
private val CLOCK = Regex("""\d[:h]\d\d""")

/**
 * How long ago a card in [lang] says it was uploaded, in seconds; null when that can't be read, rather than a
 * wrong age. English and Korean have their own reader, which also knows the short spellings ("3 wk ago"). Those
 * would misread other languages ("3 minggu", three weeks in Indonesian, as minutes).
 */
internal fun feedAge(text: String, lang: String): Long? = when {
    // a planned premiere's date and time, no age
    CLOCK.containsMatchIn(text) -> null
    lang == "en" || lang == "ko" -> YouTube.ago(text)
    lang in READ -> SearchRefine.ago(text.replace('\u00a0', ' ').replace('\u202f', ' '))
    else -> null
}
