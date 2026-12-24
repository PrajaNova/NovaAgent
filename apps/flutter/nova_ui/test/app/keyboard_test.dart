import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

const _keyboard = 320.0;
const _navBar = 24.0;

Future<FakeHost> _open(WidgetTester tester, String route) async {
  tester.view.physicalSize = const Size(390, 844);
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
}
