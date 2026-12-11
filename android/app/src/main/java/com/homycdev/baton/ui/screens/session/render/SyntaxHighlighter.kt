package com.homycdev.baton.ui.screens.session.render

/*
 * A tiny, fast, single-pass syntax highlighter for code blocks in agent output. It does not try
 * to be a parser: comments, strings, numbers, keywords, types, calls, tags and shell variables
 * are enough to make code readable on a phone. Pure Kotlin; colours are applied by CodeBlock.
 */

internal enum class TokenKind { Keyword, Literal, String, Number, Comment, Type, Function, Tag, Attribute, Variable, Added, Removed, Meta }

internal data class CodeToken(val start: Int, val end: Int, val kind: TokenKind)

internal object SyntaxHighlighter {

    /** Highlighting is skipped above this size (it stays readable, just monochrome). */
    const val MAX_LENGTH = 60_000

    private class Spec(
        val keywords: Set<String>,
        val literals: Set<String> = COMMON_LITERALS,
        val lineComments: List<String> = emptyList(),
        val blockComment: Pair<String, String>? = null,
        val quotes: String = "\"'",
        val multilineQuotes: String = "`",
        val tripleQuotes: Boolean = false,
        val caseInsensitive: Boolean = false,
        val types: Boolean = true,
        val calls: Boolean = true,
        val variables: Boolean = false,
        val hashCommentNeedsSpace: Boolean = false,
        val annotations: Boolean = false,
        /** Shell: a number is a whole word ("-n 3", "x=10"), never part of one ("bbc9e23f-4989-…", "1.2.3"). */
        val shellWords: Boolean = false,
    )

    fun highlight(code: String, language: String?): List<CodeToken> {
        if (code.isEmpty() || code.length > MAX_LENGTH) return emptyList()
        val lang = language?.lowercase()?.trim()?.removePrefix(".") ?: return emptyList()
        return when (lang) {
            "diff", "patch", "udiff" -> diffTokens(code)
            "json", "jsonc", "json5", "geojson" -> jsonTokens(code)
            "html", "xml", "svg", "xhtml", "vue", "plist", "android-xml", "jsx-html" -> markupTokens(code)
            else -> {
                val spec = specFor(lang) ?: return emptyList()
                scan(code, spec)
            }
        }
    }

    fun isSupported(language: String?): Boolean {
        val lang = language?.lowercase()?.trim()?.removePrefix(".") ?: return false
        return lang in setOf("diff", "patch", "udiff", "json", "jsonc", "json5", "geojson", "html", "xml", "svg", "xhtml", "vue", "plist") ||
            specFor(lang) != null
    }

    private fun specFor(lang: String): Spec? = when (lang) {
        "kotlin", "kt", "kts", "gradle", "groovy" -> KOTLIN
        "java", "scala", "dart" -> JAVA
        "js", "javascript", "jsx", "mjs", "cjs", "ts", "typescript", "tsx", "node" -> JS
        "swift" -> SWIFT
        "go", "golang" -> GO
        "rust", "rs" -> RUST
        "c", "h", "cpp", "c++", "cc", "cxx", "hpp", "objc", "objective-c", "m", "mm", "cs", "csharp", "c#" -> C_LIKE
        "python", "py", "python3", "pyi", "starlark", "bzl" -> PYTHON
        "ruby", "rb", "rake", "gemfile" -> RUBY
        "sh", "bash", "zsh", "shell", "console", "shellsession", "fish", "ksh", "terminal", "env", "dotenv" -> SHELL
        "ps1", "powershell", "pwsh" -> POWERSHELL
        "yaml", "yml" -> YAML
        "toml", "ini", "cfg", "conf", "properties", "editorconfig" -> TOML
        "sql", "psql", "mysql", "sqlite", "postgresql", "plsql" -> SQL
        "css", "scss", "sass", "less" -> CSS
        "dockerfile", "docker", "containerfile" -> DOCKER
        "makefile", "make", "mk", "cmake" -> MAKE
        "lua" -> LUA
        "php" -> PHP
        "graphql", "gql", "proto", "protobuf", "thrift" -> PROTO
        "hcl", "terraform", "tf", "nix" -> HCL
        else -> null
    }

    // ------------------------------------------------------------------------------ scanner

    private fun scan(code: String, spec: Spec): List<CodeToken> {
        val out = ArrayList<CodeToken>(code.length / 6)
        var i = 0
        val n = code.length
        while (i < n) {
            val c = code[i]

            // Block comment
            val block = spec.blockComment
            if (block != null && code.startsWith(block.first, i)) {
                val end = code.indexOf(block.second, i + block.first.length).let { if (it < 0) n else it + block.second.length }
                out += CodeToken(i, end, TokenKind.Comment)
                i = end
                continue
            }
            // Line comment
            var lineComment = false
            for (lc in spec.lineComments) {
                if (code.startsWith(lc, i)) {
                    if (lc == "#" && spec.hashCommentNeedsSpace && i > 0 && !code[i - 1].isWhitespace()) continue
                    lineComment = true
                    break
                }
            }
            if (lineComment) {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                out += CodeToken(i, end, TokenKind.Comment)
                i = end
                continue
            }
            // Strings
            if (spec.tripleQuotes && (code.startsWith("\"\"\"", i) || code.startsWith("'''", i))) {
                val q = code.substring(i, i + 3)
                val end = code.indexOf(q, i + 3).let { if (it < 0) n else it + 3 }
                out += CodeToken(i, end, TokenKind.String)
                i = end
                continue
            }
            if (c in spec.quotes || c in spec.multilineQuotes) {
                val multiline = c in spec.multilineQuotes
                var j = i + 1
                while (j < n) {
                    val d = code[j]
                    if (d == '\\') {
                        j += 2
                        continue
                    }
                    if (d == c) {
                        j++
                        break
                    }
                    if (d == '\n' && !multiline) break
                    j++
                }
                val end = j.coerceAtMost(n)
                // Rust/Swift-style lifetimes and char literals like 'a are fine as strings too.
                out += CodeToken(i, end, TokenKind.String)
                i = end
                continue
            }
            // Shell-style variables
            if (spec.variables && c == '$' && i + 1 < n) {
                val next = code[i + 1]
                if (next == '{') {
                    val end = code.indexOf('}', i + 2).let { if (it < 0) n else it + 1 }
                    out += CodeToken(i, end, TokenKind.Variable)
                    i = end
                    continue
                }
                if (next.isLetterOrDigit() || next == '_' || next in "@#?!*-$") {
                    var j = i + 2
                    if (next.isLetter() || next == '_') while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                    out += CodeToken(i, j, TokenKind.Variable)
                    i = j
                    continue
                }
            }
            // Annotations / decorators
            if (spec.annotations && c == '@' && i + 1 < n && code[i + 1].isLetter()) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_' || code[j] == '.')) j++
                out += CodeToken(i, j, TokenKind.Attribute)
                i = j
                continue
            }
            // Numbers
            if (c.isDigit() && (i == 0 || !isIdentPart(code[i - 1]))) {
                if (spec.shellWords && i > 0 && !isShellWordStart(code[i - 1])) {
                    i = endOfShellWord(code, i)
                    continue
                }
                var j = i + 1
                if (c == '0' && j < n && (code[j] == 'x' || code[j] == 'X' || code[j] == 'b' || code[j] == 'B' || code[j] == 'o')) {
                    j++
                    while (j < n && (code[j].isLetterOrDigit() || code[j] == '_')) j++
                } else {
                    while (j < n && (code[j].isDigit() || code[j] == '_')) j++
                    if (j + 1 < n && code[j] == '.' && code[j + 1].isDigit()) {
                        j++
                        while (j < n && (code[j].isDigit() || code[j] == '_')) j++
                    }
                    if (j < n && (code[j] == 'e' || code[j] == 'E')) {
                        var k = j + 1
                        if (k < n && (code[k] == '+' || code[k] == '-')) k++
                        if (k < n && code[k].isDigit()) {
                            j = k
                            while (j < n && code[j].isDigit()) j++
                        }
                    }
                    while (j < n && code[j].isLetter()) j++ // suffixes: 10L, 2f, 12px, 3u8
                }
                // Hash-like runs ("2610a840") and shell words that go on ("4989-9104", "1.2.3") aren't numbers.
                if ((j < n && code[j].isDigit()) || (spec.shellWords && j < n && !isShellDelimiter(code[j]))) {
                    i = if (spec.shellWords) endOfShellWord(code, i) else endOfIdent(code, j)
                    continue
                }
                out += CodeToken(i, j, TokenKind.Number)
                i = j
                continue
            }
            // Identifiers
            if (isIdentStart(c)) {
                var j = i + 1
                while (j < n && isIdentPart(code[j])) j++
                // Shell: a keyword is a whole word, not part of a path or flag ("~/.baton/x", "--resume").
                if (spec.shellWords && i > 0 && !isShellWordStart(code[i - 1])) {
                    i = j
                    continue
                }
                val word = code.substring(i, j)
                val lookup = if (spec.caseInsensitive) word.lowercase() else word
                val kind = when {
                    lookup in spec.keywords -> TokenKind.Keyword
                    lookup in spec.literals -> TokenKind.Literal
                    spec.calls && nextNonSpace(code, j) == '(' -> TokenKind.Function
                    spec.types && word[0].isUpperCase() && word.any { it.isLowerCase() } -> TokenKind.Type
                    else -> null
                }
                if (kind != null) out += CodeToken(i, j, kind)
                i = j
                continue
            }
            i++
        }
        return out
    }

    private fun isIdentStart(c: Char) = c.isLetter() || c == '_'
    private fun isIdentPart(c: Char) = c.isLetterOrDigit() || c == '_'

    private fun endOfIdent(code: String, from: Int): Int {
        var k = from
        while (k < code.length && isIdentPart(code[k])) k++
        return k
    }

    private fun isShellWordStart(previous: Char) = previous.isWhitespace() || previous in "=([{,;|&<>:"

    private fun isShellDelimiter(c: Char) = c.isWhitespace() || c in ";)]}|&<>,\"'`"

    private fun endOfShellWord(code: String, from: Int): Int {
        var k = from
        while (k < code.length && !isShellDelimiter(code[k])) k++
        return k
    }

    private fun nextNonSpace(code: String, from: Int): Char? {
        var j = from
        while (j < code.length && code[j] == ' ') j++
        return code.getOrNull(j)
    }

    private fun diffTokens(code: String): List<CodeToken> {
        val out = mutableListOf<CodeToken>()
        var start = 0
        while (start <= code.length) {
            val end = code.indexOf('\n', start).let { if (it < 0) code.length else it }
            if (end > start) {
                val kind = when {
                    code.startsWith("+++", start) || code.startsWith("---", start) -> TokenKind.Meta
                    code.startsWith("@@", start) -> TokenKind.Keyword
                    code[start] == '+' -> TokenKind.Added
                    code[start] == '-' -> TokenKind.Removed
                    code.startsWith("diff ", start) || code.startsWith("index ", start) -> TokenKind.Meta
                    else -> null
                }
                if (kind != null) out += CodeToken(start, end, kind)
            }
            start = end + 1
        }
        return out
    }

    private fun jsonTokens(code: String): List<CodeToken> {
        val out = mutableListOf<CodeToken>()
        var i = 0
        val n = code.length
        while (i < n) {
            val c = code[i]
            when {
                c == '"' -> {
                    var j = i + 1
                    while (j < n && code[j] != '"' && code[j] != '\n') {
                        if (code[j] == '\\') j++
                        j++
                    }
                    val end = (j + 1).coerceAtMost(n)
                    out += CodeToken(i, end, if (nextNonSpace(code, end) == ':') TokenKind.Attribute else TokenKind.String)
                    i = end
                }
                c == '/' && i + 1 < n && code[i + 1] == '/' -> {
                    val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                    out += CodeToken(i, end, TokenKind.Comment)
                    i = end
                }
                c == '-' || c.isDigit() -> {
                    var j = i + 1
                    while (j < n && (code[j].isDigit() || code[j] in ".eE+-")) j++
                    if (j > i + 1 || c.isDigit()) out += CodeToken(i, j, TokenKind.Number)
                    i = j
                }
                c.isLetter() -> {
                    var j = i + 1
                    while (j < n && code[j].isLetter()) j++
                    val w = code.substring(i, j)
                    if (w == "true" || w == "false" || w == "null") out += CodeToken(i, j, TokenKind.Literal)
                    i = j
                }
                else -> i++
            }
        }
        return out
    }

    private fun markupTokens(code: String): List<CodeToken> {
        val out = mutableListOf<CodeToken>()
        var i = 0
        val n = code.length
        while (i < n) {
            if (code.startsWith("<!--", i)) {
                val end = code.indexOf("-->", i + 4).let { if (it < 0) n else it + 3 }
                out += CodeToken(i, end, TokenKind.Comment)
                i = end
                continue
            }
            if (code[i] == '<' && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '/' || code[i + 1] == '?' || code[i + 1] == '!')) {
                var j = i + 1
                if (code[j] == '/' || code[j] == '?' || code[j] == '!') j++
                val nameStart = j
                while (j < n && (code[j].isLetterOrDigit() || code[j] in ":-_.")) j++
                out += CodeToken(nameStart, j, TokenKind.Tag)
                // attributes until '>'
                while (j < n && code[j] != '>') {
                    val d = code[j]
                    when {
                        d == '"' || d == '\'' -> {
                            val end = code.indexOf(d, j + 1).let { if (it < 0) n else it + 1 }
                            out += CodeToken(j, end, TokenKind.String)
                            j = end
                        }
                        d.isLetter() -> {
                            val s = j
                            while (j < n && (code[j].isLetterOrDigit() || code[j] in ":-_.")) j++
                            out += CodeToken(s, j, TokenKind.Attribute)
                        }
                        else -> j++
                    }
                }
                i = (j + 1).coerceAtMost(n)
                continue
            }
            i++
        }
        return out
    }

    // ------------------------------------------------------------------------------ languages

    private val COMMON_LITERALS = setOf("true", "false", "null", "nil", "None", "True", "False", "undefined", "NaN", "Infinity", "this", "self", "super")

    private val KOTLIN = Spec(
        keywords = setOf(
            "package", "import", "class", "interface", "object", "fun", "val", "var", "if", "else", "when", "for", "while", "do",
            "return", "break", "continue", "try", "catch", "finally", "throw", "is", "in", "as", "typealias", "constructor",
            "init", "companion", "data", "sealed", "enum", "annotation", "open", "abstract", "override", "private", "public",
            "protected", "internal", "lateinit", "inline", "suspend", "operator", "infix", "const", "vararg", "reified",
            "crossinline", "noinline", "out", "by", "where", "get", "set", "inner", "value", "expect", "actual", "def",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        quotes = "\"'",
        multilineQuotes = "",
        tripleQuotes = true,
        annotations = true,
    )

    private val JAVA = Spec(
        keywords = setOf(
            "package", "import", "class", "interface", "enum", "record", "extends", "implements", "new", "return", "if", "else",
            "for", "while", "do", "switch", "case", "default", "break", "continue", "try", "catch", "finally", "throw", "throws",
            "public", "private", "protected", "static", "final", "abstract", "synchronized", "volatile", "transient", "native",
            "void", "int", "long", "short", "byte", "char", "boolean", "float", "double", "var", "instanceof", "assert",
            "sealed", "permits", "yield", "def", "val", "object", "trait", "with", "match", "async", "await", "late", "required",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        tripleQuotes = true,
        annotations = true,
    )

    private val JS = Spec(
        keywords = setOf(
            "import", "export", "from", "default", "const", "let", "var", "function", "return", "if", "else", "for", "while", "do",
            "switch", "case", "break", "continue", "try", "catch", "finally", "throw", "new", "delete", "typeof", "instanceof",
            "in", "of", "class", "extends", "async", "await", "yield", "static", "get", "set", "interface", "type", "enum",
            "implements", "public", "private", "protected", "readonly", "abstract", "declare", "namespace", "module", "as",
            "keyof", "infer", "satisfies", "void", "never", "unknown", "any", "string", "number", "boolean", "bigint", "symbol",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        quotes = "\"'",
        multilineQuotes = "`",
        annotations = true,
    )

    private val SWIFT = Spec(
        keywords = setOf(
            "import", "class", "struct", "enum", "protocol", "extension", "func", "let", "var", "if", "else", "guard", "switch",
            "case", "default", "for", "while", "repeat", "return", "break", "continue", "throw", "throws", "rethrows", "try",
            "catch", "do", "in", "where", "as", "is", "init", "deinit", "public", "private", "fileprivate", "internal", "open",
            "static", "final", "override", "mutating", "lazy", "weak", "unowned", "inout", "some", "any", "async", "await",
            "actor", "typealias", "associatedtype", "defer", "subscript", "convenience", "required",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        tripleQuotes = true,
        annotations = true,
    )

    private val GO = Spec(
        keywords = setOf(
            "package", "import", "func", "var", "const", "type", "struct", "interface", "map", "chan", "if", "else", "for",
            "range", "switch", "case", "default", "select", "return", "break", "continue", "goto", "fallthrough", "defer", "go",
            "string", "int", "int64", "int32", "uint", "uint64", "byte", "rune", "bool", "float64", "float32", "error", "any",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        quotes = "\"'",
        multilineQuotes = "`",
    )

    private val RUST = Spec(
        keywords = setOf(
            "fn", "let", "mut", "const", "static", "struct", "enum", "trait", "impl", "for", "in", "while", "loop", "if", "else",
            "match", "return", "break", "continue", "use", "mod", "pub", "crate", "super", "as", "where", "type", "unsafe",
            "async", "await", "move", "ref", "dyn", "extern", "Self", "i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64",
            "usize", "isize", "f32", "f64", "bool", "str", "char",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        quotes = "\"",
        multilineQuotes = "",
    )

    private val C_LIKE = Spec(
        keywords = setOf(
            "include", "define", "ifdef", "ifndef", "endif", "pragma", "int", "long", "short", "char", "float", "double", "void",
            "unsigned", "signed", "const", "static", "extern", "struct", "union", "enum", "typedef", "sizeof", "if", "else",
            "for", "while", "do", "switch", "case", "default", "break", "continue", "return", "goto", "auto", "class",
            "public", "private", "protected", "virtual", "override", "template", "typename", "namespace", "using", "new",
            "delete", "try", "catch", "throw", "bool", "inline", "constexpr", "nullptr", "string", "var", "async", "await",
            "interface", "readonly", "sealed", "get", "set", "foreach", "in", "is", "as", "out", "ref", "base", "object",
        ),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
    )

    private val PYTHON = Spec(
        keywords = setOf(
            "def", "class", "return", "if", "elif", "else", "for", "while", "break", "continue", "pass", "import", "from", "as",
            "try", "except", "finally", "raise", "with", "yield", "lambda", "global", "nonlocal", "assert", "del", "in", "is",
            "not", "and", "or", "async", "await", "match", "case", "print",
        ),
        lineComments = listOf("#"),
        quotes = "\"'",
        multilineQuotes = "",
        tripleQuotes = true,
        annotations = true,
    )

    private val RUBY = Spec(
        keywords = setOf(
            "def", "end", "class", "module", "if", "elsif", "else", "unless", "case", "when", "while", "until", "for", "in", "do",
            "return", "yield", "begin", "rescue", "ensure", "raise", "require", "require_relative", "include", "extend", "attr_reader",
            "attr_accessor", "puts", "and", "or", "not", "then", "lambda", "proc",
        ),
        lineComments = listOf("#"),
        multilineQuotes = "",
    )

    private val SHELL = Spec(
        keywords = setOf(
            "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until", "case", "esac", "function", "return",
            "export", "local", "readonly", "source", "alias", "unset", "set", "shift", "exit", "echo", "cd", "sudo", "exec", "eval",
            "npm", "npx", "pnpm", "yarn", "git", "brew", "pip", "python", "python3", "node", "cargo", "go", "make", "docker",
            "kubectl", "gradle", "./gradlew", "claude", "codex", "baton", "curl", "rm", "mkdir", "cp", "mv", "ls", "cat", "grep",
        ),
        literals = setOf("true", "false"),
        lineComments = listOf("#"),
        quotes = "\"'",
        multilineQuotes = "",
        types = false,
        calls = false,
        variables = true,
        hashCommentNeedsSpace = true,
        shellWords = true,
    )

    private val POWERSHELL = Spec(
        keywords = setOf("function", "param", "if", "else", "elseif", "foreach", "for", "while", "return", "try", "catch", "finally", "switch", "begin", "process", "end"),
        lineComments = listOf("#"),
        blockComment = "<#" to "#>",
        multilineQuotes = "",
        caseInsensitive = true,
        variables = true,
        hashCommentNeedsSpace = true,
    )

    private val YAML = Spec(
        keywords = emptySet(),
        literals = setOf("true", "false", "null", "yes", "no", "on", "off", "~"),
        lineComments = listOf("#"),
        multilineQuotes = "",
        types = false,
        calls = false,
        hashCommentNeedsSpace = true,
    )

    private val TOML = Spec(
        keywords = emptySet(),
        literals = setOf("true", "false"),
        lineComments = listOf("#", ";"),
        multilineQuotes = "",
        tripleQuotes = true,
        types = false,
        calls = false,
        hashCommentNeedsSpace = true,
    )

    private val SQL = Spec(
        keywords = setOf(
            "select", "from", "where", "and", "or", "not", "insert", "into", "values", "update", "set", "delete", "create", "table",
            "alter", "drop", "index", "view", "join", "left", "right", "inner", "outer", "on", "as", "group", "by", "order", "having",
            "limit", "offset", "distinct", "union", "all", "primary", "key", "foreign", "references", "default", "unique", "is",
            "in", "like", "between", "case", "when", "then", "else", "end", "with", "returning", "begin", "commit", "rollback",
            "integer", "int", "text", "varchar", "boolean", "timestamp", "serial", "bigint", "exists", "if", "asc", "desc",
        ),
        literals = setOf("null", "true", "false"),
        lineComments = listOf("--"),
        blockComment = "/*" to "*/",
        quotes = "'\"",
        multilineQuotes = "",
        caseInsensitive = true,
        types = false,
    )

    private val CSS = Spec(
        keywords = setOf("important", "media", "import", "keyframes", "supports", "font-face", "from", "to", "and", "not", "only"),
        literals = setOf("none", "auto", "inherit", "initial", "unset"),
        lineComments = listOf("//"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        types = false,
    )

    private val DOCKER = Spec(
        keywords = setOf("FROM", "RUN", "CMD", "COPY", "ADD", "ENV", "ARG", "WORKDIR", "EXPOSE", "ENTRYPOINT", "USER", "VOLUME", "LABEL", "AS", "HEALTHCHECK", "SHELL", "ONBUILD", "STOPSIGNAL"),
        lineComments = listOf("#"),
        multilineQuotes = "",
        types = false,
        calls = false,
        variables = true,
        hashCommentNeedsSpace = true,
    )

    private val MAKE = Spec(
        keywords = setOf("ifeq", "ifneq", "ifdef", "ifndef", "else", "endif", "include", "define", "endef", "export", "override", "PHONY"),
        lineComments = listOf("#"),
        multilineQuotes = "",
        types = false,
        calls = false,
        variables = true,
        hashCommentNeedsSpace = true,
    )

    private val LUA = Spec(
        keywords = setOf("local", "function", "end", "if", "then", "elseif", "else", "for", "in", "do", "while", "repeat", "until", "return", "break", "and", "or", "not"),
        lineComments = listOf("--"),
        multilineQuotes = "",
    )

    private val PHP = Spec(
        keywords = setOf("function", "class", "public", "private", "protected", "static", "return", "if", "else", "elseif", "foreach", "as", "for", "while", "new", "echo", "namespace", "use", "extends", "implements", "try", "catch", "throw", "fn", "match"),
        lineComments = listOf("//", "#"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        variables = true,
    )

    private val PROTO = Spec(
        keywords = setOf("syntax", "package", "import", "message", "enum", "service", "rpc", "returns", "repeated", "optional", "required", "oneof", "map", "type", "query", "mutation", "subscription", "fragment", "on", "input", "schema", "interface", "union", "scalar", "extend", "struct", "string", "int32", "int64", "bool", "bytes", "double", "float"),
        lineComments = listOf("//", "#"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        hashCommentNeedsSpace = true,
    )

    private val HCL = Spec(
        keywords = setOf("resource", "data", "variable", "output", "module", "provider", "terraform", "locals", "let", "in", "with", "rec", "inherit", "import", "if", "then", "else", "for", "each"),
        lineComments = listOf("#", "//"),
        blockComment = "/*" to "*/",
        multilineQuotes = "",
        hashCommentNeedsSpace = true,
        variables = true,
    )
}

// ---------------------------------------------------------------------------------- ANSI

/** An SGR colour: either a 0–255 palette index or a 24-bit RGB value. */
internal sealed interface AnsiColor {
    data class Indexed(val index: Int) : AnsiColor
    data class Rgb(val r: Int, val g: Int, val b: Int) : AnsiColor
}

internal data class AnsiStyle(
    val foreground: AnsiColor? = null,
    val background: AnsiColor? = null,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
) {
    val isPlain: Boolean get() = this == PLAIN

    companion object {
        val PLAIN = AnsiStyle()
    }
}

internal data class AnsiRun(val start: Int, val end: Int, val style: AnsiStyle)

internal data class AnsiText(val text: String, val runs: List<AnsiRun>)

/**
 * Terminal output → plain text + style runs. Understands SGR colours (16, 256, truecolor), bold,
 * dim, italic, underline; drops every other escape (cursor moves, OSC hyperlinks, titles) and
 * collapses carriage-return progress bars to their final state.
 */
internal object Ansi {

    private const val ESC = '\u001B'

    fun containsEscapes(s: String): Boolean = s.indexOf(ESC) >= 0 || s.indexOf('\r') >= 0

    fun parse(input: String): AnsiText {
        val src = collapseCarriageReturns(input)
        val sb = StringBuilder(src.length)
        val runs = mutableListOf<AnsiRun>()
        var style = AnsiStyle.PLAIN
        var runStart = 0

        fun closeRun() {
            if (sb.length > runStart && !style.isPlain) runs += AnsiRun(runStart, sb.length, style)
            runStart = sb.length
        }

        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            if (c != ESC) {
                if (c == '\u0007' || (c < ' ' && c != '\n' && c != '\t')) {
                    i++
                    continue
                }
                sb.append(c)
                i++
                continue
            }
            if (i + 1 >= n) break
            when (src[i + 1]) {
                '[' -> {
                    var j = i + 2
                    while (j < n && src[j] !in '@'..'~') j++
                    if (j >= n) {
                        i = n
                        continue
                    }
                    if (src[j] == 'm') {
                        val params = src.substring(i + 2, j)
                        val next = applySgr(style, params)
                        if (next != style) {
                            closeRun()
                            style = next
                        }
                    }
                    i = j + 1
                }
                ']' -> {
                    // OSC: terminated by BEL or ESC \
                    var j = i + 2
                    while (j < n && src[j] != '\u0007' && !(src[j] == ESC && j + 1 < n && src[j + 1] == '\\')) j++
                    i = if (j < n && src[j] == '\u0007') j + 1 else (j + 2).coerceAtMost(n)
                }
                else -> i += 2
            }
        }
        closeRun()
        return AnsiText(sb.toString(), runs)
    }

    /** "downloading 10%\rdownloading 50%\rdone" → "done" (per line). */
    private fun collapseCarriageReturns(s: String): String {
        if (s.indexOf('\r') < 0) return s
        return s.replace("\r\n", "\n").split('\n').joinToString("\n") { line ->
            val idx = line.lastIndexOf('\r')
            if (idx < 0) line else {
                val tail = line.substring(idx + 1)
                tail.ifEmpty { line.substring(0, idx).substringAfterLast('\r') }
            }
        }
    }

    private fun applySgr(current: AnsiStyle, params: String): AnsiStyle {
        if (params.isEmpty()) return AnsiStyle.PLAIN
        val codes = params.split(';', ':').map { it.toIntOrNull() ?: 0 }
        var s = current
        var k = 0
        while (k < codes.size) {
            when (val code = codes[k]) {
                0 -> s = AnsiStyle.PLAIN
                1 -> s = s.copy(bold = true)
                2 -> s = s.copy(dim = true)
                3 -> s = s.copy(italic = true)
                4 -> s = s.copy(underline = true)
                22 -> s = s.copy(bold = false, dim = false)
                23 -> s = s.copy(italic = false)
                24 -> s = s.copy(underline = false)
                in 30..37 -> s = s.copy(foreground = AnsiColor.Indexed(code - 30))
                39 -> s = s.copy(foreground = null)
                in 40..47 -> s = s.copy(background = AnsiColor.Indexed(code - 40))
                49 -> s = s.copy(background = null)
                in 90..97 -> s = s.copy(foreground = AnsiColor.Indexed(code - 90 + 8))
                in 100..107 -> s = s.copy(background = AnsiColor.Indexed(code - 100 + 8))
                38, 48 -> {
                    val mode = codes.getOrNull(k + 1)
                    var color: AnsiColor? = null
                    if (mode == 5) {
                        codes.getOrNull(k + 2)?.let { color = AnsiColor.Indexed(it.coerceIn(0, 255)) }
                        k += 2
                    } else if (mode == 2) {
                        val r = codes.getOrNull(k + 2)
                        val g = codes.getOrNull(k + 3)
                        val b = codes.getOrNull(k + 4)
                        if (r != null && g != null && b != null) {
                            color = AnsiColor.Rgb(r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255))
                        }
                        k += 4
                    }
                    s = if (code == 38) s.copy(foreground = color) else s.copy(background = color)
                }
            }
            k++
        }
        return s
    }
}
