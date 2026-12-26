import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow7/settings_parts.dart' show SettingsCard, SettingsItem;

import '../support/fonts.dart';

/// Pumps [route] on a FakeHost at phone (390x844) or desktop (1280x800) size.
Future<FakeHost> _pump(WidgetTester tester, String route, {bool phone = true}) async {
  tester.view.physicalSize = phone ? const Size(390, 844) : const Size(1280, 800);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final host = FakeHost(live: false);
  addTearDown(host.dispose);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pumpAndSettle();
  return host;
}

/// The pressable (button, switch) with this semantics label.
Finder _byLabel(String label) => find.byWidgetPredicate((w) => w is Pressable && w.semanticLabel == label);

List<(String, JsonMap)> _calls(FakeHost h, String method) => [for (final c in h.calls) if (c.$1 == method) c];

/// A [FakeHost] whose `perm.status` returns an exact platform map (omitted keys stay absent).
class _PermMapHost extends FakeHost {
  _PermMapHost(this.status) : super(live: false);
  final JsonMap status;

  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async {
    if (method == 'perm.status') return status;
    return super.invoke(method, args);
  }

  @override
  Stream<Object?> watchTopic(String topic, [JsonMap args = const {}]) {
    if (topic == 'perm.status') return Stream.value(status);
    return super.watchTopic(topic, args);
  }
}

void main() {
  setUpAll(loadNovaFonts);

  testWidgets('Settings (phone): the voice bubble switch saves the setting', (tester) async {
    final host = await _pump(tester, 'Settings');
    expect(find.text('LFM3 1.7B · CPU'), findsOneWidget);
    await tester.tap(_byLabel('Voice bubble'));
    await tester.pumpAndSettle();
    final set = _calls(host, 'settings.set').last.$2;
    expect(set['key'], 'voiceBubble');
    expect(set['value'], false);
  });

  testWidgets('Settings (phone): rows open their screens', (tester) async {
    await _pump(tester, 'Settings');
    await tester.tap(find.text('Always allowed'));
    await tester.pumpAndSettle();
    expect(find.text('Reply on WhatsApp'), findsOneWidget);
  });

  testWidgets('Settings (desktop): GPU sets the active model options; sections switch', (tester) async {
    final host = await _pump(tester, 'Settings', phone: false);
    await tester.tap(find.text('GPU'));
    await tester.pumpAndSettle();
    final set = _calls(host, 'models.options.set').single.$2;
    expect(set['id'], 'lfm3_1_7b');
    expect(set['cpu'], false);
    expect(find.textContaining('Galaxy S22'), findsOneWidget);

    await tester.tap(find.text('Permissions'));
    await tester.pumpAndSettle();
    expect(find.text('Text to Mom'), findsOneWidget);

    await tester.tap(find.text('About'));
    await tester.pumpAndSettle();
    expect(find.text('0.1.0 (Example data)'), findsOneWidget);
    await tester.tap(_byLabel('View open-source licences'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'app.licenses'), hasLength(1));
    expect(find.text('llama.cpp'), findsOneWidget);
  });

  testWidgets('Always allowed: Remove and Remove all call allowList.remove; then the empty state', (tester) async {
    final host = await _pump(tester, 'AlwaysAllowed');
    await tester.tap(_byLabel('Remove Text to Mom'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'allowList.remove').single.$2['key'], 'sms:Mom');
    expect(find.text('Text to Mom'), findsNothing);
    await tester.pump(const Duration(seconds: 5));

    await tester.tap(find.text('Remove all'));
    await tester.pumpAndSettle();
    await tester.tap(_byLabel('Remove all').last);
    await tester.pumpAndSettle();
    expect(_calls(host, 'allowList.remove'), hasLength(3));
    expect(find.text('Nothing is always allowed'), findsOneWidget);
  });

  testWidgets('Phone controls: a switch and Shizuku Set up call perm.request', (tester) async {
    final host = await _pump(tester, 'PhoneControls');
    await tester.tap(_byLabel('Calendar'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'perm.request').single.$2['permission'], 'calendar');
    await tester.pump(const Duration(seconds: 5));
    await tester.tap(_byLabel('Set up Shizuku'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'perm.request').last.$2['permission'], 'shizuku');
  });

  testWidgets('Phone controls: hides omitted keys (iOS-style status)', (tester) async {
    tester.view.physicalSize = const Size(390, 844);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    final host = _PermMapHost({'contacts': true, 'microphone': false, 'showNotifications': false});
    addTearDown(host.dispose);
    await tester.pumpWidget(NovaApp(host: host, initialRoute: 'PhoneControls'));
    await tester.pumpAndSettle();

    expect(find.text('Notifications'), findsOneWidget);
    expect(find.text('Contacts'), findsOneWidget);
    expect(find.text('Microphone'), findsOneWidget);
    expect(find.text('Screen control'), findsNothing);
    expect(find.text('Files'), findsNothing);
    expect(find.text('Calendar'), findsNothing);
    expect(find.text('Shizuku'), findsNothing);
    expect(find.text('System toggles'), findsNothing);

    await tester.tap(_byLabel('Notifications'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'perm.request').single.$2['permission'], 'showNotifications');
  });

  testWidgets('Skills: chips filter skills.list; a row shows its tools', (tester) async {
    final host = await _pump(tester, 'Skills');
    expect(_calls(host, 'skills.list'), hasLength(1));
    expect(find.text('Use in a chat'), findsOneWidget);
    expect(find.text('Found by NovaAgent'), findsOneWidget);
    expect(find.text('All 20'), findsOneWidget);
    await tester.scrollUntilVisible(find.text('Files'), 200, scrollable: find.byType(Scrollable).first);
    await tester.tap(find.text('Files'));
    await tester.pumpAndSettle();
    await tester.scrollUntilVisible(find.text('Find my file'), 200, scrollable: find.byType(Scrollable).first);
    expect(find.text('Find my file'), findsOneWidget);
    expect(find.text('Bedtime'), findsNothing);
    // Picked skill Summarize uses `files` tool, but must not appear under Found by NovaAgent.
    final foundCard = find.ancestor(of: find.text('Find my file'), matching: find.byType(SettingsCard));
    expect(find.descendant(of: foundCard, matching: find.text('Summarize')), findsNothing);
    await tester.tap(find.text('Find my file'));
    await tester.pumpAndSettle();
    expect(find.text('files.search'), findsOneWidget);
  });

  testWidgets('Skills: Use in a chat shows 8 rows and sheet calls chat.setSkill', (tester) async {
    final host = await _pump(tester, 'Skills');
    expect(find.text('Use in a chat'), findsOneWidget);
    expect(find.text('Pick one and it stays on for that chat.'), findsOneWidget);
    final pickedCard = find.ancestor(of: find.text('Plan my day'), matching: find.byType(SettingsCard)).first;
    expect(find.descendant(of: pickedCard, matching: find.byType(SettingsItem)), findsNWidgets(8));

    await tester.tap(find.text('Plan my day'));
    await tester.pumpAndSettle();
    final sheet = find.byType(NovaSheetSurface);
    expect(find.descendant(of: sheet, matching: find.text('Uses')), findsOneWidget);
    expect(find.descendant(of: sheet, matching: find.text('Calendar')), findsOneWidget);
    expect(find.descendant(of: sheet, matching: find.text('Notes')), findsOneWidget);
    expect(find.descendant(of: sheet, matching: find.text('Time')), findsOneWidget);
    expect(find.descendant(of: sheet, matching: find.text('Reminders')), findsOneWidget);
    expect(find.descendant(of: sheet, matching: find.text('Stays on for this chat until you tap ✕ on it.')), findsOneWidget);

    await tester.tap(find.text('Use in this chat'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'chat.setSkill').single.$2, {'skillId': 'plan_my_day'});
    expect(find.bySemanticsLabel('Stop using Plan my day'), findsOneWidget);
  });

  testWidgets('Voice: preview, speed and Hey Nova (needs download)', (tester) async {
    final host = await _pump(tester, 'VoiceSettings');
    await tester.tap(_byLabel('Preview this voice'));
    await tester.pump();
    expect(_calls(host, 'voice.previewVoice'), hasLength(1));

    await tester.tap(find.text('Faster'));
    await tester.pumpAndSettle();
    final speed = _calls(host, 'settings.set').last.$2;
    expect(speed['key'], 'voiceSpeed');
    expect(speed['value'], 1.15);

    await tester.scrollUntilVisible(_byLabel('Hey Nova wake word'), 200, scrollable: find.byType(Scrollable).first);
    await tester.tap(_byLabel('Hey Nova wake word'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'voice.setWakeWord').single.$2['enabled'], true);
    expect(find.textContaining('Getting the wake word model ready'), findsOneWidget);
    expect(find.text('Wake word'), findsOneWidget);
  });

  testWidgets('Voice: deleting the pack asks first, then calls voice.pack.delete', (tester) async {
    final host = await _pump(tester, 'VoiceSettings');
    await tester.tap(find.text('Delete voice pack'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete'));
    await tester.pumpAndSettle();
    expect(_calls(host, 'voice.pack.delete'), hasLength(1));
    expect(_byLabel('Download the voice pack'), findsOneWidget);
  });
}
