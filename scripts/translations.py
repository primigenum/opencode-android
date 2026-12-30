#!/usr/bin/env python3
"""Lists the app's string files, or checks translations and Kotlin UI sources (docs/translating.md).

Usage:
  scripts/translations.py            lists every English string file and its size
  scripts/translations.py de         checks the `values-de` folders
  scripts/translations.py all        checks every language in LANGUAGES, then the Kotlin UI sources
  scripts/translations.py sources    checks the Kotlin UI sources only
  scripts/translations.py self-test  runs the Kotlin source check's embedded regression cases

The language check exits 1, and prints the commands that fix it, when a language is missing a
string, still has a string that's gone from English, has placeholders (%1$s, %d, %%) that differ
from the English, lacks a plural quantity the language needs, has broken escaping or isn't valid
XML. Text that looks untranslated (still English, or the wrong script) is only a warning.

The source check exits 1 when a Compose Text("...")/BasicText("...") or contentDescription = "..."
literal still has user-facing text instead of a string resource, or when a
locale-sensitive .toLowerCase(), .toUpperCase(), .capitalize() or .titlecase() call has no Locale
argument. Kotlin's uppercase()/lowercase()/replaceFirstChar are locale-invariant and not flagged.
It scans Kotlin tokens rather than raw text, so comments, KDoc, string literals and character
literals never count as calls and never hide the code around them; expressions inside `${...}`
templates are scanned as code. `self-test` runs its embedded regression cases (exit 1 if one
fails) and `all` runs it too. CI runs `scripts/translations.py all` in its assemble job, as does
scripts/check.sh. It needs only Python 3.
"""
import re
import sys
import xml.etree.ElementTree as ET
from collections import namedtuple
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# Every translated language: Android folder qualifier, the desktop app's code for it
# (packages/ui/src/i18n/<code>.ts in github.com/anomalyco/opencode), the language tag dates and
# numbers use (core_language_tag), its English name and the script its text is written in.
LANGUAGES = [
    ("am", "am", "am", "Amharic", "Ethiopic"),
    ("ar", "ar", "ar", "Arabic", "Arabic"),
    ("az", "az", "az", "Azerbaijani", "Latin"),
    ("b+pa+Arab", "pa", "pa-Arab", "Punjabi (Shahmukhi)", "Arabic"),
    ("bg", "bg", "bg", "Bulgarian", "Cyrillic"),
    ("bn", "bn", "bn", "Bengali", "Bengali"),
    ("bs", "bs", "bs", "Bosnian", "Latin"),
    ("ca", "ca", "ca", "Catalan", "Latin"),
    ("cs", "cs", "cs", "Czech", "Latin"),
    ("da", "da", "da", "Danish", "Latin"),
    ("de", "de", "de", "German", "Latin"),
    ("dv", "dv", "dv", "Dhivehi", "Thaana"),
    ("dz", "dz", "dz", "Dzongkha", "Tibetan"),
    ("el", "el", "el", "Greek", "Greek"),
    ("es", "es", "es", "Spanish", "Latin"),
    ("et", "et", "et", "Estonian", "Latin"),
    ("fa", "fa", "fa", "Persian", "Arabic"),
    ("fi", "fi", "fi", "Finnish", "Latin"),
    ("fo", "fo", "fo", "Faroese", "Latin"),
    ("fr", "fr", "fr", "French", "Latin"),
    ("hi", "hi", "hi", "Hindi", "Devanagari"),
    ("hr", "hr", "hr", "Croatian", "Latin"),
    ("hu", "hu", "hu", "Hungarian", "Latin"),
    ("hy", "hy", "hy", "Armenian", "Armenian"),
    # Android folders use the old code `in` for Indonesian.
    ("in", "id", "id", "Indonesian", "Latin"),
    ("is", "is", "is", "Icelandic", "Latin"),
    ("it", "it", "it", "Italian", "Latin"),
    # Android folders use the old code `iw` for Hebrew.
    ("iw", "he", "he", "Hebrew", "Hebrew"),
    ("ja", "ja", "ja", "Japanese", "Japanese"),
    ("ka", "ka", "ka", "Georgian", "Georgian"),
    ("km", "km", "km", "Khmer", "Khmer"),
    ("ko", "ko", "ko", "Korean", "Hangul"),
    ("lo", "lo", "lo", "Lao", "Lao"),
    ("lt", "lt", "lt", "Lithuanian", "Latin"),
    ("lv", "lv", "lv", "Latvian", "Latin"),
    ("mk", "mk", "mk", "Macedonian", "Cyrillic"),
    ("mn", "mn", "mn", "Mongolian", "Cyrillic"),
    ("ms", "ms", "ms", "Malay", "Latin"),
    ("my", "my", "my", "Burmese", "Myanmar"),
    ("nb", "no", "nb", "Norwegian Bokmål", "Latin"),
    ("ne", "ne", "ne", "Nepali", "Devanagari"),
    ("nl", "nl", "nl", "Dutch", "Latin"),
    ("pl", "pl", "pl", "Polish", "Latin"),
    ("pt-rBR", "br", "pt-BR", "Brazilian Portuguese", "Latin"),
    ("ro", "ro", "ro", "Romanian", "Latin"),
    ("ru", "ru", "ru", "Russian", "Cyrillic"),
    ("si", "si", "si", "Sinhala", "Sinhala"),
    ("sk", "sk", "sk", "Slovak", "Latin"),
    ("sl", "sl", "sl", "Slovenian", "Latin"),
    ("sq", "sq", "sq", "Albanian", "Latin"),
    ("sr", "sr", "sr", "Serbian (Cyrillic)", "Cyrillic"),
    ("sv", "sv", "sv", "Swedish", "Latin"),
    ("tg", "tg", "tg", "Tajik", "Cyrillic"),
    ("th", "th", "th", "Thai", "Thai"),
    ("tk", "tk", "tk", "Turkmen", "Latin"),
    ("tr", "tr", "tr", "Turkish", "Latin"),
    ("uk", "uk", "uk", "Ukrainian", "Cyrillic"),
    ("ur", "ur", "ur", "Urdu", "Arabic"),
    ("uz", "uz", "uz", "Uzbek (Latin)", "Latin"),
    ("vi", "vi", "vi", "Vietnamese", "Latin"),
    ("zh-rCN", "zh", "zh-Hans", "Simplified Chinese", "Han"),
    ("zh-rTW", "zht", "zh-Hant", "Traditional Chinese", "Han"),
]

# The plural quantities each language needs (CLDR cardinal rules); any other language has
# one and other.
PLURAL_QUANTITIES = {
    "dz": ["other"],
    "in": ["other"],
    "ja": ["other"],
    "km": ["other"],
    "ko": ["other"],
    "lo": ["other"],
    "ms": ["other"],
    "my": ["other"],
    "th": ["other"],
    "vi": ["other"],
    "zh-rCN": ["other"],
    "zh-rTW": ["other"],
    "ca": ["one", "many", "other"],
    "es": ["one", "many", "other"],
    "fr": ["one", "many", "other"],
    "it": ["one", "many", "other"],
    "pt-rBR": ["one", "many", "other"],
    "bs": ["one", "few", "other"],
    "hr": ["one", "few", "other"],
    "ro": ["one", "few", "other"],
    "sr": ["one", "few", "other"],
    "cs": ["one", "few", "many", "other"],
    "lt": ["one", "few", "many", "other"],
    "pl": ["one", "few", "many", "other"],
    "ru": ["one", "few", "many", "other"],
    "sk": ["one", "few", "many", "other"],
    "uk": ["one", "few", "many", "other"],
    "sl": ["one", "two", "few", "other"],
    "lv": ["zero", "one", "other"],
    "iw": ["one", "two", "other"],
    "ar": ["zero", "one", "two", "few", "many", "other"],
}

# Unicode ranges a language's text must use at least once when the English has words.
SCRIPT_RANGES = {
    "Arabic": [(0x0600, 0x06FF), (0x0750, 0x077F), (0x08A0, 0x08FF), (0xFB50, 0xFDFF), (0xFE70, 0xFEFF)],
    "Hebrew": [(0x0590, 0x05FF), (0xFB1D, 0xFB4F)],
    "Thaana": [(0x0780, 0x07BF)],
    "Ethiopic": [(0x1200, 0x139F)],
    "Bengali": [(0x0980, 0x09FF)],
    "Cyrillic": [(0x0400, 0x04FF)],
    "Tibetan": [(0x0F00, 0x0FFF)],
    "Greek": [(0x0370, 0x03FF)],
    "Devanagari": [(0x0900, 0x097F)],
    "Armenian": [(0x0530, 0x058F)],
    "Japanese": [(0x3040, 0x30FF), (0x4E00, 0x9FFF)],
    "Georgian": [(0x10A0, 0x10FF)],
    "Khmer": [(0x1780, 0x17FF)],
    "Hangul": [(0xAC00, 0xD7AF), (0x1100, 0x11FF)],
    "Lao": [(0x0E80, 0x0EFF)],
    "Myanmar": [(0x1000, 0x109F)],
    "Sinhala": [(0x0D80, 0x0DFF)],
    "Thai": [(0x0E00, 0x0E7F)],
    "Han": [(0x4E00, 0x9FFF)],
}

# Names and terms that stay as written in every language, so text made only of them may match
# the English.
KEEP_TERMS = [
    "OpenCode", "opencode pair --remote", "opencode", "Claude", "GPT", "Gemini", "macOS", "Linux",
    "Windows", "Android", "iOS", "Tailscale", "Wi-Fi", "GitHub", "Git", "MCP", "LSP", "SSH",
    "HTTP", "HTTPS", "URL", "QR", "API", "CLI", "TUI", "OAuth", "JSON", "Markdown", "Webview",
    "WebRTC", "KB", "MB", "GB", "TB", "ID", "Pull request", "Shell", "shell",
    # Sound pack names may be translated or kept.
    "Breath Ping", "Crystal Glass", "Warm Analog", "Aurora Pulse", "Velvet Bell",
]

# --- Kotlin UI source check ---
# Compose calls that show text to a person, plus accessibility labels. The call must be
# unqualified so payload helpers like ClientToolResult.Content.Text(...) and enum entries are not
# mistaken for UI text. Comments, KDoc, string literals and character literals are separated by
# kotlin_tokens(), so they neither trigger the check nor hide code after them.
SOURCE_UI_CALLS = {"Text", "BasicText"}
# Kotlin's uppercase()/lowercase()/replaceFirstChar are locale-invariant; only these Java-style
# calls with no Locale argument follow the device language.
SOURCE_CASE_METHODS = {"toLowerCase", "toUpperCase", "capitalize", "titlecase"}
SOURCE_INTERPOLATION_RE = re.compile(r"\$\{[^}]*\}|\$[A-Za-z_][A-Za-z0-9_]*")
SOURCE_ESCAPE_RE = re.compile(r"\\.", re.DOTALL)

# English literals allowed in Compose Text/BasicText or contentDescription, with the reason they
# stay English: brand names, map attribution, wire protocol values, unwired placeholder views and
# developer-only screens (docs/translating.md). Each entry is (path from the repo root, literal
# as written in the Kotlin source or None for the whole file, reason).
SOURCE_ALLOWLIST = [
    (
        "core/src/main/kotlin/ai/opencode/core/ui/DesignSystemGallery.kt",
        None,
        "design-system gallery, developer-only and English-only by docs/translating.md",
    ),
    (
        "app/src/main/kotlin/ai/opencode/app/AppView.kt",
        "OpenCode",
        "brand name wordmark",
    ),
    (
        "app/src/main/kotlin/ai/opencode/app/AppView.kt",
        "OpenCode ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
        "brand and app version line, same in every language",
    ),
    (
        "feature/composer/src/main/kotlin/ai/opencode/feature/composer/SharedLocation.kt",
        "© OpenStreetMap contributors",
        "OpenStreetMap tile attribution required by ODbL",
    ),
    (
        "feature/system/src/main/kotlin/ai/opencode/feature/system/share/ShareView.kt",
        "OpenCode",
        "brand name in the share header",
    ),
    (
        "feature/system/src/main/kotlin/ai/opencode/feature/system/SystemView.kt",
        "SystemFeature",
        "placeholder title of the unwired SystemView stub (nothing calls it)",
    ),
    (
        "feature/transcript/src/main/kotlin/ai/opencode/feature/transcript/links/LinkPreviewViews.kt",
        "𝕏",
        "X (Twitter) brand glyph for link previews",
    ),
    (
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceCallLogView.kt",
        "Open on the Web",
        "developerMode-only menu item",
    ),
    (
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceCallLogView.kt",
        "Share Link",
        "developerMode-only menu item",
    ),
    (
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceOpenSessionFeature.kt",
        r'{\"ok\":$opened,\"status\":\"$status\"}',
        "wire protocol JSON payload, not UI text",
    ),
    (
        "server/src/main/kotlin/ai/opencode/server/model/AgentFileReference.kt",
        "text",
        "wire enum value for the attachment kind",
    ),
]


def source_files():
    for path in sorted(ROOT.glob("**/src/main/**/*.kt")):
        parts = path.relative_to(ROOT).parts
        if "build" in parts or ".git" in parts or "devtools" in parts:
            continue
        yield path


def source_allowed(relative, literal):
    for path, allowed, _reason in SOURCE_ALLOWLIST:
        if relative == path and (allowed is None or allowed == literal):
            return True
    return False


def source_has_letters(literal, raw=False):
    """True when the literal still has a letter after removing interpolations and escapes."""
    text = SOURCE_INTERPOLATION_RE.sub("", literal)
    if not raw:
        text = SOURCE_ESCAPE_RE.sub("", text)
    return any(character.isalpha() for character in text)


def source_line(source, offset):
    return source.count("\n", 0, offset) + 1


KotlinToken = namedtuple("KotlinToken", "kind value offset")


def kotlin_tokens(source):
    """Splits Kotlin source into tokens, dropping whitespace and comments.

    Comments can be line (`//`), block (`/* */`) or KDoc (`/** */`); Kotlin block comments nest
    and are skipped by depth. Each string is one token whose value is the text between the
    quotes as written, so normal strings ("..."), raw strings (\"\"\"...\"\"\") with internal
    quotes or newlines, and `${...}` text stay inside their token. Expressions inside `${...}`
    are also tokenized, with their real offsets, right after the string token they belong to:
    locale-sensitive calls in templates are seen while the string text stays opaque for the UI
    literal check. Character literals (including `'"'`) are their own token. Checks run on these
    tokens instead of raw text, so nothing inside a comment or literal is read as code and a
    quote cannot shift the scan of the rest of the file.
    """
    tokens = []
    length = len(source)

    def skip_block_comment(start):
        depth = 0
        index = start
        while index < length:
            if source.startswith("/*", index):
                depth += 1
                index += 2
            elif source.startswith("*/", index):
                depth -= 1
                index += 2
                if depth == 0:
                    return index
            else:
                index += 1
        return length

    def template(index, spans):
        # "index" points at "$" inside a string. A simple `$name` is skipped; a `${...}`
        # expression is skipped to its matching brace (honoring nested braces, strings, chars
        # and comments) and its inner range is appended to spans so the caller can tokenize it.
        if index + 1 < length and source[index + 1] == "{":
            expression_start = index + 2
            depth = 1
            cursor = expression_start
            while cursor < length and depth > 0:
                character = source[cursor]
                if source.startswith("//", cursor):
                    newline = source.find("\n", cursor)
                    cursor = length if newline == -1 else newline + 1
                elif source.startswith("/*", cursor):
                    cursor = skip_block_comment(cursor)
                elif source.startswith('"""', cursor) or character == '"':
                    cursor, _content, _raw, _nested = scan_string(cursor)
                elif character == "'":
                    cursor = scan_char_literal(cursor)
                elif character == "{":
                    depth += 1
                    cursor += 1
                elif character == "}":
                    depth -= 1
                    if depth == 0:
                        spans.append((expression_start, cursor))
                        return cursor + 1
                    cursor += 1
                else:
                    cursor += 1
            return length
        if index + 1 < length and (source[index + 1].isalpha() or source[index + 1] == "_"):
            cursor = index + 2
            while cursor < length and (source[cursor].isalnum() or source[cursor] == "_"):
                cursor += 1
            return cursor
        return index + 1

    def scan_string(start):
        # "start" points at the opening delimiter; returns (end, content, raw, spans).
        spans = []
        if source.startswith('"""', start):
            content_start = start + 3
            cursor = content_start
            while cursor < length:
                if source[cursor] == "$":
                    cursor = template(cursor, spans)
                    continue
                if source[cursor] == '"':
                    run_end = cursor
                    while run_end < length and source[run_end] == '"':
                        run_end += 1
                    if run_end - cursor >= 3:
                        # In a run of four or more quotes the extra ones are literal content.
                        return run_end, source[content_start:run_end - 3], True, spans
                    cursor = run_end
                    continue
                cursor += 1
            return length, source[content_start:length], True, spans
        content_start = start + 1
        cursor = content_start
        while cursor < length:
            character = source[cursor]
            if character == "\\":
                cursor += 2
                continue
            if character == "$":
                cursor = template(cursor, spans)
                continue
            if character == '"':
                return cursor + 1, source[content_start:cursor], False, spans
            if character == "\n":
                return cursor, source[content_start:cursor], False, spans
            cursor += 1
        return length, source[content_start:length], False, spans

    def scan_char_literal(start):
        # "start" points at "'"; returns the index after the closing quote, or start + 1 when the
        # quote does not close on the same line.
        cursor = start + 1
        while cursor < length and source[cursor] != "'" and source[cursor] != "\n":
            cursor += 2 if source[cursor] == "\\" else 1
        if cursor < length and source[cursor] == "'":
            return cursor + 1
        return start + 1

    def lex_code(start, end, output):
        index = start
        while index < end:
            character = source[index]
            if character in " \t\r\n":
                index += 1
            elif source.startswith("//", index):
                newline = source.find("\n", index)
                index = end if newline == -1 or newline >= end else newline + 1
            elif source.startswith("/*", index):
                index = min(skip_block_comment(index), end)
            elif source.startswith('"""', index) or character == '"':
                token_start = index
                index, content, raw, spans = scan_string(index)
                output.append(KotlinToken("raw" if raw else "string", content, token_start))
                for span_start, span_end in spans:
                    lex_code(span_start, min(span_end, end), output)
            elif character == "'":
                token_start = index
                end_of_char = scan_char_literal(token_start)
                if end_of_char > token_start + 1:
                    output.append(
                        KotlinToken("char", source[token_start + 1:end_of_char - 1], token_start)
                    )
                    index = end_of_char
                else:
                    output.append(KotlinToken("punct", character, token_start))
                    index += 1
            elif character == "`":
                end_of_ident = source.find("`", index + 1)
                if end_of_ident == -1 or end_of_ident >= end:
                    output.append(KotlinToken("punct", character, index))
                    index += 1
                else:
                    output.append(KotlinToken("ident", source[index + 1:end_of_ident], index))
                    index = end_of_ident + 1
            elif character.isalpha() or character == "_":
                end_of_ident = index + 1
                while end_of_ident < end and (source[end_of_ident].isalnum() or source[end_of_ident] == "_"):
                    end_of_ident += 1
                output.append(KotlinToken("ident", source[index:end_of_ident], index))
                index = end_of_ident
            elif character.isdigit():
                end_of_number = index + 1
                while end_of_number < end and (source[end_of_number].isalnum() or source[end_of_number] == "_"):
                    end_of_number += 1
                output.append(KotlinToken("other", source[index:end_of_number], index))
                index = end_of_number
            elif character in "(){}[].,;:=+-*/%!<>&|?@~":
                if character == "=" and index + 1 < end and source[index + 1] == "=":
                    output.append(KotlinToken("punct", "==", index))
                    index += 2
                elif character == "!" and index + 1 < end and source[index + 1] == "=":
                    output.append(KotlinToken("punct", "!=", index))
                    index += 2
                else:
                    output.append(KotlinToken("punct", character, index))
                    index += 1
            else:
                output.append(KotlinToken("other", character, index))
                index += 1

    lex_code(0, length, tokens)
    return tokens


def source_report_literal(relative, source, token, violations):
    if not token.value or not source_has_letters(token.value, token.kind == "raw"):
        return
    if source_allowed(relative, token.value):
        return
    line = source_line(source, token.offset)
    violations.append(
        f'{relative}:{line}: UI literal "{token.value}" is not in strings.xml; '
        "move it to a string resource and read it with stringResource (docs/translating.md)"
    )


def check_source_literals(relative, source, violations):
    tokens = kotlin_tokens(source)
    count = len(tokens)
    for index, token in enumerate(tokens):
        if token.kind != "ident":
            continue
        if token.value in SOURCE_UI_CALLS:
            previous = tokens[index - 1] if index > 0 else None
            if previous is not None and previous.kind == "punct" and previous.value == ".":
                continue
            open_paren = tokens[index + 1] if index + 1 < count else None
            literal = tokens[index + 2] if index + 2 < count else None
            if (
                open_paren is not None
                and open_paren.kind == "punct"
                and open_paren.value == "("
                and literal is not None
                and literal.kind in ("string", "raw")
            ):
                source_report_literal(relative, source, literal, violations)
        elif token.value == "contentDescription":
            equals = tokens[index + 1] if index + 1 < count else None
            literal = tokens[index + 2] if index + 2 < count else None
            if (
                equals is not None
                and equals.kind == "punct"
                and equals.value == "="
                and literal is not None
                and literal.kind in ("string", "raw")
            ):
                source_report_literal(relative, source, literal, violations)


def source_is_extension_declaration(tokens, dot_index):
    """True when the dot belongs to `fun String.toUpperCase()` and not to a call."""
    index = dot_index - 1
    while index >= 0:
        token = tokens[index]
        if token.kind == "ident":
            if token.value == "fun":
                return True
        elif not (token.kind == "punct" and token.value in "<>?,.*"):
            return False
        index -= 1
    return False


def check_source_case_calls(relative, source, violations):
    tokens = kotlin_tokens(source)
    for index in range(1, len(tokens) - 2):
        dot = tokens[index - 1]
        name = tokens[index]
        open_paren = tokens[index + 1]
        close_paren = tokens[index + 2]
        if not (
            dot.kind == "punct"
            and dot.value == "."
            and name.kind == "ident"
            and name.value in SOURCE_CASE_METHODS
            and open_paren.kind == "punct"
            and open_paren.value == "("
            and close_paren.kind == "punct"
            and close_paren.value == ")"
        ):
            continue
        if source_is_extension_declaration(tokens, index - 1):
            continue
        line = source_line(source, dot.offset)
        violations.append(
            f"{relative}:{line}: .{name.value}() without a Locale; pass a Locale or use "
            "Kotlin's locale-invariant uppercase()/lowercase()/replaceFirstChar"
        )


# Embedded regression cases for the Kotlin source check (`python3 scripts/translations.py
# self-test`), also run by `all`. Each entry is (name, path, source, expected) and expected lists
# (line, kind) with kind "literal" or "case"; the allowlist cases use their real paths so the
# same allowlist logic runs.
SOURCE_SELF_TESTS = [
    (
        "comments, KDoc and nested block comments are ignored",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeA.kt",
        '''// Text("Sign in") and contentDescription = "Old description"
/** KDoc: Text("Hello") contentDescription = "KDoc label" */
/* outer /* nested Text("Nested") */ contentDescription = "Still comment" */
fun render() {}
''',
        [],
    ),
    (
        "raw string with internal quotes and Text inside is ignored",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeB.kt",
        '''val html = """
<div class="app">Text("Hola") and contentDescription = "HTML"</div>
"""
fun render() {}
''',
        [],
    ),
    (
        "character quote literal does not hide a real toUpperCase call",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeC.kt",
        '''val quote = '"'
val upper = name.toUpperCase()
''',
        [(2, "case")],
    ),
    (
        "raw string does not hide a real toUpperCase call after it",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeD.kt",
        '''val html = """<p class="x">"hi"</p>"""
val upper = name.toUpperCase()
''',
        [(2, "case")],
    ),
    (
        "Text with a comment before the literal is a violation at the literal line",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeE.kt",
        '''Text(
    // comment
    "Multilínea",
)
''',
        [(3, "literal")],
    ),
    (
        "raw string Text call with words is a violation",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeF.kt",
        '''Text("""Hola mundo""")
''',
        [(1, "literal")],
    ),
    (
        "qualified Text calls are ignored",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeG.kt",
        '''Content.Text("x")
AgentFileReference.Text("SystemFeature")
''',
        [],
    ),
    (
        "contentDescription assignment with real words is a violation",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeH.kt",
        '''Icon(contentDescription = "Real description")
''',
        [(1, "literal")],
    ),
    (
        "locale-sensitive case calls without argument are violations, with Locale or invariant \
forms are not",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeI.kt",
        '''val a = name.toUpperCase()
val b = name.toUpperCase(Locale.ROOT)
val c = name.uppercase()
val d = name.lowercase()
val e = name.replaceFirstChar { it.uppercase() }
val f = name.toLowerCase()
val g = name.capitalize()
val h = name.titlecase()
''',
        [(1, "case"), (6, "case"), (7, "case"), (8, "case")],
    ),
    (
        "extension function declarations are not flagged",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeJ.kt",
        '''fun String.toUpperCase(): String = this
fun String.toLowerCase(locale: Locale) = this
''',
        [],
    ),
    (
        "literals without letters, interpolations or escapes are ignored",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeK.kt",
        '''Text("")
Text("123")
Text("—")
Text("${count}")
Text("$$")
Text("\\n")
''',
        [],
    ),
    (
        "allowlisted brand literals are accepted",
        "app/src/main/kotlin/ai/opencode/app/AppView.kt",
        '''Text("OpenCode")
Text("OpenCode ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
''',
        [],
    ),
    (
        "allowlisted protocol payload is accepted",
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceOpenSessionFeature.kt",
        r'''Text("{\"ok\":$opened,\"status\":\"$status\"}")
''',
        [],
    ),
    (
        "allowlisted developer-only menu literals are accepted",
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceCallLogView.kt",
        '''Text("Share Link")
Text("Open on the Web")
''',
        [],
    ),
    (
        "non-allowlisted literals in allowlisted files are still violations",
        "feature/voice/src/main/kotlin/ai/opencode/feature/voice/VoiceCallLogView.kt",
        '''Text("New untranslated label")
''',
        [(1, "literal")],
    ),
    (
        "locale-sensitive case calls inside ${...} templates are violations",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeL.kt",
        '''val a = "Hola ${name.toUpperCase()}"
val b = """Hola ${x.toLowerCase()}"""
val c = "${"x".toUpperCase(Locale.ROOT)}"
val d = "${"${x.capitalize()}"}"
val e = "${map["k"].toUpperCase()}"
''',
        [(1, "case"), (2, "case"), (4, "case"), (5, "case")],
    ),
    (
        "braces inside template strings or chars do not split the template",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeM.kt",
        '''val p = "${'}'}"
val q = "${"}}"}"
val upper = name.toUpperCase()
''',
        [(3, "case")],
    ),
    (
        "a string inside a template with Text(...) text is not a UI call",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeN.kt",
        '''val s = "${name ?: "Text(\\"x\\")"}"
val t = "${listOf("contentDescription = \\"x\\"").size}"
''',
        [],
    ),
    (
        "multiline raw template reports the real line",
        "feature/session/src/main/kotlin/ai/opencode/feature/session/ProbeO.kt",
        '''val page = """Linea 1
Hola ${name.toUpperCase()}
"""
''',
        [(2, "case")],
    ),
]


def source_self_test():
    """Runs the embedded regression cases; returns 0 when they pass and 1 when one fails."""
    failed = 0
    for name, relative, source, expected in SOURCE_SELF_TESTS:
        violations = []
        check_source_literals(relative, source, violations)
        check_source_case_calls(relative, source, violations)
        actual = []
        for violation in violations:
            location = re.search(r":(\d+): ", violation)
            kind = "literal" if " UI literal " in violation else "case"
            actual.append((int(location.group(1)), kind))
        if sorted(actual) != sorted(expected):
            failed += 1
            print(f"self-test FAILED: {name}")
            print(f"  expected: {expected}")
            print("  actual:")
            for violation in violations:
                print(f"    {violation}")
    if failed:
        print(f"Source l10n self-test failed: {failed} case(s) (scripts/translations.py).")
        return 1
    print(f"Source l10n self-test OK: {len(SOURCE_SELF_TESTS)} cases.")
    return 0


def check_sources():
    violations = []
    files = 0
    for path in source_files():
        files += 1
        relative = path.relative_to(ROOT).as_posix()
        source = path.read_text(encoding="utf-8", errors="replace")
        check_source_literals(relative, source, violations)
        check_source_case_calls(relative, source, violations)
    if violations:
        for violation in violations:
            print(violation)
        print(f"\nSource l10n check failed: {len(violations)} violation(s) in {files} Kotlin files (docs/translating.md).")
        return 1
    print(f"Source l10n check OK: {files} Kotlin files, 0 untranslated UI literals, 0 locale-dependent case calls.")
    return 0


def english_files():
    files = []
    for path in sorted(ROOT.glob("**/src/main/res/values/strings*.xml")):
        if "build" in path.relative_to(ROOT).parts:
            continue
        files.append(path)
    return files


def translated_path(english_path, qualifier):
    return english_path.parent.parent / f"values-{qualifier}" / english_path.name


def plural_quantities(qualifier):
    return PLURAL_QUANTITIES.get(qualifier, ["one", "other"])


def placeholders(text):
    return sorted(re.findall(r"%%|%\d+\$[sdf]|%[sdf]", text))


def has_stray_percent(text):
    without = re.sub(r"%%|%\d+\$[sdf]|%[sdf]", "", text)
    return "%" in without


def read_resources(path):
    """Returns the file's comments, strings and plurals in order.

    Each item is a dict with "kind" ("comment", "string" or "plurals"), "blank_before" (a blank
    line comes before it) and, for strings and plurals, "name", "translatable" and the text as it
    reads in the XML file: "text" for a string, "items" (quantity -> text) for a plural.
    """
    parser = ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))
    root = ET.parse(path, parser).getroot()
    items = []
    previous_tail = root.text or ""
    for element in root:
        item = {"blank_before": previous_tail.count("\n") > 1}
        previous_tail = element.tail or ""
        if element.tag is ET.Comment:
            item["kind"] = "comment"
            item["text"] = element.text
        elif element.tag == "string":
            item["kind"] = "string"
            item["name"] = element.get("name")
            item["translatable"] = element.get("translatable") != "false"
            item["text"] = "".join(element.itertext())
        elif element.tag == "plurals":
            item["kind"] = "plurals"
            item["name"] = element.get("name")
            item["translatable"] = element.get("translatable") != "false"
            item["items"] = {}
            for child in element:
                item["items"][child.get("quantity")] = "".join(child.itertext())
        else:
            continue
        items.append(item)
    return items


def read_strings(path):
    """Returns name -> item for the file's translatable strings and plurals."""
    entries = {}
    for item in read_resources(path):
        if item["kind"] == "comment" or not item["translatable"]:
            continue
        entries[item["name"]] = item
    return entries


def texts(item):
    if item["kind"] == "string":
        return [item["text"]]
    return list(item["items"].values())


def strip_kept(text):
    """The text without placeholders, escapes and KEEP_TERMS."""
    text = re.sub(r"%%|%\d+\$[sdf]|%[sdf]|\\n", " ", text)
    for term in KEEP_TERMS:
        text = text.replace(term, " ")
    return text


def english_words(text):
    """The English words in a text, leaving out placeholders and KEEP_TERMS."""
    return [word for word in re.findall(r"[A-Za-z]{3,}", strip_kept(text)) if not word.isupper()]


def uses_script(text, script):
    for character in text:
        for start, end in SCRIPT_RANGES[script]:
            if start <= ord(character) <= end:
                return True
    return False


def problems(english, translated, qualifier, script):
    """Returns two lists of sentences: what's wrong with one translated string or plural, and
    what only looks wrong (warnings)."""
    errors = []
    warnings = []
    if english["kind"] != translated["kind"]:
        return [f"is a {translated['kind']} but the English is a {english['kind']}"], []
    if english["kind"] == "string":
        wanted = placeholders(english["text"])
    else:
        wanted = placeholders(english["items"]["other"])
        quantities = plural_quantities(qualifier)
        for quantity in quantities:
            if quantity not in translated["items"]:
                errors.append(f"lacks the plural quantity {quantity}")
        for quantity in translated["items"]:
            if quantity not in quantities:
                errors.append(f"has the plural quantity {quantity}, which the language doesn't use")
    english_text = " ".join(texts(english))
    words = english_words(english_text)
    for text in texts(translated):
        if placeholders(text) != wanted:
            errors.append(f"has placeholders {placeholders(text)} instead of {wanted}: {text}")
        if has_stray_percent(text):
            errors.append(f"has a % that isn't a placeholder (write %%): {text}")
        if re.search(r"(?<!\\)['\"]", text):
            errors.append(f"has an unescaped quote (write \\' or \\\"): {text}")
        if text.startswith("@") or text.startswith("?"):
            errors.append(f"starts with an unescaped @ or ? (write \\@ or \\?): {text}")
        if not words:
            continue
        has_letters = any(character.isalpha() for character in strip_kept(text))
        if script != "Latin" and has_letters and not uses_script(text, script):
            warnings.append(f"isn't written in {script} script: {text}")
        same_as_english = text.strip() in [t.strip() for t in texts(english)]
        if same_as_english and (script != "Latin" or len(english_words(text)) > 1):
            warnings.append(f"is still in English: {text}")
    return errors, warnings


def app_languages():
    """The qualifiers listed in appLanguages in app/build.gradle.kts."""
    gradle = (ROOT / "app/build.gradle.kts").read_text()
    match = re.search(r"val appLanguages = listOf\(([^)]*)\)", gradle)
    return re.findall(r'"([^"]+)"', match.group(1))


def list_files():
    total = 0
    for path in english_files():
        count = len(read_strings(path))
        total += count
        print(f"{count:5}  {path.relative_to(ROOT)}")
    print(f"{total:5}  strings to translate")


class Report:
    """What one language's check found."""

    def __init__(self, qualifier):
        self.qualifier = qualifier
        self.missing = 0
        self.removed = 0
        self.broken = []
        self.other = 0
        self.warnings = 0


def check_language(qualifier):
    script = "Latin"
    language_tag = None
    for language in LANGUAGES:
        if language[0] == qualifier:
            language_tag = language[2]
            script = language[4]
    report = Report(qualifier)
    if qualifier not in app_languages():
        print(f"app/build.gradle.kts: {qualifier} isn't in appLanguages")
        report.other += 1
    for english_path in english_files():
        english = read_strings(english_path)
        path = translated_path(english_path, qualifier)
        relative = path.relative_to(ROOT)
        if not path.exists():
            print(f"{relative}: file missing ({len(english)} strings)")
            report.missing += len(english)
            continue
        try:
            translated = read_strings(path)
        except ET.ParseError as error:
            print(f"{relative}: not valid XML: {error}")
            report.other += 1
            continue
        for name in english:
            if name not in translated:
                print(f"{relative}: missing {name}")
                report.missing += 1
                continue
            if name == "core_language_tag":
                if language_tag is not None and translated[name]["text"] != language_tag:
                    print(f"{relative}: core_language_tag should be {language_tag}")
                    report.other += 1
                continue
            errors, warnings = problems(english[name], translated[name], qualifier, script)
            for problem in errors:
                print(f"{relative}: {name} {problem}")
            if errors:
                report.broken.append(name)
            for problem in warnings:
                print(f"{relative}: warning: {name} {problem}")
                report.warnings += 1
        for name in translated:
            if name not in english:
                print(f"{relative}: {name} no longer exists in English")
                report.removed += 1
    return report


def print_fixes(reports):
    print()
    print("Translations need fixing (docs/translating.md):")
    if any(report.missing or report.removed for report in reports):
        print("- Missing strings, or strings gone from English: run")
        print("    python3 scripts/translate.py all")
        print("  It translates the missing strings with a model and drops the removed ones. Without")
        print("  Anomaly Console access, add --model <provider/model> to use your own, or leave the")
        print("  missing strings for a maintainer to translate.")
    broken = [report for report in reports if report.broken]
    if broken:
        print("- Broken placeholders, plurals or escaping: fix them by hand, or translate them again:")
        for report in broken:
            redo = " ".join(f"--redo {name}" for name in report.broken)
            print(f"    python3 scripts/translate.py {report.qualifier} {redo}")
    if any(report.other for report in reports):
        print("- Invalid XML, core_language_tag or appLanguages: fix the file named above by hand.")
    print("Then check again: python3 scripts/translations.py all")


def main():
    if len(sys.argv) == 1:
        list_files()
        return 0
    if sys.argv[1] == "self-test":
        return source_self_test()
    if sys.argv[1] == "sources":
        return check_sources()
    check_all_sources = sys.argv[1] == "all"
    if check_all_sources:
        qualifiers = [language[0] for language in LANGUAGES]
    else:
        qualifiers = sys.argv[1:]
    failed = []
    warnings = 0
    for qualifier in qualifiers:
        report = check_language(qualifier)
        warnings += report.warnings
        problem_count = report.missing + report.removed + len(report.broken) + report.other
        if problem_count:
            failed.append(report)
        if problem_count or len(qualifiers) == 1:
            print(f"{qualifier}: {report.missing} missing, {report.removed} removed from English, "
                  f"{len(report.broken) + report.other} to fix")
    if failed:
        print_fixes(failed)
        status = 1
    else:
        print(f"Translations OK: {len(qualifiers)} language{"" if len(qualifiers) == 1 else "s"}, {warnings} warnings.")
        status = 0
    if check_all_sources:
        if source_self_test() != 0:
            status = 1
        if check_sources() != 0:
            status = 1
    return status


if __name__ == "__main__":
    sys.exit(main())
