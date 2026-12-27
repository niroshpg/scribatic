#pragma once

#include <cstddef>
#include <string>

namespace scribatic::core {

/// `text` without the bytes that are not well-formed UTF-8.
///
/// A speech model writes text a token at a time, and a token can be part of a
/// character: a Sinhala letter is three bytes, and a segment that ended two
/// bytes into one reached the database that way (2026-12-27). Swift shows
/// such text with a replacement mark; Java's NewStringUTF aborts the process.
/// Dropping the stray bytes loses at most the one character that was never
/// whole.
inline std::string wellFormedUtf8(const std::string& text) {
    std::string out;
    out.reserve(text.size());
    const std::size_t size = text.size();
    for (std::size_t i = 0; i < size;) {
        const auto lead = static_cast<unsigned char>(text[i]);
        std::size_t length = 0;
        if (lead < 0x80) { length = 1; }
        else if (lead >= 0xC2 && lead <= 0xDF) { length = 2; }
        else if (lead >= 0xE0 && lead <= 0xEF) { length = 3; }
        else if (lead >= 0xF0 && lead <= 0xF4) { length = 4; }
        bool whole = length != 0 && i + length <= size;
        for (std::size_t k = 1; whole && k < length; ++k) {
            whole = (static_cast<unsigned char>(text[i + k]) & 0xC0) == 0x80;
        }
        if (whole && length == 3) {
            const auto next = static_cast<unsigned char>(text[i + 1]);
            whole = !(lead == 0xE0 && next < 0xA0) && !(lead == 0xED && next > 0x9F);   // overlong, surrogates
        }
        if (whole && length == 4) {
            const auto next = static_cast<unsigned char>(text[i + 1]);
            whole = !(lead == 0xF0 && next < 0x90) && !(lead == 0xF4 && next > 0x8F);   // overlong, past U+10FFFF
        }
        if (whole) { out.append(text, i, length); i += length; }
        else { ++i; }
    }
    return out;
}

} // namespace scribatic::core
