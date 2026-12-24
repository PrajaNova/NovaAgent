import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

import '../support/fonts.dart';

/// A FakeHost in the first-run state of [route]'s preview.
FakeHost _host(String route) {
  final h = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(h);
  return h;
}

Future<void> _open(WidgetTester tester, FakeHost host, {String? route}) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await _settle(tester);
}

Future<void> _settle(WidgetTester tester) async {
  for (var i = 0; i < 6; i++) {
    await tester.pump(const Duration(milliseconds: 120));
  }
}

List<String> _methods(FakeHost h) => [for (final (m, _) in h.calls) m];
JsonMap _args(FakeHost h, String method) => h.calls.lastWhere((c) => c.$1 == method).$2;

void main() {
  setUpAll(loadNovaFonts);

  testWidgets('boot opens Welcome while onboarding is not done; Get started opens Choose a model', (tester) async {
    final host = _host('Welcome');
    await _open(tester, host);
    expect(_methods(host), contains('app.bootstrap'));
    expect(find.text('An assistant that lives on your device.'), findsOneWidget);
    await tester.tap(find.text('Get started'));
    await _settle(tester);
    expect(find.text('Pick a brain'), findsOneWidget);
  });

  testWidgets('Choose a model: pick, GPU, Download checks memory, sets the options, uses and downloads', (tester) async {
    final host = _host('ChooseModel');
    await _open(tester, host, route: 'ChooseModel');
    expect(find.text('Download 1.0 GB'), findsOneWidget);
    await tester.tap(find.text('Qwen3.5 2B'));
    await tester.pump();
    expect(find.text('Download 1.2 GB'), findsOneWidget);
    await tester.tap(find.text('GPU'));
    await tester.pump();
    expect(find.textContaining('the GPU gives worse answers'), findsOneWidget);
    await tester.tap(find.text('Download 1.2 GB'));
    await _settle(tester);
    expect(_args(host, 'models.memoryCheck')['id'], 'qwen3_5_2b');
    expect(_args(host, 'models.options.set')['cpu'], false);
    expect(_args(host, 'models.use')['id'], 'qwen3_5_2b');
    expect(_args(host, 'models.download')['id'], 'qwen3_5_2b');
    expect(find.text('Getting your brain ready'), findsOneWidget);
    expect(find.textContaining('Qwen3.5 2B is downloading'), findsOneWidget);
  });

  testWidgets('Not enough memory: Use LFM3 1.7B instead downloads the default', (tester) async {
    final host = _host('LowMemory');
    await _open(tester, host, route: 'LowMemory');
    expect(find.text('Qwen3.5 4B needs more memory'), findsOneWidget);
    expect(_methods(host), isNot(contains('models.download')));
    host.memoryCheckResult = null;
    await tester.tap(find.text('Use LFM3 1.7B instead'));
    await _settle(tester);
    expect(_args(host, 'models.download')['id'], 'lfm3_1_7b');
    expect(find.text('Getting your brain ready'), findsOneWidget);
  });

  testWidgets('Downloading: Pause cancels; a mobile-data prompt asks and confirms', (tester) async {
    final host = _host('Download');
    await _open(tester, host, route: 'Download');
    expect(find.text('412 MB of 1.0 GB'), findsOneWidget);
    await tester.tap(find.text('Pause'));
    await _settle(tester);
    expect(_args(host, 'models.cancel')['id'], 'lfm3_1_7b');

    host.setModelPrompt({'kind': 'MeteredWarning', 'id': 'lfm3_1_7b'});
    await _settle(tester);
    expect(find.text('Download on mobile data?'), findsOneWidget);
    await tester.tap(find.text('Download').last);
    await _settle(tester);
    expect(_methods(host), contains('models.confirmPrompt'));

    await tester.tap(find.text('Continue to voice setup'));
    await _settle(tester);
    expect(find.text('Talk to NovaAgent'), findsOneWidget);
  });

  testWidgets('Voice setup: Add voice pack downloads it, finishes onboarding and opens Home', (tester) async {
    final host = _host('VoiceSetup');
    await _open(tester, host, route: 'VoiceSetup');
    await tester.tap(find.text('Add voice pack'));
    await _settle(tester);
    expect(_methods(host), containsAllInOrder(['voice.pack.download', 'app.finishOnboarding']));
    expect(find.text('How can I help?'), findsOneWidget);
  });

  testWidgets('Voice setup: Not now finishes onboarding without the pack', (tester) async {
    final host = _host('VoiceSetup');
    await _open(tester, host, route: 'VoiceSetup');
    await tester.tap(find.text('Not now'));
    await _settle(tester);
    expect(_methods(host), contains('app.finishOnboarding'));
    expect(_methods(host), isNot(contains('voice.pack.download')));
    expect(find.text('How can I help?'), findsOneWidget);
  });
}
