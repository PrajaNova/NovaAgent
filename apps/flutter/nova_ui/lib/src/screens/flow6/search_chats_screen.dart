import 'dart:async';

import 'package:flutter/services.dart' show TextInputAction;
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show TextField, InputDecoration, InputBorder;

import '../../app/nova_app.dart';
import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'chat_search.dart';

/// The query a preview starts with (the canvas shows "timer"). Keyed by
/// host, so it only ever applies to the FakeHost a route preview set up.
final searchPreviewQuery = Expando<String>('searchPreviewQuery');

/// Search chats (canvas board "SearchChats"): a search field, the number of
/// chats found and one row per chat (title, the matching text with the
/// match marked, and the date). `chat.search` runs 250 ms after the last
/// keystroke; an empty field lists every chat from `chat.list`. Tapping a
/// row opens it (`chat.open`) on the Chat screen.
class SearchChatsScreen extends StatefulWidget {
  const SearchChatsScreen({super.key, this.debounce = const Duration(milliseconds: 250)});

  final Duration debounce;

  @override
  State<SearchChatsScreen> createState() => _SearchChatsScreenState();
}

class _SearchChatsScreenState extends State<SearchChatsScreen> {
  final _controller = TextEditingController();
  Timer? _timer;
  NovaHost? _host;
  StreamSubscription<List<ChatEntry>>? _listSub;

  /// Every chat (for the empty query).
  List<ChatEntry>? _all;

  /// Results for [_shownQuery]; null while the first search runs.
  List<ChatSearchHit>? _hits;
  String _shownQuery = '';
  bool _searching = false;
  Object? _error;
  int _seq = 0;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h == _host) return;
    _host = h;
    _listSub?.cancel();
    _listSub = h.chatList.listen(
      (l) {
        if (mounted) setState(() => _all = l);
      },
      onError: (Object e) {
        if (mounted) setState(() => _error = e);
      },
    );
    final initial = searchPreviewQuery[h];
    if (initial != null && _controller.text.isEmpty) {
      _controller.text = initial;
      _search(initial);
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    _listSub?.cancel();
    _controller.dispose();
    super.dispose();
  }

  void _onChanged(String text) {
    _timer?.cancel();
    if (text.trim().isEmpty) {
      _seq++;
      setState(() {
        _shownQuery = '';
        _hits = null;
        _searching = false;
        _error = null;
      });
      return;
    }
    setState(() => _searching = true);
    _timer = Timer(widget.debounce, () => _search(text));
  }

  Future<void> _search(String text) async {
    final q = text.trim();
    final seq = ++_seq;
    setState(() {
      _searching = true;
      _error = null;
    });
    try {
      final hits = await _host!.chatSearchHits(q);
      if (!mounted || seq != _seq) return;
      setState(() {
        _hits = hits;
        _shownQuery = q;
        _searching = false;
      });
    } catch (e) {
      if (!mounted || seq != _seq) return;
      setState(() {
        _error = e;
        _searching = false;
      });
    }
  }

  void _open(ChatEntry c) {
    context.host.chatOpen(c.id);
    context.novaGo(NovaRoutes.chat);
  }

  @override
  Widget build(BuildContext context) {
    final query = _controller.text.trim();
    final List<ChatSearchHit>? rows = query.isEmpty ? _all?.map((c) => ChatSearchHit(entry: c)).toList() : _hits;
    final now = NovaClock.now();

    final String countText;
    if (_error != null) {
      countText = '';
    } else if (rows == null || (query.isNotEmpty && _searching && _hits == null)) {
      countText = 'Searching…';
    } else {
      countText = rows.length == 1 ? '1 chat' : '${rows.length} chats';
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const NovaTopBar(),
        Expanded(
          child: SingleChildScrollView(
            child: NovaColumn(
              maxWidth: NovaSpace.columnNarrow,
              // Rows run 16px past the text column (the canvas's margin: 0 -16px).
              padding: EdgeInsets.fromLTRB(4, 4, 4, 32 + MediaQuery.viewPaddingOf(context).bottom),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  _inset(Semantics(header: true, child: Text('Chats', style: NovaText.headline))),
                  const SizedBox(height: 12 + 8),
                  _inset(_SearchField(controller: _controller, onChanged: _onChanged)),
                  const SizedBox(height: 12 + 4),
                  if (_error != null)
                    _inset(_ErrorLine(onRetry: () => query.isEmpty ? setState(() => _error = null) : _search(query)))
                  else ...[
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 16 + 4),
                      child: Semantics(
                        liveRegion: true,
                        child: Text(countText, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                      ),
                    ),
                    if (rows != null && rows.isEmpty && query.isNotEmpty) ...[
                      const SizedBox(height: 12),
                      Padding(
                        padding: const EdgeInsets.symmetric(horizontal: 16 + 4),
                        child: Text(
                          'No chats match “$query”. Try another word.',
                          style: NovaText.body.copyWith(color: NovaColors.muted),
                        ),
                      ),
                    ],
                    if (rows != null && rows.isNotEmpty) ...[
                      const SizedBox(height: 12),
                      _Results(rows: rows, query: _shownQuery, now: now, onOpen: _open),
                    ],
                  ],
                  const SizedBox(height: 12),
                  _inset(
                    Text(
                      'Chats are saved on this device only.',
                      style: NovaText.caption.copyWith(color: NovaColors.muted),
                    ),
                  ),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }
}

Widget _inset(Widget child) => Padding(padding: const EdgeInsets.symmetric(horizontal: 16), child: child);

class _SearchField extends StatelessWidget {
  const _SearchField({required this.controller, required this.onChanged});
  final TextEditingController controller;
  final ValueChanged<String> onChanged;

  @override
  Widget build(BuildContext context) => Container(
    constraints: const BoxConstraints(minHeight: NovaSpace.target),
    padding: const EdgeInsets.symmetric(horizontal: 16),
    decoration: BoxDecoration(
      color: NovaColors.lite,
      borderRadius: NovaRadii.rPill,
      border: Border.all(color: NovaColors.liteEdge),
    ),
    child: Row(
      children: [
        NovaIcon(NovaIcons.search, size: 20, color: NovaColors.muted),
        const SizedBox(width: 10),
        Expanded(
          child: Semantics(
            label: 'Search chats',
            textField: true,
            child: TextField(
              controller: controller,
              onChanged: onChanged,
              textInputAction: TextInputAction.search,
              style: NovaText.bodyLg,
              cursorColor: NovaColors.indigo,
              decoration: InputDecoration(
                isDense: true,
                border: InputBorder.none,
                contentPadding: const EdgeInsets.symmetric(vertical: 12),
                hintText: 'Search chats',
                hintStyle: NovaText.bodyLg.copyWith(color: NovaColors.placeholder),
              ),
            ),
          ),
        ),
      ],
    ),
  );
}

class _Results extends StatelessWidget {
  const _Results({required this.rows, required this.query, required this.now, required this.onOpen});
  final List<ChatSearchHit> rows;
  final String query;
  final DateTime now;
  final ValueChanged<ChatEntry> onOpen;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      for (final r in rows)
        _ResultRow(hit: r, query: query, date: chatDateLabel(r.entry.updatedAt, now), onTap: () => onOpen(r.entry)),
    ],
  );
}

class _ResultRow extends StatelessWidget {
  const _ResultRow({required this.hit, required this.query, required this.date, required this.onTap});
  final ChatSearchHit hit;
  final String query;
  final String date;
  final VoidCallback onTap;

  TextSpan _marked(String text, TextStyle style) {
    final ranges = matchRanges(text, query);
    if (ranges.isEmpty) return TextSpan(text: text, style: style);
    final spans = <TextSpan>[];
    var at = 0;
    for (final (s, e) in ranges) {
      if (s > at) spans.add(TextSpan(text: text.substring(at, s)));
      spans.add(
        TextSpan(
          text: text.substring(s, e),
          style: const TextStyle(backgroundColor: NovaColors.selected),
        ),
      );
      at = e;
    }
    if (at < text.length) spans.add(TextSpan(text: text.substring(at)));
    return TextSpan(style: style, children: spans);
  }

  @override
  Widget build(BuildContext context) {
    final snippet = hit.snippet;
    return Pressable(
      onTap: onTap,
      radius: NovaRadii.rMd,
      semanticLabel: [hit.entry.title, ?snippet, if (date.isNotEmpty) date].join(', '),
      excludeChildSemantics: true,
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
        decoration: BoxDecoration(
          color: s.hovered || s.pressed ? NovaColors.navHover : const Color(0x00FFFFFF),
          borderRadius: NovaRadii.rMd,
        ),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    hit.entry.title,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: NovaText.rowTitle.weight(600),
                  ),
                  if (snippet != null) ...[
                    const SizedBox(height: 2),
                    Text.rich(
                      _marked(snippet, NovaText.caption.copyWith(color: NovaColors.muted)),
                      maxLines: 1,
                      softWrap: false,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ],
                ],
              ),
            ),
            const SizedBox(width: 12),
            Padding(
              padding: const EdgeInsets.only(top: 3),
              child: Text(date, style: NovaText.overline.weight(400).copyWith(color: NovaColors.muted)),
            ),
          ],
        ),
      ),
    );
  }
}

class _ErrorLine extends StatelessWidget {
  const _ErrorLine({required this.onRetry});
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 4),
        child: Semantics(
          liveRegion: true,
          child: Text(
            "Couldn't search your chats. Try again.",
            style: NovaText.body.copyWith(color: NovaColors.danger),
          ),
        ),
      ),
      const SizedBox(height: 8),
      NovaButton.outlined(label: 'Try again', onPressed: onRetry),
    ],
  );
}
