import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow4/activity_screen.dart';
import 'package:nova_ui/src/screens/flow4/screen_control_screen.dart';

Future<FakeHost> _open(WidgetTester tester, String route, {void Function(FakeHost h)? setup}) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final host = FakeHost(live: false);
  (setup ?? NovaRoutes.byName(route)?.preview)?.call(host);
  addTearDown(host.dispose);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 300));
  return host;
}

bool _called(FakeHost h, String method, [Map<String, Object?>? args]) => h.calls.any((c) =>
    c.$1 == method && (args == null || args.entries.every((e) => c.$2[e.key] == e.value)));

void main() {
  testWidgets('ScreenControlOn opens accessibility settings', (tester) async {
    final host = await _open(tester, 'ScreenControlOn');
    await tester.ensureVisible(find.text('Open accessibility settings'));
    await tester.tap(find.text('Open accessibility settings'));
    await tester.pump();
    expect(_called(host, 'perm.openSettings', {'page': 'accessibility'}), isTrue);
  });

  testWidgets('ScreenControlOn Not now dismisses the prompt', (tester) async {
    final host = await _open(tester, 'ScreenControlOn');
    await tester.ensureVisible(find.text('Not now'));
    await tester.tap(find.text('Not now'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(_called(host, 'app.dismissScreenControlPrompt'), isTrue);
  });

  testWidgets('startup check opens the screen control prompt', (tester) async {
    final host = await _open(tester, 'Activity', setup: (h) => h.showScreenControlPrompt = true);
    final ctx = tester.element(find.text('Activity').first);
    showScreenControlPromptIfNeeded(ctx);
    await tester.pump();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(_called(host, 'app.startupCheck'), isTrue);
    expect(find.text('Let NovaAgent use other apps'), findsOneWidget);
  });

  testWidgets('boot onto Main opens the screen control prompt once, at full strength', (tester) async {
    resetStartupPrompt();
    tester.view.physicalSize = const Size(390, 844) * 2;
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    final host = FakeHost(live: false)..showScreenControlPrompt = true;
    addTearDown(host.dispose);
    await tester.pumpWidget(NovaApp(host: host));
    for (var i = 0; i < 5; i++) {
      await tester.pump(const Duration(milliseconds: 300));
    }
    expect(host.calls.where((c) => c.$1 == 'app.startupCheck').length, 1);
    expect(find.text('Let NovaAgent use other apps'), findsOneWidget);
    // Nothing left mid-fade: the prompt's route is done and fully opaque,
    // and Home under it is no longer painted.
    final title = tester.element(find.text('Let NovaAgent use other apps'));
    expect(ModalRoute.of(title)!.animation!.status, AnimationStatus.completed);
    for (final e in find.ancestor(of: find.text('Let NovaAgent use other apps'), matching: find.byType(FadeTransition)).evaluate()) {
      expect((e.widget as FadeTransition).opacity.value, 1.0);
    }
    expect(find.byType(HomeScreen), findsNothing);
    expect(find.byType(HomeScreen, skipOffstage: false), findsOneWidget);
    // A second boot in the same process doesn't ask again.
    await tester.pumpWidget(const SizedBox());
    await tester.pumpWidget(NovaApp(host: host));
    for (var i = 0; i < 5; i++) {
      await tester.pump(const Duration(milliseconds: 300));
    }
    expect(host.calls.where((c) => c.$1 == 'app.startupCheck').length, 1);
  });

  testWidgets('boot onto Welcome does not ask for screen control', (tester) async {
    resetStartupPrompt();
    tester.view.physicalSize = const Size(390, 844) * 2;
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    final host = FakeHost(live: false)
      ..showScreenControlPrompt = true
      ..startFirstRun();
    addTearDown(host.dispose);
    await tester.pumpWidget(NovaApp(host: host));
    for (var i = 0; i < 5; i++) {
      await tester.pump(const Duration(milliseconds: 300));
    }
    expect(_called(host, 'app.startupCheck'), isFalse);
  });

  testWidgets('TaskRunning Stop calls screen.stop', (tester) async {
    final host = await _open(tester, 'TaskRunning');
    expect(find.text('Picking the 8 pm table…'), findsOneWidget);
    expect(find.text('Screen control · step 3'), findsOneWidget);
    await tester.tap(find.text('Stop'));
    await tester.pump();
    expect(_called(host, 'screen.stop'), isTrue);
  });

  testWidgets('HandBack Continue resumes and Stop stops', (tester) async {
    final host = await _open(tester, 'HandBack');
    expect(find.text('Screen control paused'), findsOneWidget);
    expect(find.text('Your turn: sign in'), findsOneWidget);
    await tester.tap(find.text('Continue'));
    await tester.pump();
    expect(_called(host, 'screen.resume', {'continue': true}), isTrue);
    // Resumed: back to the running bar.
    expect(find.text('Stop'), findsOneWidget);
    await tester.tap(find.text('Stop'));
    await tester.pump();
    expect(_called(host, 'screen.stop'), isTrue);
  });

  testWidgets('HandBack Stop task calls screen.resume with continue false', (tester) async {
    final host = await _open(tester, 'HandBack');
    expect(find.text('Your turn: sign in'), findsOneWidget);
    await tester.tap(find.text('Stop task'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(_called(host, 'screen.resume', {'continue': false}), isTrue);
    expect((await host.screenState()).task, isNull);
    expect(find.byType(ActivityScreen), findsOneWidget);
  });

  testWidgets('TaskRunning switches to HandBack when screen.state pauses', (tester) async {
    final host = await _open(tester, 'TaskRunning');
    expect(find.text('Picking the 8 pm table…'), findsOneWidget);
    host.setScreenTask({
      'label': 'Picking the 8 pm table…',
      'step': 3,
      'handBack': {
        'reason': 'Code',
        'title': 'Your turn: enter the code',
        'message': 'This app wants a code. NovaAgent never types passwords, codes or card numbers. '
            'Enter it yourself, then tap Continue.',
      },
    });
    await tester.pump();
    expect(find.text('Screen control paused'), findsOneWidget);
    expect(find.text('Your turn: enter the code'), findsOneWidget);
    await tester.tap(find.text('Continue'));
    await tester.pump();
    expect(_called(host, 'screen.resume', {'continue': true}), isTrue);
    expect(find.text('Picking the 8 pm table…'), findsOneWidget);
    expect(find.text('Your turn: enter the code'), findsNothing);
    // Ending the task shows the empty state.
    host.setScreenTask(null);
    await tester.pump();
    expect(find.text('No task in another app'), findsOneWidget);
  });

  test('FakeHost screen.resume throws notPaused when nothing is paused', () async {
    final host = FakeHost(live: false);
    addTearDown(host.dispose);
    await expectLater(
      host.screenResume(go: true),
      throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'notPaused')),
    );
    host.setScreenTask({'label': 'Working', 'step': 1});
    await expectLater(
      host.screenResume(go: false),
      throwsA(isA<PlatformException>().having((e) => e.code, 'code', 'notPaused')),
    );
    host.setScreenTask({
      'label': 'Signing in',
      'step': 2,
      'handBack': {'reason': 'SignIn', 'title': 'Your turn: sign in', 'message': 'Sign in yourself.'},
    });
    expect(await host.screenResume(go: true), isTrue);
    expect((await host.screenState()).handBack, isNull);
    expect((await host.screenState()).task, 'Signing in');
  });

  testWidgets('no task shows the empty state', (tester) async {
    await _open(tester, 'TaskRunning', setup: (_) {});
    expect(find.text('No task in another app'), findsOneWidget);
  });

  testWidgets('Activity lists runs; a turn opens its chat', (tester) async {
    final host = await _open(tester, 'Activity');
    expect(find.text('Goodnight text to Mom'), findsOneWidget);
    expect(find.text('Yesterday, 22:00 · Scheduled rule'), findsOneWidget);
    expect(find.text('Stopped'), findsOneWidget);
    await tester.tap(find.text('Set a timer'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(_called(host, 'chat.open', {'chatId': 'c1'}), isTrue);
  });

  testWidgets('Activity: a rule opens its history', (tester) async {
    await _open(tester, 'Activity');
    await tester.tap(find.text('Goodnight text to Mom'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text('Set a timer'), findsNothing);
    expect(find.text('Goodnight text to Mom'), findsOneWidget);
    expect(find.text('Total runs'), findsOneWidget);
  });

  testWidgets('Activity pages with before', (tester) async {
    tester.view.physicalSize = const Size(390, 844) * 2;
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
    final host = FakeHost(live: false);
    addTearDown(host.dispose);
    await tester.pumpWidget(NovaHostScope(
      host: host,
      child: const Directionality(textDirection: TextDirection.ltr, child: ActivityScreen(pageSize: 2)),
    ));
    await tester.pump();
    await tester.pump();
    await tester.pump();
    final lists = host.calls.where((c) => c.$1 == 'activity.list').toList();
    expect(lists.length, greaterThanOrEqualTo(2));
    expect(lists[1].$2['before'], host.activity[1]['atMs']);
    expect(find.text('Set a timer'), findsOneWidget);
  });

  testWidgets('Activity error shows Try again', (tester) async {
    tester.view.physicalSize = const Size(390, 844) * 2;
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    final host = _FailingHost();
    addTearDown(host.dispose);
    await tester.pumpWidget(NovaHostScope(
      host: host,
      child: const Directionality(textDirection: TextDirection.ltr, child: ActivityScreen()),
    ));
    await tester.pump();
    await tester.pump();
    expect(find.text('Activity could not load.'), findsOneWidget);
    expect(find.text('Try again'), findsOneWidget);
  });
}

class _FailingHost extends FakeHost {
  _FailingHost() : super(live: false);
  @override
  Future<Object?> invoke(String method, [Map<String, Object?> args = const {}]) {
    if (method == 'activity.list') return Future.error(StateError('offline'));
    return super.invoke(method, args);
  }
}
