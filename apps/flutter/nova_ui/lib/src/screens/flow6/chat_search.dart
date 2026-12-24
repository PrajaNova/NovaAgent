import '../../host/models.dart';
import '../../host/nova_host.dart';

/// One `chat.search` result: the [ChatEntry] plus the optional `snippet`
/// (the message text around the match) that the Search chats board shows
/// under the title. `chat.search` returns `[ChatEntry]` in SPEC.md; a host
/// that doesn't send `snippet` simply shows no second line.
class ChatSearchHit {
  const ChatSearchHit({required this.entry, this.snippet});
  final ChatEntry entry;
  final String? snippet;

  factory ChatSearchHit.fromMap(JsonMap m) {
    final s = strOrNull(m, 'snippet');
    return ChatSearchHit(entry: ChatEntry.fromMap(m), snippet: s == null || s.trim().isEmpty ? null : s);
  }
}

extension ChatSearchHits on NovaHost {
  /// `chat.search {q}` keeping each item's optional `snippet`.
  Future<List<ChatSearchHit>> chatSearchHits(String q) async =>
      listOf(await invoke('chat.search', {'q': q}), ChatSearchHit.fromMap);
}

/// Finds every case-insensitive match of [query] in [text], as
/// (start, end) pairs, for highlighting.
List<(int, int)> matchRanges(String text, String query) {
  final q = query.trim().toLowerCase();
  if (q.isEmpty) return const [];
  final t = text.toLowerCase();
  final out = <(int, int)>[];
  var i = t.indexOf(q);
  while (i >= 0) {
    out.add((i, i + q.length));
    i = t.indexOf(q, i + q.length);
  }
  return out;
}

const _weekdays = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const _months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/// "Today", "Yesterday", a weekday within the last week ("Mon"), else
/// "Dec 3" (with the year when it isn't this year).
String chatDateLabel(int updatedAtMs, DateTime now) {
  if (updatedAtMs <= 0) return '';
  final d = DateTime.fromMillisecondsSinceEpoch(updatedAtMs);
  final today = DateTime(now.year, now.month, now.day);
  final day = DateTime(d.year, d.month, d.day);
  final days = today.difference(day).inDays;
  if (days <= 0) return 'Today';
  if (days == 1) return 'Yesterday';
  if (days < 7) return _weekdays[d.weekday - 1];
  final md = '${_months[d.month - 1]} ${d.day}';
  return d.year == now.year ? md : '$md, ${d.year}';
}
