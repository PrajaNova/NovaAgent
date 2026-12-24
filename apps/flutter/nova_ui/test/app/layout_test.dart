import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

const _keyboard = 320.0;
const _navBar = 24.0;

Future<FakeHost> _open(WidgetTester tester, String route, {double height = 844}) async {
  tester.view.physicalSize = Size(390, height);
  tester.view.devicePixelRatio = 1;
  tester.view.viewPadding = const FakeViewPadding(bottom: _navBar);
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final h = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(h);
  await tester.pumpWidget(NovaApp(host: h, initialRoute: route));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 700));
  return h;
}

Future<void> _showKeyboard(WidgetTester tester) async {
  tester.view.viewInsets = const FakeViewPadding(bottom: _keyboard);
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 300));
}

void main() {
  for (final route in ['Main', 'Chat']) {
    testWidgets('$route: the composer sits above the keyboard', (tester) async {
      await _open(tester, route);
      final before = tester.getRect(find.byType(Composer));
      expect(before.bottom, lessThanOrEqualTo(844 - _navBar));
      await _showKeyboard(tester);
      final rect = tester.getRect(find.byType(Composer));
      const keyboardTop = 844 - _keyboard;
      expect(rect.bottom, lessThanOrEqualTo(keyboardTop));
      // Right on the keyboard (Home has a footnote under it): the nav bar
      // inset is not added again.
      expect(rect.bottom, greaterThan(keyboardTop - 64));
      await tester.pumpWidget(const SizedBox());
    });
  }

  for (final route in ['Main', 'Chat']) {
    testWidgets('$route: the composer keeps focus while the keyboard opens', (tester) async {
      await _open(tester, route);
      await tester.tap(find.descendant(of: find.byType(Composer), matching: find.byType(EditableText)));
      await tester.pump();
      final field = find.descendant(of: find.byType(Composer), matching: find.byType(EditableText));
      final state = tester.state<EditableTextState>(field);
      expect(state.widget.focusNode.hasFocus, isTrue);
      expect(tester.testTextInput.isVisible, isTrue);
      // The keyboard rises in steps, as on a phone.
      for (final h in [80.0, 200.0, 300.0]) {
        tester.view.viewInsets = FakeViewPadding(bottom: h);
        await tester.pump();
      }
      await tester.pump(const Duration(milliseconds: 500));
      expect(tester.state<EditableTextState>(field), same(state), reason: 'the field was rebuilt from scratch');
      expect(state.widget.focusNode.hasFocus, isTrue);
      expect(tester.testTextInput.isVisible, isTrue);
      expect(tester.testTextInput.hasAnyClients, isTrue);
      await tester.enterText(field, 'hi');
      expect(find.text('hi'), findsOneWidget);
      // And closing it keeps the field too.
      tester.view.viewInsets = FakeViewPadding.zero;
      await tester.pump();
      expect(tester.state<EditableTextState>(field), same(state));
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('a sheet sits above the keyboard', (tester) async {
    await _open(tester, 'ModelSettings');
    final ctx = tester.element(find.byType(NovaTopBar).first);
    showNovaSheet<void>(ctx, title: 'Example sheet', builder: (_) => const NovaTextField(label: 'Example'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await _showKeyboard(tester);
    final field = tester.getRect(find.byType(NovaTextField));
    expect(field.bottom, lessThanOrEqualTo(844 - _keyboard));
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  // A floating button never covers the end of the list once it is scrolled
  // to the end: [route, floating button label].
  for (final (route, fab) in [('ModelSettings', 'Add a model'), ('Memory', 'Add memory'), ('Scheduled', 'New rule')]) {
    testWidgets('$route: "$fab" leaves room under the list', (tester) async {
      // A short phone, so every list is longer than the screen.
      await _open(tester, route, height: 560);
      // The page's own list: the visible vertical Scrollable (not the
      // drawer's Recent list, which sits off screen).
      final scroll = find.byWidgetPredicate((w) => w is Scrollable && w.axisDirection == AxisDirection.down).hitTestable().first;
      await tester.drag(scroll, const Offset(0, -5000));
      await tester.pump(const Duration(milliseconds: 500));
      final button = tester.getRect(find.text(fab).last);
      final viewport = tester.getRect(scroll);
      // The last text in the list sits above the button.
      final texts = find.descendant(of: scroll, matching: find.byType(RichText)).evaluate().map((e) => tester.getRect(find.byElementPredicate((x) => x == e)));
      final lowest = texts.map((r) => r.bottom).reduce((a, b) => a > b ? a : b);
      expect(lowest, lessThanOrEqualTo(button.top));
      expect(lowest, lessThanOrEqualTo(viewport.bottom));
      await tester.pumpWidget(const SizedBox());
    });
  }
}
