import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

/// A FakeHost whose chat.confirm refuses with [reason].
class _RefusingHost extends FakeHost {
  _RefusingHost(this.reason) : super(live: false);
  final String reason;

  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async {
    if (method == 'chat.confirm') {
      calls.add((method, args));
      return {'accepted': false, 'reason': reason};
    }
    return super.invoke(method, args);
  }
}

Future<FakeHost> _open(WidgetTester tester, String route, {FakeHost? host, bool phone = true}) async {
  final size = phone ? const Size(390, 844) : const Size(1280, 800);
  tester.view.physicalSize = size;
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final h = host ?? FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(h);
  await tester.pumpWidget(NovaApp(host: h, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 700));
  return h;
}

/// Lets snackbars and timers finish.
Future<void> _settle(WidgetTester tester) async {
  await tester.pump(const Duration(seconds: 5));
  await tester.pumpWidget(const SizedBox());
}

List<JsonMap> _args(FakeHost h, String method) => [
  for (final c in h.calls)
    if (c.$1 == method) c.$2,
];

void main() {
  testWidgets('confirm card: once, always and no call the host with the card id', (tester) async {
    final h = await _open(tester, 'Chat');
    await tester.tap(find.text('Send once'));
    await tester.pump();
    final once = _args(h, 'chat.confirm');
    expect(once.single, {'turnId': 't2', 'cardId': 'stream-confirm:t2:0', 'choice': 'once'});
    await _settle(tester);
  });

  testWidgets('confirm card: Always allow saves; No cancels', (tester) async {
    var h = await _open(tester, 'Chat');
    await tester.tap(find.text('Always allow texts to Mom'));
    await tester.pump();
    expect(_args(h, 'chat.confirm').single['choice'], 'always');
    expect(find.text("Saved. NovaAgent won't ask again for this."), findsOneWidget);
    await _settle(tester);

    h = await _open(tester, 'Chat');
    await tester.tap(find.text('No'));
    await tester.pump();
    expect(_args(h, 'chat.cancelCard').single, {'turnId': 't2'});
    await _settle(tester);
  });

  testWidgets('a refused confirm is shown honestly', (tester) async {
    await _open(tester, 'Chat', host: _RefusingHost('STALE_CARD'));
    await tester.tap(find.text('Send once'));
    await tester.pump();
    expect(find.text('This card changed. Check it again before you tap.'), findsOneWidget);
    await _settle(tester);
  });

  testWidgets('delete card: armed 600 ms, Keep it / Delete, never Always allow', (tester) async {
    final h = FakeHost(live: false);
    NovaRoutes.byName('DeleteConfirm')!.preview!(h);
    tester.view.physicalSize = const Size(390, 844);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(NovaApp(host: h, initialRoute: 'DeleteConfirm'));
    await tester.pump();
    await tester.tap(find.text('Delete').last, warnIfMissed: false);
    expect(_args(h, 'chat.confirm'), isEmpty);
    await tester.pump(const Duration(milliseconds: 700));
    expect(find.textContaining('Always allow'), findsNothing);
    expect(find.text("This can't be undone."), findsOneWidget);
    await tester.tap(find.text('Delete').last);
    await tester.pump();
    expect(_args(h, 'chat.confirm').single['cardId'], 'stream-confirm:t5:0');
    await _settle(tester);
  });

  testWidgets('working: Stop stops the running turn', (tester) async {
    final h = await _open(tester, 'Working');
    expect(find.text('Working…'), findsOneWidget);
    expect(find.text('Finding Sam in your contacts'), findsOneWidget);
    await tester.tap(find.bySemanticsLabel('Stop'));
    await tester.pump();
    expect(_args(h, 'chat.stop').single, {'turnId': 't3'});
    await _settle(tester);
  });

  testWidgets('composer: send, dictate and Talk', (tester) async {
    final h = await _open(tester, 'Missed');
    await tester.enterText(find.byType(EditableText), 'Thanks');
    await tester.pump();
    expect(_args(h, 'chat.setQuery').last, {'text': 'Thanks'});
    await tester.tap(find.bySemanticsLabel('Send'));
    await tester.pump();
    expect(_args(h, 'chat.submit').single, {'text': 'Thanks'});
    await tester.pump(const Duration(milliseconds: 400));
    await tester.tap(find.bySemanticsLabel('Dictate'));
    await tester.pump();
    expect(_args(h, 'voice.tapMic'), hasLength(1));
    await _settle(tester);
  });

  testWidgets('what did I miss: Reply puts the reply in the composer', (tester) async {
    final h = await _open(tester, 'Missed');
    expect(find.text('This chat read your notifications, so any reply will ask first.'), findsOneWidget);
    await tester.tap(find.bySemanticsLabel('Reply to Sam'));
    await tester.pump();
    expect(_args(h, 'chat.setQuery').last, {'text': 'Reply to Sam: '});
    expect(find.text('Reply to Sam: '), findsOneWidget);
    await _settle(tester);
  });

  testWidgets('attachment: remove and summarise', (tester) async {
    final h = await _open(tester, 'FileAttached');
    expect(find.text('lease-2026.pdf'), findsOneWidget);
    expect(find.text('Ask anything about the file.'), findsOneWidget);
    await tester.tap(find.text('Summarise'));
    await tester.pump();
    expect(_args(h, 'attach.summarise'), hasLength(1));
    await tester.tap(find.bySemanticsLabel('Remove file'));
    await tester.pump();
    expect(_args(h, 'attach.remove'), hasLength(1));
    await _settle(tester);
  });

  testWidgets('file card: Open and Share', (tester) async {
    final h = await _open(tester, 'FileMade');
    await tester.tap(find.bySemanticsLabel('Open lease-summary.md'));
    await tester.tap(find.bySemanticsLabel('Share lease-summary.md'));
    await tester.pump();
    expect(_args(h, 'files.open').single['name'], 'lease-summary.md');
    expect(_args(h, 'files.share').single['mime'], 'text/markdown');
    await _settle(tester);
  });

  testWidgets('model sheet: Get downloads; a ready model sets the brain', (tester) async {
    final h = await _open(tester, 'ModelPicker');
    expect(find.text('Model for this chat'), findsOneWidget);
    await tester.tap(find.bySemanticsLabel('Get Qwen3.5 2B'));
    await tester.pump();
    expect(_args(h, 'models.download').single, {'id': 'qwen3_5_2b'});
    await tester.tap(find.text('LFM3 1.7B'));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'chat.setBrain').single, {'brain': 'phone'});
    await _settle(tester);
  });

  testWidgets('model sheet: hosted without a key opens Hosted model', (tester) async {
    final h = await _open(tester, 'ModelPicker');
    await tester.tap(find.text('Hosted model'));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'hosted.get'), isNotEmpty);
    expect(_args(h, 'chat.setBrain'), isEmpty);
    await _settle(tester);
  });

  testWidgets('rename and delete the chat', (tester) async {
    var h = await _open(tester, 'Chat');
    await tester.tap(find.bySemanticsLabel('Rename chat'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    final field = find.byWidgetPredicate((w) => w is EditableText && w.controller.text == 'Timer and a message');
    expect(field, findsOneWidget);
    await tester.enterText(field, 'Mom and a timer');
    await tester.pump();
    await tester.tap(find.text('Save'));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'chat.rename').single, {'chatId': 'c1', 'title': 'Mom and a timer'});
    expect(find.text('Mom and a timer'), findsWidgets);
    await _settle(tester);

    h = await _open(tester, 'Chat');
    await tester.tap(find.bySemanticsLabel('Delete chat'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.text('Delete this chat?'), findsOneWidget);
    expect(find.textContaining('Always allow'), findsOneWidget); // only the confirm card's
    await tester.tap(find.text('Delete').last);
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'chat.delete').single, {'chatId': 'c1'});
    await _settle(tester);
  });

  testWidgets('reply actions: long-press, Read aloud', (tester) async {
    final h = await _open(tester, 'Chat');
    await tester.longPress(find.text('Done. Your 10 minute timer is running.'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    await tester.tap(find.text('Read aloud'));
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'voice.readAloud').single, {'turnId': 't1', 'text': 'Done. Your 10 minute timer is running.'});
    await _settle(tester);
  });

  testWidgets('+ menu: Add files picks a file and opens the chat', (tester) async {
    final h = await _open(tester, 'PlusMenu');
    await tester.tap(find.text('Add files'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(_args(h, 'attach.pick').single, {'source': 'file'});
    expect(find.text('Ask anything about the file.'), findsOneWidget);
    await _settle(tester);
  });

  testWidgets('a failed turn offers Try again', (tester) async {
    final h = await _open(tester, 'Chat');
    h.showFailedExample();
    await tester.pump();
    await tester.pump();
    expect(find.text('The model stopped before it answered.'), findsOneWidget);
    await tester.tap(find.text('Try again'));
    await tester.pump();
    expect(_args(h, 'chat.retry').single, {'turnId': 't6'});
    await _settle(tester);
  });

  testWidgets('picked skill: chip, hint, reply label, and ✕ calls chatSetSkill(null)', (tester) async {
    final h = await _open(tester, 'Missed');
    await h.chatSetSkill('plan_a_trip');
    await h.chatSubmit('Help me organize today');
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.byType(SkillChip), findsOneWidget);
    expect(find.text('Where to, which dates, and what do you enjoy?'), findsOneWidget);
    await tester.scrollUntilVisible(
      find.textContaining('This is an example reply'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    await tester.pump();
    // Chip label + assistant reply label both show the skill name.
    expect(find.text('Plan a trip'), findsNWidgets(2));
    await tester.tap(find.bySemanticsLabel('Stop using Plan a trip'));
    await tester.pump();
    expect(_args(h, 'chat.setSkill').last, {'skillId': null});
    expect(find.byType(SkillChip), findsNothing);
    expect(find.text('Where to, which dates, and what do you enjoy?'), findsNothing);
    await _settle(tester);
  });
}
