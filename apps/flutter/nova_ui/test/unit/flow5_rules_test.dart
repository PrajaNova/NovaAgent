import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';
import 'package:nova_ui/src/screens/flow5/rule_text.dart' show ruleName;

List<String> _methods(FakeHost h) => [for (final (m, _) in h.calls) m];
JsonMap _args(FakeHost h, String method) => h.calls.lastWhere((c) => c.$1 == method).$2;

Future<FakeHost> _pump(WidgetTester tester, String route, {void Function(FakeHost h)? setup}) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final host = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(host);
  setup?.call(host);
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route));
  await tester.pumpAndSettle();
  addTearDown(host.dispose);
  return host;
}

Future<void> _tap(WidgetTester tester, Finder f) async {
  await tester.ensureVisible(f);
  await tester.pumpAndSettle();
  await tester.tap(f);
  await tester.pumpAndSettle();
}

class _NoContactsPermHost extends FakeHost {
  _NoContactsPermHost() : super(live: false);

  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async {
    if (method == 'perm.status') return const {'microphone': true, 'showNotifications': true};
    return super.invoke(method, args);
  }
}

void main() {
  testWidgets('Scheduled lists rules, flips one and opens its history', (tester) async {
    final h = await _pump(tester, 'Scheduled');
    expect(find.text('Coming up'), findsOneWidget);
    expect(find.text('Paused'), findsOneWidget);
    expect(find.text('Morning briefing'), findsOneWidget);
    expect(find.text('Weekdays at 07:00'), findsOneWidget);
    expect(find.text('Next: Tomorrow at 07:00'), findsOneWidget);
    expect(find.text('Next: Today at 22:00'), findsOneWidget);
    expect(find.text('Paused. Turn it on to run again.'), findsOneWidget);
    expect(find.text('Or just ask in chat'), findsOneWidget);

    await _tap(tester, find.bySemanticsLabel('Morning briefing'));
    expect(_args(h, 'rules.setEnabled'), {'id': 1, 'enabled': false});

    await _tap(tester, find.text('Goodnight text to Mom'));
    expect(find.text('All rules'), findsOneWidget);
    expect(find.text('Runs'), findsOneWidget);
    expect(find.text('Told you'), findsOneWidget);
    expect(find.text('Problems'), findsOneWidget);
    expect(find.text('Sent'), findsNWidgets(2));
    expect(find.text('Not sent'), findsOneWidget);
  });

  testWidgets('Scheduled shows exact-alarm banner and Waiting card', (tester) async {
    final waitingAt = DateTime(2026, 12, 24, 18, 0).millisecondsSinceEpoch;
    final h = await _pump(tester, 'Scheduled', setup: (h) {
      h.exactAlarmsAllowed = false;
      h.setRules([
        {
          'id': 2,
          'name': 'Goodnight text to Mom',
          'request': '',
          'time': '22:00',
          'days': 'daily',
          'enabled': true,
          'trigger': 'time',
          'contact': 'Mom',
          'app': 'whatsapp',
          'action': 'send_text',
          'text': 'Goodnight Mom',
          'deliver': 'notify',
          'mode': 'ask_me',
          'nextRunMs': DateTime(2026, 12, 24, 22, 0).millisecondsSinceEpoch,
        },
      ]);
      h.setRuleRuns(2, [
        {'atMs': waitingAt, 'status': 'Waiting', 'label': 'Waiting for your tap', 'text': 'Goodnight Mom', 'canSend': true},
      ]);
    });
    expect(find.text('Rules may run a few minutes late'), findsOneWidget);
    await _tap(tester, find.text('Allow'));
    expect(_methods(h), contains('rules.openExactAlarms'));

    expect(find.text('Waiting for you'), findsOneWidget);
    expect(find.text('Send Mom this on WhatsApp?'), findsOneWidget);
    await _tap(tester, find.text('Send once'));
    expect(_args(h, 'rules.sendWaiting'), {'id': 2, 'atMs': waitingAt, 'text': 'Goodnight Mom'});
    await tester.pump(const Duration(seconds: 5));
    expect(find.text('Waiting for you'), findsNothing);
  });

  testWidgets('Scheduled shows suggestions when there are no rules and adds one', (tester) async {
    final h = await _pump(tester, 'Scheduled', setup: (h) => h.setRules([]));
    expect(find.text('No rules yet'), findsOneWidget);
    expect(_methods(h), contains('rules.suggested'));
    expect(find.text('Ready-made rules'), findsOneWidget);
    expect(find.text('These only read and tell you. None of them sends anything.'), findsOneWidget);
    await _tap(tester, find.bySemanticsLabel('Add Evening catch-up'));
    final added = _args(h, 'rules.add');
    expect(added['name'], 'Evening catch-up');
    expect(added['request'], 'Sum up the messages I missed today');
    expect(added['time'], '21:00');
    expect(added['days'], 'daily');
    expect(added['action'], 'agent');
    expect(added['deliver'], 'notify');
    expect(find.bySemanticsLabel('Add Evening catch-up'), findsNothing);
  });

  testWidgets('RuleEditor sends the optional name; the list shows it', (tester) async {
    final h = await _pump(tester, 'RuleEditor');
    await tester.enterText(find.byType(EditableText).first, 'Night text');
    FocusManager.instance.primaryFocus?.unfocus();
    await tester.pumpAndSettle();
    await _tap(tester, find.text('Save rule'));
    expect(_args(h, 'rules.check')['name'], 'Night text');
    expect(_args(h, 'rules.add')['name'], 'Night text');
    expect(ruleName(const NovaTask(name: 'Night text', request: '', action: 'send_text', contact: 'Mom', text: 'Hi')), 'Night text');
    expect(ruleName(const NovaTask(request: '', action: 'send_text', contact: 'Mom', text: 'Hi')), 'Message Mom: “Hi”');
  });

  testWidgets('RuleEditor without a name sends none', (tester) async {
    final h = await _pump(tester, 'RuleEditor');
    await _tap(tester, find.text('Save rule'));
    expect(_args(h, 'rules.check').containsKey('name'), isFalse);
  });

  testWidgets('RuleEditor checks, then adds the rule', (tester) async {
    final h = await _pump(tester, 'RuleEditor');
    await _tap(tester, find.text('Save rule'));
    final check = _args(h, 'rules.check');
    expect(check['trigger'], 'time');
    expect(check['time'], '22:00');
    expect(check['days'], 'daily');
    expect(check['action'], 'send_text');
    expect(check['contact'], 'Mom');
    expect(check['text'], 'Goodnight Mom');
    expect(_methods(h), contains('rules.add'));
    expect(_args(h, 'rules.add')['enabled'], true);
  });

  testWidgets('RuleEditor shows the ask question and does not save', (tester) async {
    final h = await _pump(tester, 'RuleEditor');
    await _tap(tester, find.text('Do a task'));
    await _tap(tester, find.text('Save rule'));
    expect(find.text('What should I do each time?'), findsOneWidget);
    expect(_methods(h), isNot(contains('rules.add')));
  });

  testWidgets('Write a reply switches to a message rule with a note', (tester) async {
    final h = await _pump(tester, 'RuleEditor');
    await _tap(tester, find.text('Write a reply'));
    expect(find.text('From'), findsOneWidget);
    await tester.enterText(find.byType(EditableText).last, 'say I will call back');
    await _tap(tester, find.text('Save rule'));
    final check = _args(h, 'rules.check');
    expect(check['trigger'], 'message');
    expect(check['action'], 'write_reply');
    expect(check['note'], 'say I will call back');
    expect(check['contact'], 'Mom');
  });

  testWidgets('Editing a rule updates it, and Delete asks first', (tester) async {
    final h = await _pump(tester, 'RuleEditor', setup: (h) {
      h.previewArguments = const NovaTask(id: 2, request: '', time: '22:00', days: 'daily', action: 'send_text', contact: 'Mom', text: 'Goodnight Mom');
    });
    expect(find.text('Edit rule'), findsOneWidget);
    await _tap(tester, find.text('Delete rule'));
    expect(find.text('Delete this rule?'), findsOneWidget);
    await _tap(tester, find.text('Keep it'));
    expect(_methods(h), isNot(contains('rules.delete')));
    await _tap(tester, find.text('Delete rule'));
    await _tap(tester, find.text('Delete'));
    expect(_args(h, 'rules.delete'), {'id': 2});
  });

  testWidgets('Contact field asks for contacts access', (tester) async {
    final h = await _pump(tester, 'RuleEditor', setup: (h) => h.contactsNeedPermission = true);
    await _tap(tester, find.text('Allow contacts'));
    expect(_args(h, 'perm.request'), {'permission': 'contacts'});
  });

  testWidgets('Contact field hides Allow contacts when contacts key is absent', (tester) async {
    tester.view.physicalSize = const Size(390, 844) * 2;
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
    final h = _NoContactsPermHost()..contactsNeedPermission = true;
    NovaRoutes.byName('RuleEditor')!.preview?.call(h);
    addTearDown(h.dispose);
    await tester.pumpWidget(NovaApp(host: h, initialRoute: 'RuleEditor'));
    await tester.pumpAndSettle();
    expect(find.text('Allow contacts'), findsNothing);
    expect(find.text('Allow contacts in Settings to pick from your list.'), findsOneWidget);
  });

  testWidgets('RuleHistory runs now, filters, expands and sends a waiting run', (tester) async {
    final waitingAt = DateTime(2026, 12, 24, 7).millisecondsSinceEpoch;
    final h = await _pump(tester, 'RuleHistory', setup: (h) {
      h.setRuleRuns(2, [
        {'atMs': waitingAt, 'status': 'Waiting', 'label': 'Waiting for your tap', 'text': 'Goodnight Mom', 'canSend': true},
      ]);
    });
    expect(find.text('Each time it'), findsOneWidget);
    expect(find.text('Tells you'), findsOneWidget);
    expect(find.text('Answer goes to'), findsOneWidget);
    expect(find.text('On its own it can'), findsOneWidget);
    expect(find.text('Next run: Today at 22:00'), findsOneWidget);

    await _tap(tester, find.text('Run now'));
    expect(_args(h, 'rules.runNow'), {'id': 2});
    await tester.pump(const Duration(seconds: 5)); // the snackbar goes

    await _tap(tester, find.text('Yesterday'));
    expect(find.text('No runs yesterday.'), findsOneWidget);
    await _tap(tester, find.text('All'));

    await _tap(tester, find.text('Goodnight Mom'));
    await _tap(tester, find.text('Send once'));
    expect(_args(h, 'rules.sendWaiting'), {'id': 2, 'atMs': waitingAt, 'text': 'Goodnight Mom'});
    await tester.pump(const Duration(seconds: 5));
  });

  testWidgets('RuleHistory Delete rule confirms inline', (tester) async {
    final h = await _pump(tester, 'RuleHistory');
    await _tap(tester, find.text('Delete rule'));
    expect(find.text('Delete “Goodnight text to Mom”? Its history goes too.'), findsOneWidget);
    await _tap(tester, find.text('Keep it'));
    expect(_methods(h), isNot(contains('rules.delete')));
    await _tap(tester, find.text('Delete rule'));
    await _tap(tester, find.text('Delete'));
    expect(_args(h, 'rules.delete'), {'id': 2});
  });

  testWidgets('RuleHistory Edit schedule saves days and time', (tester) async {
    final h = await _pump(tester, 'RuleHistory');
    await _tap(tester, find.text('Edit schedule'));
    await _tap(tester, find.bySemanticsLabel('Sat').last);
    await _tap(tester, find.bySemanticsLabel('Sun').last);
    await _tap(tester, find.text('Save'));
    final t = _args(h, 'rules.update');
    expect(t['id'], 2);
    expect(t['days'], 'weekdays');
    expect(t['time'], '22:00');
  });

  testWidgets('RuleHistory without a rule id offers the list', (tester) async {
    await _pump(tester, 'RuleHistory', setup: (h) => h.previewArguments = null);
    expect(find.text('Pick a rule'), findsOneWidget);
  });

  testWidgets('RuleHistory keeps Failed for a non-send rule', (tester) async {
    final at = DateTime(2026, 12, 24, 7).millisecondsSinceEpoch;
    await _pump(tester, 'RuleHistory', setup: (h) {
      h.previewArguments = 1;
      h.setRuleRuns(1, [
        {'atMs': at, 'status': 'Failed', 'label': 'Failed', 'text': 'No network', 'canSend': false},
      ]);
    });
    expect(find.text('Problems'), findsOneWidget);
    expect(find.text('Failed'), findsOneWidget);
    expect(find.text('Not sent'), findsNothing);
  });
}
