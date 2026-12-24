import '../../host/nova_host.dart';

/// Host calls the chat screen needs that are not in SPEC.md yet. FakeHost
/// answers them; native must add them (see the flow 2 report).
extension Flow2Host on NovaHost {
  /// `chat.rename {chatId, title}` -> null. Renames a chat in `chat.list`.
  Future<void> chatRename(String? chatId, String title) => invoke('chat.rename', {'chatId': ?chatId, 'title': title});
}

/// What a refused tap means, in words (`chat.confirm` `reason`, or the
/// message of `PlatformException('refused', reason)`).
String refusalText(String? reason) => switch (reason) {
  'NOT_ARMED' => 'That tap came too fast. Look at the card, then tap again.',
  'STALE_CARD' => 'This card changed. Check it again before you tap.',
  'WRONG_KIND' => "That choice doesn't fit this card.",
  'NOT_ACTIONABLE' => 'This card is no longer waiting for you.',
  _ => "That didn't go through. Try again.",
};
