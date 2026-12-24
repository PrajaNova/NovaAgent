import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow3/talk_screen.dart';
import 'package:nova_ui/src/screens/flow3/voice_parts.dart';

/// Pumps [route] on a phone-sized FakeHost in that board's state, plus [setup].
Future<FakeHost> _pump(WidgetTester tester, String route, {void Function(FakeHost h)? setup}) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  final host = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(host);
  setup?.call(host);
  addTearDown(host.dispose);
  addTearDown(() => tester.pumpWidget(const SizedBox()));
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 300));
  return host;
}

Future<void> _settle(WidgetTester tester) async {
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 400));
}

List<String> _methods(FakeHost h) => [for (final c in h.calls) c.$1];

Finder _label(String l) => find.bySemanticsLabel(l);

void main() {
  testWidgets('Talk starts talk mode, and End ends it and goes Home', (tester) async {
    final h = await _pump(tester, 'Talk', setup: (h) => h.setVoice({'phase': 'Idle', 'partial': '', 'talkMode': false}));
    expect(_methods(h), contains('perm.status'));
    expect(_methods(h), contains('voice.startTalkMode'));
    expect(find.text('Listening…'), findsOneWidget);

    await tester.tap(_label('End'));
    await _settle(tester);
    expect(_methods(h), contains('voice.endTalkMode'));
    expect(find.byType(TalkScreen), findsNothing);
  });

  testWidgets('Talk does not restart a talk mode that is already running', (tester) async {
    final h = await _pump(tester, 'Talk');
    expect(_methods(h), isNot(contains('voice.startTalkMode')));
    expect(find.text('remind me to', findRichText: true), findsNothing); // one rich line
    expect(find.textContaining('remind me to', findRichText: true), findsOneWidget);
  });

  testWidgets('Mute asks the host to mute the microphone', (tester) async {
    final h = await _pump(tester, 'Talk');
    await tester.tap(_label('Mute microphone'));
    await tester.pump();
    final call = h.calls.lastWhere((c) => c.$1 == 'voice.setMuted');
    expect(call.$2['muted'], true);
    expect(find.text('Microphone muted'), findsOneWidget);
  });

  testWidgets('Pause while speaking barges in', (tester) async {
    final h = await _pump(tester, 'TalkSpeaking');
    expect(find.text('NovaAgent'), findsOneWidget);
    await tester.tap(_label('Pause'));
    await tester.pump();
    expect(_methods(h), contains('voice.bargeIn'));
  });

  testWidgets('Type instead ends talk mode and opens the chat', (tester) async {
    final h = await _pump(tester, 'Talk');
    await tester.tap(_label('Type instead'));
    await _settle(tester);
    expect(_methods(h), contains('voice.endTalkMode'));
    expect(find.byType(ChatScreen), findsOneWidget);
  });

  testWidgets('A confirm card in talk mode approves through chat.confirm', (tester) async {
    final h = await _pump(tester, 'Talk', setup: (h) => h.showChat('c1'));
    expect(find.text('Send once'), findsOneWidget);
    await tester.pump(const Duration(milliseconds: 650));
    await tester.tap(find.text('Send once'));
    await tester.pump();
    final call = h.calls.lastWhere((c) => c.$1 == 'chat.confirm');
    expect(call.$2, {'turnId': 't2', 'cardId': 'stream-confirm:t2:0', 'choice': 'once'});
  });

  testWidgets('Microphone off: Open settings asks for the microphone', (tester) async {
    final h = await _pump(tester, 'MicDenied');
    expect(find.text("NovaAgent can't hear you"), findsOneWidget);
    expect(_methods(h), isNot(contains('voice.startTalkMode')));
    await tester.tap(find.text('Open settings'));
    await tester.pump();
    final call = h.calls.lastWhere((c) => c.$1 == 'perm.request');
    expect(call.$2['permission'], 'microphone');
  });

  testWidgets('Microphone off: when the microphone is turned on, talk starts', (tester) async {
    final h = await _pump(tester, 'MicDenied', setup: (h) => h.setVoice({'phase': 'Idle', 'talkMode': false}));
    h.setPerm({'microphone': true});
    await tester.pump();
    await tester.pump();
    expect(find.text("NovaAgent can't hear you"), findsNothing);
    expect(_methods(h), contains('voice.startTalkMode'));
  });

  testWidgets('Bubble approval: Post once and No go to the host', (tester) async {
    final h = await _pump(tester, 'Bubble');
    expect(find.text('Tap Post in this app?'), findsOneWidget);
    await tester.tap(find.text('Post once'));
    await tester.pump();
    expect(_methods(h), isNot(contains('chat.confirm')), reason: 'taps in the first 600 ms are ignored');
    await tester.pump(const Duration(milliseconds: 650));
    await tester.tap(find.text('Post once'));
    await tester.pump();
    expect(h.calls.lastWhere((c) => c.$1 == 'chat.confirm').$2['choice'], 'once');
  });

  testWidgets('Bubble approval: Always allow saves', (tester) async {
    final h = await _pump(tester, 'Bubble');
    await tester.pump(const Duration(milliseconds: 650));
    await tester.tap(find.text('Always allow Post in this app'));
    await tester.pump();
    expect(h.calls.lastWhere((c) => c.$1 == 'chat.confirm').$2['choice'], 'always');
  });

  testWidgets('Bubble approval: No cancels the card', (tester) async {
    final h = await _pump(tester, 'Bubble');
    await tester.tap(find.text('No'));
    await tester.pump();
    expect(h.calls.lastWhere((c) => c.$1 == 'chat.cancelCard').$2['turnId'], 'tv');
  });

  testWidgets('Bubble taps: idle taps the mic, working stops the turn', (tester) async {
    var h = await _pump(tester, 'BubbleIdle');
    expect(find.text('Tap to talk'), findsOneWidget);
    await tester.tap(_label('NovaAgent voice bubble'));
    expect(_methods(h), contains('voice.tapMic'));

    await tester.pumpWidget(const SizedBox());
    h = await _pump(tester, 'BubbleWorking');
    await tester.tap(_label('Working'));
    expect(_methods(h), contains('chat.stop'));
  });

  testWidgets('Bubble result: Undo and Open chat', (tester) async {
    final h = await _pump(tester, 'BubbleResult');
    expect(find.text('Torch is on and your 5 minute timer is running.'), findsOneWidget);
    await tester.tap(find.text('Undo torch'));
    await tester.pump();
    expect(h.calls.lastWhere((c) => c.$1 == 'chat.undo').$2['turnId'], 'tv');
    await tester.tap(find.text('Open chat'));
    await _settle(tester);
    expect(find.byType(ChatScreen), findsOneWidget);
  });

  testWidgets('Voice bars follow the level, and stand still at full height under Reduce Motion', (tester) async {
    double tallest() => tester.getSize(find.descendant(of: find.byType(VoiceBars), matching: find.byType(AnimatedContainer)).at(2)).height;
    final h = await _pump(tester, 'Talk');
    h.setVoiceLevels(0, 0);
    // FakeHost delivers topic events in a microtask: one frame to rebuild,
    // then the bars ease down.
    await tester.pump();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    expect(tallest(), closeTo(96 * 0.35, 0.5));

    tester.platformDispatcher.accessibilityFeaturesTestValue = const FakeAccessibilityFeatures(disableAnimations: true);
    addTearDown(tester.platformDispatcher.clearAccessibilityFeaturesTestValue);
    await tester.pump();
    expect(tallest(), 96);
  });

  test('splitTail', () {
    expect(splitTail('a b c d', tailWords: 2), ('a b ', 'c d'));
    expect(splitTail('a b', at: 2), ('a ', 'b'));
    expect(splitTail('a', tailWords: 2), ('', 'a'));
  });
}
