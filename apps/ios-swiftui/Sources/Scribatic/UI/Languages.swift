import Foundation

/// "Detect automatically": the engine works out the language of each recording.
let autoLanguage = "auto"

/// Languages offered when pinning one, as whisper's ISO 639-1 codes. Detection
/// covers about 99; these are the ones the base model transcribes well enough
/// to offer by name.
let spokenLanguages = [
    "en", "es", "fr", "de", "it", "pt", "nl", "sv", "da", "no", "fi", "pl", "cs", "uk", "ru",
    "tr", "el", "ar", "he", "hi", "ta", "si", "zh", "ja", "ko", "vi", "id", "ms", "th", "tl",
]

/// "Spanish" for "es", in the device's own language.
func languageName(_ code: String) -> String {
    if code == autoLanguage { return "Detect automatically" }
    return Locale.current.localizedString(forLanguageCode: code)?.capitalized(with: .current) ?? code
}

/// How far a language can be trusted, as the lists say it: nothing for English
/// (supported, and what the app is tested on), "beta" for a language with a
/// model of its own on the device (`beta`: measured, still being tested on
/// real recordings), "experimental" for the rest, which the general model
/// transcribes untested.
func languageLevel(_ code: String, beta: Set<String>) -> String? {
    if code == "auto" || code == "en" { return nil }
    return beta.contains(code) ? "beta" : "experimental"
}

/// A language as a list row names it: "Sinhala · beta".
func languageLabel(_ code: String, beta: Set<String>) -> String {
    guard let level = languageLevel(code, beta: beta) else { return languageName(code) }
    return "\(languageName(code)) · \(level)"
}

/// The line under the language setting.
func languageSummary(_ code: String, beta: Set<String>) -> String {
    if code == "auto" {
        let own = beta.map(languageName).sorted().joined(separator: ", ")
        return "Each recording's language is worked out from its first words. English is supported; other languages are experimental."
            + (own.isEmpty ? "" : " \(own) (beta) is used when chosen by name.")
    }
    if code == "en" { return "Every recording is transcribed as English." }
    if beta.contains(code) { return "Every recording is transcribed as \(languageName(code)), with a model made for it. Beta: still being tested." }
    return "Every recording is transcribed as \(languageName(code)). Experimental: results may be poor."
}
