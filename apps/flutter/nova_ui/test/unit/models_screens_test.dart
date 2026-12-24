import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow7/models/model_format.dart';

Future<FakeHost> _pump(WidgetTester tester, String route, {Size size = const Size(390, 844)}) async {
  tester.view.physicalSize = size * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  final host = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(host);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 300));
  addTearDown(host.dispose);
  return host;
}

Iterable<String> _methods(FakeHost h) => h.calls.map((c) => c.$1);

void main() {
  testWidgets('Models lists the canvas groups and filters by search', (tester) async {
    final host = await _pump(tester, 'ModelSettings');
    expect(find.text('On this device'), findsOneWidget);
    expect(find.text('Ready to download'), findsOneWidget);
    expect(find.text('Default · 1.0 GB · CPU'), findsOneWidget);
    expect(find.text('2.6 GB · needs more memory'), findsOneWidget);
    await tester.enterText(find.byType(EditableText), 'qwen');
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('LFM3 1.7B'), findsNothing);
    expect(find.text('Qwen3.5 2B'), findsOneWidget);
    final search = host.calls.lastWhere((c) => c.$1 == 'hf.search');
    expect(search.$2['text'], 'qwen');
    expect(find.text('On Hugging Face'), findsOneWidget);
    expect(find.text('Qwen3.5 2B (Example)'), findsOneWidget);
    await tester.enterText(find.byType(EditableText), 'zzz');
    await tester.pump(const Duration(milliseconds: 500));
    expect(find.text('No model matches “zzz”.'), findsOneWidget);
  });

  testWidgets('a Hugging Face file is chosen, added and opened', (tester) async {
    final host = await _pump(tester, 'ModelSettings');
    await tester.enterText(find.byType(EditableText), 'lfm3');
    await tester.pump(const Duration(milliseconds: 500));
    await tester.ensureVisible(find.text('LFM3 1.7B (Example)'));
    await tester.tap(find.text('LFM3 1.7B (Example)'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('LFM3-1.7B-Q8_0.gguf'));
    await tester.pumpAndSettle();
    expect(host.calls.where((c) => c.$1 == 'hf.chooseFile').single.$2, {'id': 'LiquidAI/LFM3-1.7B-GGUF', 'fileName': 'LFM3-1.7B-Q8_0.gguf'});
    final add = host.calls.lastWhere((c) => c.$1 == 'models.add').$2;
    expect(add['url'], 'https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q8_0.gguf');
    expect(find.text('Download to this phone'), findsOneWidget);
  });

  testWidgets('the HF token is sent and never shown', (tester) async {
    final host = await _pump(tester, 'ModelSettings');
    await tester.enterText(find.byType(EditableText), 'qw');
    await tester.pump(const Duration(milliseconds: 500));
    await tester.ensureVisible(find.text('Add token'));
    await tester.tap(find.text('Add token'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(EditableText).last, 'hf_secret');
    await tester.tap(find.text('Save'));
    await tester.pumpAndSettle();
    expect(host.calls.lastWhere((c) => c.$1 == 'hfToken.set').$2, {'token': 'hf_secret'});
    expect(find.text('hf_secret'), findsNothing);
    expect(find.text('Saved on this device'), findsOneWidget);
  });

  testWidgets('a too-big download shows the prompt and confirms', (tester) async {
    final host = await _pump(tester, 'ModelSettings');
    await tester.tap(find.text('Qwen3.5 4B'));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('Download'));
    await tester.tap(find.text('Download'));
    await tester.pumpAndSettle();
    expect(find.text('Qwen3.5 4B may not fit in memory'), findsOneWidget);
    await tester.tap(find.text('Download anyway'));
    await tester.pumpAndSettle();
    expect(_methods(host), containsAllInOrder(['models.download', 'models.confirmPrompt']));
    expect(find.text('Downloading'), findsOneWidget);
    await tester.ensureVisible(find.text('Cancel'));
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(host.calls.last.$1, 'models.cancel');
  });

  testWidgets('Model details: GPU warning, options, memory check, remove', (tester) async {
    final host = await _pump(tester, 'ModelDetail');
    expect(find.text('In use · default · 1.0 GB on this device'), findsOneWidget);
    expect(find.text('Best answers on most phones.'), findsOneWidget);
    await tester.tap(find.text('GPU'));
    await tester.pump();
    expect(find.text('Faster to read, but on some phones, such as the Galaxy S22, answers get worse.'), findsOneWidget);
    var set = host.calls.lastWhere((c) => c.$1 == 'models.options.set').$2;
    expect(set['cpu'], false);
    expect(set['id'], kDefaultModelId);

    await tester.tap(find.text('4,096'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('32,768 tokens'));
    await tester.pumpAndSettle();
    set = host.calls.lastWhere((c) => c.$1 == 'models.options.set').$2;
    expect(set['contextTokens'], 32768);
    expect(host.calls.lastWhere((c) => c.$1 == 'models.memoryCheck').$2['contextTokens'], 32768);
    expect(find.textContaining('may not fit on this phone'), findsOneWidget);

    await tester.ensureVisible(find.text('Off'));
    await tester.tap(find.text('Off'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('1,024 tokens'));
    await tester.pumpAndSettle();
    expect(host.calls.lastWhere((c) => c.$1 == 'models.options.set').$2['thinkingTokens'], 1024);

    await tester.ensureVisible(find.text('Remove'));
    await tester.tap(find.text('Remove'));
    await tester.pumpAndSettle();
    expect(find.text('Remove LFM3 1.7B?'), findsOneWidget);
    await tester.tap(find.text('Remove').last);
    await tester.pumpAndSettle();
    expect(host.calls.last.$1, 'models.delete');
    expect(host.calls.last.$2, {'id': kDefaultModelId});
  });

  testWidgets('custom models: edit name and token, remove through the prompt', (tester) async {
    final host = await _pump(tester, 'AddModelLink');
    await tester.enterText(find.byType(EditableText).first, 'ftp://bad');
    await tester.tap(find.text('Add'));
    await tester.pumpAndSettle();
    expect(find.text('That link is not a .gguf file. Check it and try again.'), findsOneWidget);
    await tester.enterText(find.byType(EditableText).first, 'https://example.invalid/mine.gguf');
    await tester.enterText(find.byType(EditableText).last, 'Mine');
    await tester.tap(find.text('Add'));
    await tester.pumpAndSettle();
    final add = host.calls.lastWhere((c) => c.$1 == 'models.add').$2;
    expect(add, {'url': 'https://example.invalid/mine.gguf', 'name': 'Mine'});
    expect(find.text('Models'), findsOneWidget);

    await tester.tap(find.text('Mine'));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('Edit'));
    await tester.tap(find.text('Edit'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(EditableText).first, 'Renamed');
    await tester.enterText(find.byType(EditableText).last, 'hf_tok');
    await tester.tap(find.text('Save'));
    await tester.pumpAndSettle();
    final edit = host.calls.lastWhere((c) => c.$1 == 'models.edit').$2;
    expect(edit['name'], 'Renamed');
    expect(edit['token'], {'set': 'hf_tok'});

    await tester.ensureVisible(find.text('Remove'));
    await tester.tap(find.text('Remove'));
    await tester.pumpAndSettle();
    expect(find.text('Remove Renamed?'), findsOneWidget);
    await tester.tap(find.text('Remove').last);
    await tester.pumpAndSettle();
    expect(_methods(host), containsAllInOrder(['models.remove', 'models.confirmRemove']));
    expect(find.text('Renamed'), findsNothing);
  });

  testWidgets('Hosted model: connect sends the key once, never prefills it, disconnect', (tester) async {
    final host = FakeHost(live: false);
    addTearDown(host.dispose);
    tester.view.physicalSize = const Size(780, 1688);
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(NovaApp(host: host, initialRoute: 'HostedModel'));
    await tester.pumpAndSettle();
    expect(find.text('Off by default.'), findsOneWidget);
    await tester.ensureVisible(find.text('Test and connect'));
    await tester.tap(find.text('Test and connect'));
    await tester.pump();
    expect(find.text('Paste your Anthropic API key.'), findsOneWidget);
    await tester.enterText(find.byType(EditableText), 'sk-ant-secret');
    await tester.ensureVisible(find.text('Test and connect'));
    await tester.tap(find.text('Test and connect'));
    await tester.pumpAndSettle();
    expect(host.calls.lastWhere((c) => c.$1 == 'hosted.save').$2,
        {'url': kClaudeUrl, 'model': kClaudeModel, 'apiKey': 'sk-ant-secret'});
    expect(find.text('Connected'), findsOneWidget);
    await tester.tap(find.text('Change key'));
    await tester.pumpAndSettle();
    expect(find.text('sk-ant-secret'), findsNothing);
    final field = tester.widget<EditableText>(find.byType(EditableText));
    expect(field.controller.text, isEmpty);
    await tester.ensureVisible(find.text('Cancel'));
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    await tester.tap(find.byType(NovaSwitch));
    await tester.pump();
    expect(host.calls.lastWhere((c) => c.$1 == 'settings.set').$2, {'key': kHostedTypedChatsKey, 'value': true});
    await tester.ensureVisible(find.text('Disconnect').last);
    await tester.tap(find.text('Disconnect').last);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Disconnect').last);
    await tester.pumpAndSettle();
    expect(_methods(host), contains('hosted.remove'));
    expect(find.text('Test and connect'), findsOneWidget);
  });
}
