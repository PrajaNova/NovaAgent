// A Dart port of apps/android/.../voice/Markdown.kt: a linear-time Markdown
// parser (a line-based block pass, then an inline span pass). Keep the two in
// step so every platform renders replies the same.

/// Block-level nodes.
sealed class MdBlock {
  const MdBlock();
}

class MdParagraph extends MdBlock {
  const MdParagraph(this.spans);
  final List<MdSpan> spans;
}

class MdHeading extends MdBlock {
  const MdHeading(this.level, this.spans);
  final int level;
  final List<MdSpan> spans;
}

class MdBullet extends MdBlock {
  const MdBullet(this.items);
  final List<List<MdSpan>> items;
}

class MdNumbered extends MdBlock {
  const MdNumbered(this.start, this.items);
  final int start;
  final List<List<MdSpan>> items;
}

class MdCode extends MdBlock {
  const MdCode(this.lang, this.text);
  final String? lang;
  final String text;
}

class MdQuote extends MdBlock {
  const MdQuote(this.spans);
  final List<MdSpan> spans;
}

class MdTable extends MdBlock {
  const MdTable(this.header, this.rows);
  final List<List<MdSpan>> header;
  final List<List<List<MdSpan>>> rows;
}

class MdRule extends MdBlock {
  const MdRule();
}

/// Inline nodes.
sealed class MdSpan {
  const MdSpan();
}

class MdText extends MdSpan {
  const MdText(this.s);
  final String s;
}

class MdBold extends MdSpan {
  const MdBold(this.children);
  final List<MdSpan> children;
}

class MdItalic extends MdSpan {
  const MdItalic(this.children);
  final List<MdSpan> children;
}

class MdInlineCode extends MdSpan {
  const MdInlineCode(this.s);
  final String s;
}

class MdLink extends MdSpan {
  const MdLink(this.text, this.url);
  final String text;
  final String url;
}

/// The plain text of [spans].
String mdPlainText(List<MdSpan> spans) {
  final sb = StringBuffer();
  void walk(List<MdSpan> list) {
    for (final s in list) {
      switch (s) {
        case MdText(:final s):
          sb.write(s);
        case MdBold(:final children):
          walk(children);
        case MdItalic(:final children):
          walk(children);
        case MdInlineCode(:final s):
          sb.write(s);
        case MdLink(:final text):
          sb.write(text);
      }
    }
  }

  walk(spans);
  return sb.toString();
}

bool _isBlank(String s) => s.trim().isEmpty;
bool _isDigit(String c) => c.codeUnitAt(0) >= 0x30 && c.codeUnitAt(0) <= 0x39;
final _letterOrDigit = RegExp(r'[\p{L}\p{N}]', unicode: true);
bool _isLetterOrDigit(String c) => _letterOrDigit.hasMatch(c);
bool _isWs(String c) => c.trim().isEmpty;

abstract final class Markdown {
  static final _ws = RegExp(r'\s+');

  /// Plain speakable lines (one per block, list item or table row).
  static String speakable(String text) {
    if (_isBlank(text)) return '';
    final out = <String>[];
    void addLine(String raw) {
      final clean = raw.replaceAll(_ws, ' ').trim();
      if (clean.isEmpty) return;
      var before = clean;
      while (before.isNotEmpty && '"\')]”’'.contains(before[before.length - 1])) {
        before = before.substring(0, before.length - 1);
      }
      final hasEnd = before.isNotEmpty && '.!?।॥…。'.contains(before[before.length - 1]);
      out.add(hasEnd ? clean : '$clean.');
    }

    for (final block in parse(text)) {
      switch (block) {
        case MdParagraph(:final spans):
          addLine(mdPlainText(spans));
        case MdHeading(:final spans):
          addLine(mdPlainText(spans));
        case MdQuote(:final spans):
          addLine(mdPlainText(spans));
        case MdBullet(:final items):
          for (final i in items) {
            addLine(mdPlainText(i));
          }
        case MdNumbered(:final items):
          for (final i in items) {
            addLine(mdPlainText(i));
          }
        case MdTable(:final header, :final rows):
          final headers = header.map((h) => mdPlainText(h).replaceAll(_ws, ' ').trim()).toList();
          for (final row in rows) {
            final parts = <String>[];
            for (var col = 0; col < row.length; col++) {
              final cell = mdPlainText(row[col]).replaceAll(_ws, ' ').trim();
              if (cell.isEmpty) continue;
              if (col == 0) {
                parts.add(cell);
              } else {
                final h = col < headers.length ? headers[col] : '';
                parts.add(h.isNotEmpty ? '$h: $cell' : cell);
              }
            }
            if (parts.isNotEmpty) addLine(parts.join(', '));
          }
        case MdCode():
        case MdRule():
          break;
      }
    }
    return out.join('\n');
  }

  static List<MdBlock> parse(String text) {
    if (text.isEmpty) return const [];
    final lines = text.split('\n').map((l) => l.endsWith('\r') ? l.substring(0, l.length - 1) : l).toList();
    final blocks = <MdBlock>[];
    var i = 0;
    while (i < lines.length) {
      final line = lines[i];
      if (_isBlank(line)) {
        i++;
        continue;
      }
      final fence = _fenceOpen(line);
      if (fence != null) {
        final (fenceLen, lang) = fence;
        final code = <String>[];
        i++;
        while (i < lines.length && !_isFenceClose(lines[i], fenceLen)) {
          code.add(lines[i]);
          i++;
        }
        if (i < lines.length) i++;
        blocks.add(MdCode(lang, code.join('\n')));
        continue;
      }
      if (_isRule(line)) {
        blocks.add(const MdRule());
        i++;
        continue;
      }
      final heading = _heading(line);
      if (heading != null) {
        blocks.add(MdHeading(heading.$1, _inline(heading.$2)));
        i++;
        continue;
      }
      if (_quoteLine(line) != null) {
        final q = <String>[];
        while (i < lines.length) {
          final l = _quoteLine(lines[i]);
          if (l == null) break;
          q.add(l);
          i++;
        }
        blocks.add(MdQuote(_inline(q.join('\n'))));
        continue;
      }
      if (_bulletLine(line) != null) {
        final (items, next) = _collect<String>(lines, i, _bulletLine);
        blocks.add(MdBullet(items.map(_inline).toList()));
        i = next;
        continue;
      }
      final firstNum = _numberedLine(line);
      if (firstNum != null) {
        final (items, next) = _collect<(int, String)>(lines, i, _numberedLine);
        blocks.add(MdNumbered(firstNum.$1, items.map((it) => _inline(it.$2)).toList()));
        i = next;
        continue;
      }
      final table = _table(lines, i);
      if (table != null) {
        blocks.add(table.$1);
        i = table.$2;
        continue;
      }
      final para = <String>[];
      while (i < lines.length && !_isBlank(lines[i]) && !_startsSpecial(lines, i)) {
        para.add(lines[i]);
        i++;
      }
      blocks.add(MdParagraph(_inline(para.join('\n'))));
    }
    return blocks;
  }

  static (List<T>, int) _collect<T>(List<String> lines, int start, T? Function(String) parseLine) {
    final items = <T>[];
    var i = start;
    while (i < lines.length) {
      if (_isBlank(lines[i])) {
        var next = i + 1;
        while (next < lines.length && _isBlank(lines[next])) {
          next++;
        }
        if (next >= lines.length || _isRule(lines[next]) || parseLine(lines[next]) == null) {
          i = next;
          break;
        }
        i = next;
        continue;
      }
      if (_isRule(lines[i])) break;
      final item = parseLine(lines[i]);
      if (item == null) break;
      items.add(item);
      i++;
    }
    return (items, i);
  }

  static bool _startsSpecial(List<String> lines, int index) =>
      _startsSpecialLine(lines[index]) || _tableHeader(lines, index) != null;

  static bool _startsSpecialLine(String line) =>
      _fenceOpen(line) != null ||
      _isRule(line) ||
      _heading(line) != null ||
      _quoteLine(line) != null ||
      _bulletLine(line) != null ||
      _numberedLine(line) != null;

  static (MdTable, int)? _table(List<String> lines, int start) {
    final headerCells = _tableHeader(lines, start);
    if (headerCells == null) return null;
    final cols = headerCells.length;
    final header = headerCells.map(_inline).toList();
    final rows = <List<List<MdSpan>>>[];
    var i = start + 2;
    while (i < lines.length && !_isBlank(lines[i])) {
      final cells = _splitCells(lines[i]);
      if (cells == null) break;
      rows.add(List.generate(cols, (c) => c < cells.length ? _inline(cells[c]) : const <MdSpan>[]));
      i++;
    }
    return (MdTable(header, rows), i);
  }

  static List<String>? _tableHeader(List<String> lines, int index) {
    if (index + 1 >= lines.length) return null;
    final header = _splitCells(lines[index]);
    if (header == null) return null;
    final delim = _splitCells(lines[index + 1]);
    if (delim == null) return null;
    if (delim.length != header.length || !delim.every(_isDelimiterCell)) return null;
    return header;
  }

  static bool _isDelimiterCell(String cell) {
    if (cell.isEmpty) return false;
    var start = 0, end = cell.length;
    if (cell[start] == ':') start++;
    if (end > start && cell[end - 1] == ':') end--;
    if (start >= end) return false;
    for (var k = start; k < end; k++) {
      if (cell[k] != '-') return false;
    }
    return true;
  }

  static List<String>? _splitCells(String line) {
    final t = line.trim();
    if (t.isEmpty) return null;
    final parts = <String>[];
    final buf = StringBuffer();
    var hasPipe = false;
    var i = 0;
    while (i < t.length) {
      final ch = t[i];
      if (ch == '\\' && i + 1 < t.length) {
        if (t[i + 1] == '|') {
          buf.write('|');
        } else {
          buf
            ..write(ch)
            ..write(t[i + 1]);
        }
        i += 2;
        continue;
      }
      if (ch == '|') {
        hasPipe = true;
        parts.add(buf.toString());
        buf.clear();
        i++;
        continue;
      }
      buf.write(ch);
      i++;
    }
    if (!hasPipe) return null;
    parts.add(buf.toString());
    if (parts.isNotEmpty && parts.first.isEmpty) parts.removeAt(0);
    if (parts.isNotEmpty && parts.last.isEmpty) parts.removeLast();
    if (parts.isEmpty) return null;
    return parts.map((p) => p.trim()).toList();
  }

  static String _trimLeadingSpaces(String line, int max) {
    var idx = 0;
    while (idx < line.length && idx < max && line[idx] == ' ') {
      idx++;
    }
    return idx == 0 ? line : line.substring(idx);
  }

  static (int, String?)? _fenceOpen(String line) {
    final s = _trimLeadingSpaces(line, 3);
    if (!s.startsWith('```')) return null;
    var count = 0;
    while (count < s.length && s[count] == '`') {
      count++;
    }
    final info = s.substring(count).trim();
    if (info.contains('`')) return null;
    return (count, info.isEmpty ? null : info);
  }

  static bool _isFenceClose(String line, int openLen) {
    final s = _trimLeadingSpaces(line, 3);
    var count = 0;
    while (count < s.length && s[count] == '`') {
      count++;
    }
    if (count < openLen) return false;
    for (var k = count; k < s.length; k++) {
      if (!_isWs(s[k])) return false;
    }
    return true;
  }

  static bool _isRule(String line) {
    final t = line.trim();
    if (t.length < 3) return false;
    final marker = t[0];
    if (marker != '-' && marker != '*' && marker != '_') return false;
    var count = 0;
    for (var k = 0; k < t.length; k++) {
      final ch = t[k];
      if (ch == marker) {
        count++;
      } else if (ch != ' ' && ch != '\t') {
        return false;
      }
    }
    return count >= 3;
  }

  static (int, String)? _heading(String line) {
    final s = _trimLeadingSpaces(line, 3);
    var level = 0;
    while (level < s.length && level < 7 && s[level] == '#') {
      level++;
    }
    if (level < 1 || level > 6) return null;
    if (level < s.length && s[level] != ' ' && s[level] != '\t') return null;
    final content = level < s.length ? s.substring(level + 1).trim() : '';
    return (level, content);
  }

  static String? _quoteLine(String line) {
    final s = _trimLeadingSpaces(line, 3);
    if (!s.startsWith('>')) return null;
    final after = (s.length > 1 && (s[1] == ' ' || s[1] == '\t')) ? 2 : 1;
    return s.substring(after);
  }

  static String _trimStartSpTab(String s) {
    var i = 0;
    while (i < s.length && (s[i] == ' ' || s[i] == '\t')) {
      i++;
    }
    return s.substring(i);
  }

  static String? _bulletLine(String line) {
    final s = _trimStartSpTab(line);
    if (s.length < 2) return null;
    final m = s[0];
    if (m != '-' && m != '*' && m != '+') return null;
    if (s[1] != ' ' && s[1] != '\t') return null;
    return _trimStartSpTab(s.substring(2));
  }

  static (int, String)? _numberedLine(String line) {
    final s = _trimStartSpTab(line);
    var end = 0;
    while (end < s.length && _isDigit(s[end])) {
      end++;
    }
    if (end == 0 || end + 1 >= s.length) return null;
    if (s[end] != '.' || (s[end + 1] != ' ' && s[end + 1] != '\t')) return null;
    final n = int.tryParse(s.substring(0, end)) ?? 1;
    return (n, _trimStartSpTab(s.substring(end + 2)));
  }

  static List<MdSpan> _inline(String s) => _parseInline(s, 0, s.length);

  static List<MdSpan> _parseInline(String s, int start, int end) {
    if (start >= end) return const [];
    final out = <MdSpan>[];
    final text = StringBuffer();
    final ticks = _UnclosedBackticks();
    List<int>? parens;
    var noDoubleStar = false, noDoubleUnder = false, noSingleStar = false, noSingleUnder = false;

    void flush() {
      if (text.isNotEmpty) {
        out.add(MdText(text.toString()));
        text.clear();
      }
    }

    var i = start;
    while (i < end) {
      final c = s[i];
      if (c == '\\' && i + 1 < end && _escapable(s[i + 1])) {
        text.write(s[i + 1]);
        i += 2;
        continue;
      }
      if (c == '`') {
        final openLen = _countRun(s, i, '`', end);
        final closeEnd = ticks.findEnd(s, i, openLen, end);
        if (closeEnd != -1) {
          final raw = s.substring(i + openLen, closeEnd - openLen);
          final code = (raw.length >= 2 && raw.startsWith(' ') && raw.endsWith(' ') && raw.trim().isNotEmpty)
              ? raw.substring(1, raw.length - 1)
              : raw;
          flush();
          out.add(MdInlineCode(code));
          i = closeEnd;
          continue;
        }
        text.write('`' * openLen);
        i += openLen;
        continue;
      }
      if (c == '[') {
        final link = _tryLink(s, i, start, end, () => parens ??= _parenMatches(s, start, end));
        if (link != null) {
          flush();
          out.add(link.$1);
          i = link.$2;
          continue;
        }
        text.write('[');
        i++;
        continue;
      }
      if (c == '*' && i + 1 < end && s[i + 1] == '*') {
        if (!noDoubleStar) {
          final close = _findDoubleCloser(s, '*', i + 2, end);
          if (close == -1) {
            noDoubleStar = true;
          } else if (close > i + 2) {
            flush();
            out.add(MdBold(_parseInline(s, i + 2, close)));
            i = close + 2;
            continue;
          }
        }
        text.write('**');
        i += 2;
        continue;
      }
      if (c == '_' && i + 1 < end && s[i + 1] == '_') {
        final canOpen = i == start || !_isLetterOrDigit(s[i - 1]);
        if (canOpen && !noDoubleUnder) {
          final close = _findDoubleCloser(s, '_', i + 2, end, wordBoundary: true);
          if (close == -1) {
            noDoubleUnder = true;
          } else if (close > i + 2) {
            flush();
            out.add(MdBold(_parseInline(s, i + 2, close)));
            i = close + 2;
            continue;
          }
        }
        text.write('__');
        i += 2;
        continue;
      }
      if (c == '*') {
        if (!noSingleStar) {
          final close = _findSingleCloser(s, '*', i + 1, end, wordBoundary: false);
          if (close == -1) {
            noSingleStar = true;
          } else if (close > i + 1) {
            flush();
            out.add(MdItalic(_parseInline(s, i + 1, close)));
            i = close + 1;
            continue;
          }
        }
        text.write('*');
        i++;
        continue;
      }
      if (c == '_') {
        final canOpen = i == start || !_isLetterOrDigit(s[i - 1]);
        if (canOpen && !noSingleUnder) {
          final close = _findSingleCloser(s, '_', i + 1, end, wordBoundary: true);
          if (close == -1) {
            noSingleUnder = true;
          } else if (close > i + 1) {
            flush();
            out.add(MdItalic(_parseInline(s, i + 1, close)));
            i = close + 1;
            continue;
          }
        }
        text.write('_');
        i++;
        continue;
      }
      text.write(c);
      i++;
    }
    flush();
    return out;
  }

  static (MdLink, int)? _tryLink(String s, int linkStart, int inlineStart, int end, List<int> Function() parens) {
    var j = linkStart + 1;
    while (j < end) {
      final ch = s[j];
      if (ch == '\\' && j + 1 < end) {
        j += 2;
        continue;
      }
      if (ch == '[') return null;
      if (ch == ']') {
        if (j + 1 >= end || s[j + 1] != '(') return null;
        final close = parens()[j + 1 - inlineStart];
        if (close == -1) return null;
        return (MdLink(s.substring(linkStart + 1, j), s.substring(j + 2, close).trim()), close + 1);
      }
      j++;
    }
    return null;
  }

  static List<int> _parenMatches(String s, int start, int end) {
    final matches = List<int>.filled(end - start, -1);
    final stack = <int>[];
    var p = start;
    while (p < end) {
      switch (s[p]) {
        case '\\':
          p += p + 1 < end ? 2 : 1;
        case '(':
          stack.add(p);
          p++;
        case ')':
          if (stack.isNotEmpty) matches[stack.removeLast() - start] = p;
          p++;
        default:
          p++;
      }
    }
    return matches;
  }

  static int _countRun(String s, int start, String ch, int end) {
    var k = start;
    while (k < end && s[k] == ch) {
      k++;
    }
    return k - start;
  }

  static int _findDoubleCloser(String s, String marker, int from, int end, {bool wordBoundary = false}) {
    var i = from;
    final ticks = _UnclosedBackticks();
    while (i + 1 < end) {
      final ch = s[i];
      if (ch == '\\' && i + 1 < end) {
        i += 2;
        continue;
      }
      if (ch == '`') {
        final openLen = _countRun(s, i, '`', end);
        final closeEnd = ticks.findEnd(s, i, openLen, end);
        i = closeEnd != -1 ? closeEnd : i + openLen;
        continue;
      }
      if (ch == marker && s[i + 1] == marker) {
        var pos = i;
        if (pos + 2 < end && s[pos + 2] == marker && (pos + 3 >= end || s[pos + 3] != marker)) pos++;
        if (!wordBoundary || pos + 2 >= end || !_isLetterOrDigit(s[pos + 2])) return pos;
      }
      i++;
    }
    return -1;
  }

  static int _findSingleCloser(String s, String marker, int from, int end, {required bool wordBoundary}) {
    var i = from;
    var inDouble = false;
    final ticks = _UnclosedBackticks();
    while (i < end) {
      final ch = s[i];
      if (ch == '\\' && i + 1 < end) {
        i += 2;
        continue;
      }
      if (ch == '`') {
        final openLen = _countRun(s, i, '`', end);
        final closeEnd = ticks.findEnd(s, i, openLen, end);
        i = closeEnd != -1 ? closeEnd : i + openLen;
        continue;
      }
      if (ch == marker) {
        final run = _countRun(s, i, marker, end);
        if (run == 1) {
          if (!wordBoundary || i + 1 >= end || !_isLetterOrDigit(s[i + 1])) return i;
        } else if (run == 2) {
          if (!wordBoundary || !inDouble || i + 2 >= end || !_isLetterOrDigit(s[i + 2])) inDouble = !inDouble;
        } else if (run == 3 && inDouble) {
          final pos = i + 2;
          if (!wordBoundary || pos + 1 >= end || !_isLetterOrDigit(s[pos + 1])) return pos;
        }
        i += run;
        continue;
      }
      i++;
    }
    return -1;
  }

  static bool _escapable(String ch) => r'\`*_{}[]()#+-.!'.contains(ch);
}

class _UnclosedBackticks {
  bool _noMoreSingle = false;
  Set<int>? _failedMulti;

  int findEnd(String s, int openStart, int openLen, int end) {
    if (openLen == 1 && _noMoreSingle) return -1;
    if (openLen > 1 && (_failedMulti?.contains(openLen) ?? false)) return -1;
    final closeEnd = _codeSpanEnd(s, openStart, openLen, end);
    if (closeEnd == -1) {
      if (openLen == 1) {
        _noMoreSingle = true;
      } else {
        (_failedMulti ??= <int>{}).add(openLen);
      }
    }
    return closeEnd;
  }

  static int _codeSpanEnd(String s, int openStart, int openLen, int end) {
    var j = openStart + openLen;
    while (j < end) {
      if (s[j] == '`') {
        var k = j;
        while (k < end && s[k] == '`') {
          k++;
        }
        final run = k - j;
        if (run == openLen) return j + run;
        j += run;
      } else {
        j++;
      }
    }
    return -1;
  }
}
