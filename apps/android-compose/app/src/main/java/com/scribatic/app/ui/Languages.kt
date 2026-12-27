package com.scribatic.app.ui

import java.util.Locale

/** "Detect automatically": the engine works out the language of each recording. */
const val AUTO_LANGUAGE = "auto"

/**
 * Languages offered when pinning one, as whisper's ISO 639-1 codes. Detection
 * covers about 99; these are the ones the base model transcribes well enough
 * to offer by name.
 */
val spokenLanguages = listOf(
    "en", "es", "fr", "de", "it", "pt", "nl", "sv", "da", "no", "fi", "pl", "cs", "uk", "ru",
    "tr", "el", "ar", "he", "hi", "ta", "si", "zh", "ja", "ko", "vi", "id", "ms", "th", "tl",
)

/** "Spanish" for "es", in the phone's own language. */
fun languageName(code: String): String =
    if (code == AUTO_LANGUAGE) "Detect automatically"
    else Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
        .replaceFirstChar { it.titlecase(Locale.getDefault()) }
        .ifEmpty { code }

/**
 * How far a language can be trusted, as the lists say it: nothing for English
 * (supported, and what the app is tested on), "beta" for a language with a
 * model of its own on the device ([beta]: measured, still being tested on real
 * recordings), "experimental" for the rest, which the general model
 * transcribes untested.
 */
fun languageLevel(code: String, beta: Set<String>): String? = when {
    code == AUTO_LANGUAGE || code == "en" -> null
    code in beta -> "beta"
    else -> "experimental"
}

/** The line under the language setting. */
fun languageSummary(code: String, beta: Set<String>): String = when {
    code == AUTO_LANGUAGE ->
        "Each recording's language is worked out from its first words. English is supported; other languages are experimental." +
            if (beta.isEmpty()) "" else " ${beta.map(::languageName).sorted().joinToString(", ")} (beta) is used when chosen by name."
    code == "en" -> "Every recording is transcribed as English."
    code in beta -> "Every recording is transcribed as ${languageName(code)}, with a model made for it. Beta: still being tested."
    else -> "Every recording is transcribed as ${languageName(code)}. Experimental: results may be poor."
}
