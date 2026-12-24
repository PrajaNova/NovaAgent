import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow6/add_memory_screen.dart';
import 'package:nova_ui/src/screens/flow6/chat_search.dart';
import 'package:nova_ui/src/screens/flow6/memory_screen.dart';
import 'package:nova_ui/src/screens/flow6/search_chats_screen.dart';

import '../support/fonts.dart';

Future<FakeHost> _pump(WidgetTester tester, String route, {void Function(FakeHost)? setup}) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final host = FakeHost(live: false);
  setup?.call(host);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 300));
  return host;
}

Iterable<JsonMap> _args(FakeHost h, String method) => h.calls.where((c) => c.$1 == method).map((c) => c.$2);

Finder _in<T>(Finder f) => find.descendant(of: find.byType(T), matching: f);

void main() {
  setUpAll(loadNovaFonts);

  testWidgets('Memory: the bin forgets one, Undo adds it back', (tester) async {
    final host = await _pump(tester, 'Memory');
    expect(_in<MemoryScreen>(find.text('Prefers short replies')), findsOneWidget);

    await tester.tap(find.bySemanticsLabel('Forget: Prefers short replies'));
    await tester.pump();
    expect(_args(host, 'memory.forget').single['key'], 'm1');
    await tester.pump(const Duration(milliseconds: 300));
    expect(_in<MemoryScreen>(find.text('Prefers short replies')), findsNothing);

    await tester.tap(find.text('Undo'));
    await tester.pump(const Duration(milliseconds: 300));
    expect(_args(host, 'memory.add').single['text'], 'Prefers short replies');
    expect(_in<MemoryScreen>(find.text('Prefers short replies')), findsOneWidget);
    await tester.pump(const Duration(seconds: 5));
  });

  testWidgets('Memory: an empty list shows the empty state; Add memory opens the page', (tester) async {
    await _pump(tester, 'Memory', setup: (h) => h.setMemories(const []));
    expect(find.text('Nothing remembered yet'), findsOneWidget);
    expect(find.text('What NovaAgent remembers about you. Kept on this device.'), findsOneWidget);

    await tester.tap(find.bySemanticsLabel('Add memory'));
    await tester.pumpAndSettle();
    expect(find.byType(AddMemoryScreen), findsOneWidget);
  });

  testWidgets('Add a memory: Save is off until there is text; an idea fills it; Save calls memory.add',
      (tester) async {
    final host = await _pump(tester, 'Memory');
    await tester.tap(find.bySemanticsLabel('Add memory'));
    await tester.pumpAndSettle();

    await tester.tap(find.text('Save memory'));
    await tester.pump();
    expect(_args(host, 'memory.add'), isEmpty);

    await tester.tap(find.text('Call my mom Ma'));
    await tester.pump();
    await tester.tap(find.text('Save memory'));
    await tester.pumpAndSettle();
    expect(_args(host, 'memory.add').single['text'], 'Call my mom Ma');
    expect(find.byType(AddMemoryScreen), findsNothing);
    expect(_in<MemoryScreen>(find.text('Call my mom Ma')), findsOneWidget);
  });

  testWidgets('Search chats: debounced chat.search, then tap opens the chat', (tester) async {
    final host = await _pump(tester, 'SearchChats');
    await tester.enterText(_in<SearchChatsScreen>(find.byType(EditableText)), 'tim');
    await tester.pump(const Duration(milliseconds: 100));
    await tester.enterText(_in<SearchChatsScreen>(find.byType(EditableText)), 'timer');
    await tester.pump(const Duration(milliseconds: 100));
    expect(_args(host, 'chat.search'), isEmpty);
    await tester.pump(const Duration(milliseconds: 300));
    expect(_args(host, 'chat.search').map((a) => a['q']), ['timer']);
    expect(find.text('2 chats'), findsOneWidget);
    expect(_in<SearchChatsScreen>(find.text('Pasta night')), findsOneWidget);

    await tester.tap(_in<SearchChatsScreen>(find.text('Timer and a message')));
    await tester.pumpAndSettle();
    expect(_args(host, 'chat.open').single['chatId'], 'c1');
    expect(find.byType(ChatScreen), findsOneWidget);
  });

  test('chat date labels', () {
    final now = DateTime(2026, 12, 24, 18, 30);
    int ms(DateTime d) => d.millisecondsSinceEpoch;
    expect(chatDateLabel(ms(DateTime(2026, 12, 24, 8)), now), 'Today');
    expect(chatDateLabel(ms(DateTime(2026, 12, 23, 23)), now), 'Yesterday');
    expect(chatDateLabel(ms(DateTime(2026, 12, 21, 9)), now), 'Mon');
    expect(chatDateLabel(ms(DateTime(2026, 12, 3)), now), 'Dec 3');
    expect(chatDateLabel(ms(DateTime(2025, 12, 3)), now), 'Dec 3, 2025');
    expect(matchRanges('Set a Timer, timer', 'timer'), [(6, 11), (13, 18)]);
  });
}
