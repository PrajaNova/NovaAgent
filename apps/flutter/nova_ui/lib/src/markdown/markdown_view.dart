import 'dart:async';

import 'package:flutter/gestures.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../theme/tokens.dart';
import '../widgets/pressable.dart';
import 'markdown.dart';

/// True for http(s) links, the only ones a reply may open.
bool isSafeHttpUrl(String url) {
  final t = url.trim().toLowerCase();
  return t.startsWith('http://') || t.startsWith('https://');
}

/// Renders reply Markdown with the Nova tokens (a port of
/// ui/chat/MarkdownView.kt). Body text, 16px between blocks.
class NovaMarkdown extends StatefulWidget {
  const NovaMarkdown(this.text, {super.key, this.onLink, this.style});

  final String text;

  /// Called with a safe http(s) URL when a link is tapped.
  final ValueChanged<String>? onLink;

  /// Base paragraph style (default Body).
  final TextStyle? style;

  @override
  State<NovaMarkdown> createState() => _NovaMarkdownState();
}

class _NovaMarkdownState extends State<NovaMarkdown> {
  late List<MdBlock> _blocks = Markdown.parse(widget.text);
  final List<TapGestureRecognizer> _recognizers = [];

  @override
  void didUpdateWidget(NovaMarkdown old) {
    super.didUpdateWidget(old);
    if (old.text != widget.text) _blocks = Markdown.parse(widget.text);
  }

  @override
  void dispose() {
    for (final r in _recognizers) {
      r.dispose();
    }
    super.dispose();
  }

  TextStyle get _body => widget.style ?? NovaText.body;

  InlineSpan _spans(List<MdSpan> spans) => TextSpan(children: [for (final s in spans) _span(s)]);

  InlineSpan _span(MdSpan span) {
    switch (span) {
      case MdText(:final s):
        return TextSpan(text: s);
      case MdBold(:final children):
        return TextSpan(style: const TextStyle().weight(600), children: [for (final c in children) _span(c)]);
      case MdItalic(:final children):
        return TextSpan(
            style: const TextStyle(fontStyle: FontStyle.italic), children: [for (final c in children) _span(c)]);
      case MdInlineCode(:final s):
        return TextSpan(
          text: s,
          style: NovaText.data.copyWith(
            fontSize: (_body.fontSize ?? 15) - 1,
            height: null,
            backgroundColor: NovaColors.indigoTint,
          ),
        );
      case MdLink(:final text, :final url):
        if (!isSafeHttpUrl(url) || widget.onLink == null) return TextSpan(text: text);
        final r = TapGestureRecognizer()..onTap = () => widget.onLink!(url.trim());
        _recognizers.add(r);
        return TextSpan(
          text: text,
          recognizer: r,
          style: const TextStyle(
            color: NovaColors.indigoText,
            decoration: TextDecoration.underline,
            decorationColor: NovaColors.indigoText,
          ),
        );
    }
  }

  Widget _rich(List<MdSpan> spans, TextStyle style) => Text.rich(_spans(spans), style: style);

  @override
  Widget build(BuildContext context) {
    for (final r in _recognizers) {
      r.dispose();
    }
    _recognizers.clear();
    final body = _body;
    final children = <Widget>[];
    for (final block in _blocks) {
      children.add(switch (block) {
        MdParagraph(:final spans) => _rich(spans, body),
        MdHeading(:final level, :final spans) => Semantics(
            header: true,
            child: _rich(
                spans,
                switch (level) {
                  1 => NovaText.titleLg,
                  2 => NovaText.title,
                  _ => body.weight(600),
                }),
          ),
        MdBullet(:final items) => _list([for (final it in items) (null, it)], body),
        MdNumbered(:final start, :final items) =>
          _list([for (var k = 0; k < items.length; k++) ('${start + k}.', items[k])], body),
        MdCode(:final lang, :final text) => _CodeBlock(lang: lang, text: text),
        // No one-sided accent bars (DESIGN.md): a quiet inset surface instead.
        MdQuote(:final spans) => Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
            decoration: const BoxDecoration(
              color: Color.fromRGBO(15, 23, 42, 0.04),
              borderRadius: NovaRadii.rSm,
            ),
            child: _rich(spans, body.copyWith(color: NovaColors.muted)),
          ),
        MdTable() => _table(block, body),
        MdRule() => const SizedBox(height: 1, width: double.infinity, child: ColoredBox(color: NovaColors.line)),
      });
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (var i = 0; i < children.length; i++) ...[
          if (i > 0) const SizedBox(height: 16),
          children[i],
        ],
      ],
    );
  }

  Widget _list(List<(String?, List<MdSpan>)> items, TextStyle body) {
    final lineH = (body.fontSize ?? 15) * (body.height ?? 1.6);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (var k = 0; k < items.length; k++) ...[
          if (k > 0) const SizedBox(height: 8),
          Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
            if (items[k].$1 == null)
              Padding(
                padding: EdgeInsets.only(top: (lineH - 6) / 2, left: 2, right: 10),
                child: Container(
                  width: 6,
                  height: 6,
                  decoration: const BoxDecoration(color: NovaColors.ink2, shape: BoxShape.circle),
                ),
              )
            else
              Padding(
                padding: const EdgeInsets.only(right: 8),
                child: Text(items[k].$1!, style: body.copyWith(color: NovaColors.muted)),
              ),
            Expanded(child: _rich(items[k].$2, body)),
          ]),
        ],
      ],
    );
  }

  Widget _table(MdTable t, TextStyle body) {
    final cols = t.header.length;
    if (cols == 0) return const SizedBox.shrink();
    final scroll = cols > 3;
    Widget row(List<List<MdSpan>> cells, bool header) => Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            for (var c = 0; c < cols; c++)
              _cell(
                scroll: scroll,
                weight: _weight(t, c),
                child: Padding(
                  padding: EdgeInsets.only(top: 8, bottom: 8, right: c < cols - 1 ? 8 : 0),
                  child: _rich(c < cells.length ? cells[c] : const [],
                      header || c == 0 ? NovaText.label : body),
                ),
              ),
          ],
        );
    const divider = SizedBox(height: 1, width: double.infinity, child: ColoredBox(color: NovaColors.line));
    final table = Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        row(t.header, true),
        divider,
        for (final r in t.rows) ...[row(r, false), divider],
      ],
    );
    if (!scroll) return table;
    return SingleChildScrollView(
      scrollDirection: Axis.horizontal,
      child: SizedBox(width: 120.0 * cols, child: table),
    );
  }

  Widget _cell({required bool scroll, required int weight, required Widget child}) =>
      scroll ? SizedBox(width: 120, child: child) : Expanded(flex: weight, child: child);

  int _weight(MdTable t, int col) {
    int longest(List<MdSpan> spans) =>
        mdPlainText(spans).split(RegExp(r'\s+')).fold(0, (m, w) => w.length > m ? w.length : m);
    var l = longest(t.header[col]);
    for (final r in t.rows) {
      if (col < r.length) l = l > longest(r[col]) ? l : longest(r[col]);
    }
    return l.clamp(6, 14);
  }
}

class _CodeBlock extends StatefulWidget {
  const _CodeBlock({required this.lang, required this.text});
  final String? lang;
  final String text;

  @override
  State<_CodeBlock> createState() => _CodeBlockState();
}

class _CodeBlockState extends State<_CodeBlock> {
  bool _copied = false;
  Timer? _t;

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => ClipRRect(
        borderRadius: NovaRadii.rSm,
        child: ColoredBox(
          color: const Color.fromRGBO(15, 23, 42, 0.05),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Padding(
                padding: const EdgeInsets.only(left: 12),
                child: Row(children: [
                  Expanded(
                    child: Text(
                      (widget.lang?.trim().isNotEmpty ?? false) ? widget.lang! : 'code',
                      style: NovaText.dataSmall.copyWith(color: NovaColors.muted),
                    ),
                  ),
                  Pressable(
                    onTap: () {
                      Clipboard.setData(ClipboardData(text: widget.text));
                      setState(() => _copied = true);
                      _t?.cancel();
                      _t = Timer(const Duration(milliseconds: 1500), () {
                        if (mounted) setState(() => _copied = false);
                      });
                    },
                    semanticLabel: 'Copy code',
                    excludeChildSemantics: true,
                    builder: (context, s) => Center(
                      widthFactor: 1,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 12),
                        child: Text(_copied ? 'Copied' : 'Copy',
                            style: NovaText.overline
                                .weight(600)
                                .copyWith(color: _copied ? NovaColors.indigoText : NovaColors.muted)),
                      ),
                    ),
                  ),
                ]),
              ),
              const SizedBox(height: 1, child: ColoredBox(color: NovaColors.line)),
              SingleChildScrollView(
                scrollDirection: Axis.horizontal,
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                child: Text(widget.text, style: NovaText.data, softWrap: false),
              ),
            ],
          ),
        ),
      );
}
