import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

Widget _wrap(Widget w) => Directionality(textDirection: TextDirection.ltr, child: Center(child: SizedBox(width: 360, child: w)));

void main() {
  testWidgets('taps before 600 ms do nothing', (tester) async {
    var once = 0;
    await tester.pumpWidget(_wrap(ConfirmCard(
      title: 'Send text to',
      target: 'Mom',
      lines: const ['On my way'],
      verb: 'Send',
      alwaysLabel: 'Always allow texts to Mom',
      onNo: () {},
      onOnce: () => once++,
      onAlways: () {},
    )));
    await tester.tap(find.text('Send once'));
    expect(once, 0);
    await tester.pump(const Duration(milliseconds: 650));
    await tester.tap(find.text('Send once'));
    expect(once, 1);
    expect(find.text('Always allow texts to Mom'), findsOneWidget);
  });

  testWidgets('danger card has no Always allow', (tester) async {
    await tester.pumpWidget(_wrap(ConfirmCard(
      title: 'Delete note',
      verb: 'Delete',
      danger: true,
      alwaysLabel: 'Always allow deletes',
      armDelay: Duration.zero,
      onNo: () {},
      onOnce: () {},
      onAlways: () {},
    )));
    await tester.pump();
    expect(find.text('Always allow deletes'), findsNothing);
    expect(find.text('Delete'), findsOneWidget);
    expect(find.text('Keep it'), findsOneWidget);
  });
}
