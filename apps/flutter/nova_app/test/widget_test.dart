import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

void main() {
  testWidgets('starts on the home screen with FakeHost', (tester) async {
    final host = FakeHost(live: false);
    await tester.pumpWidget(NovaApp(host: host, initialRoute: NovaRoutes.main));
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text('How can I help?'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
    host.dispose();
  });
}
