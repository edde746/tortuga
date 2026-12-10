#if os(macOS)
import AppKit

/// The platform's font, for measuring text (`widestWord`).
typealias PlatformFont = NSFont
#else
import UIKit

/// The platform's font, for measuring text (`widestWord`).
typealias PlatformFont = UIFont
#endif

/// The width of `text`'s widest piece that a line can't break inside (a word with its punctuation; in Japanese, a
/// character or a few), in `font`, rounded up to a whole point.
func widestWord(_ text: String, font: PlatformFont) -> CGFloat {
    let string = text as NSString
    let tokenizer = CFStringTokenizerCreate(nil, text as CFString, CFRange(location: 0, length: string.length), kCFStringTokenizerUnitLineBreak, nil)
    var widest: CGFloat = 0
    while CFStringTokenizerAdvanceToNextToken(tokenizer) != [] {
        let range = CFStringTokenizerGetCurrentTokenRange(tokenizer)
        let word = string.substring(with: NSRange(location: range.location, length: range.length)).trimmingCharacters(in: .whitespacesAndNewlines)
        widest = max(widest, (word as NSString).size(withAttributes: [.font: font]).width)
    }
    return widest.rounded(.up)
}
