// Walks every route: taps each tappable thing on it (fresh each time) and
// records where it leads. Fails when a tap asks for a route name that
// NovaRoutes doesn't have (the app would silently fall back to Main).
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

class _Names extends NavigatorObserver {
  final names = <String>[];
  void _add(Route<dynamic>? r) {
    final n = r?.settings.name;
    if (n != null && n != '/') names.add(n);
  }

  @override
  void didPush(Route<dynamic> route, Route<dynamic>? previousRoute) => _add(route);
  @override
  void didReplace({Route<dynamic>? newRoute, Route<dynamic>? oldRoute}) => _add(newRoute);
}

Future<_Names> _open(WidgetTester tester, String route) async {
  tester.view.physicalSize = const Size(390, 844) * 2;
  tester.view.devicePixelRatio = 2;
  addTearDown(tester.view.reset);
  NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);
  final host = FakeHost(live: false);
  NovaRoutes.byName(route)!.preview?.call(host);
  final names = _Names();
  await tester.pumpWidget(NovaApp(host: host, initialRoute: route, navigatorObservers: [names]));
  await tester.pump();
  await tester.pump(const Duration(milliseconds: 700));
  names.names.clear();
  return names;
}

Finder _tappables() => find.byWidgetPredicate((w) => w is Pressable && (w.onTap != null));

/// Where each board's taps lead (printed as LINKS lines).
final reached = <String, Set<String>>{};

/// The canvas's own links (`<a href="X.dc.html">` on each phone board)
/// that the app must reach from that route. Sidebar/drawer links are on
/// every board; the Menu board (drawer open) checks them once. Boards that
/// are in-place states (LowMemory, FileAttached) are left out.
const canvasLinks = <String, Set<String>>{
  'Welcome': {'ChooseModel'},
  'ChooseModel': {'Welcome', 'Download'},
  'Download': {'VoiceSetup'},
  'VoiceSetup': {'Main'},
  'Main': {'Chat', 'PlusMenu', 'Talk'},
  'PlusMenu': {'PhoneControls', 'Skills'},
  'ModelPicker': {'HostedModel', 'ModelSettings'},
  'Talk': {'Chat', 'Main'},
  'TalkSpeaking': {'Chat', 'Main'},
  'MicDenied': {'Chat', 'Main'},
  'BubbleResult': {'Chat'},
  'HandBack': {'Activity'},
  'Scheduled': {'RuleEditor'},
  'RuleEditor': {'Scheduled'},
  'Memory': {'AddMemory'},
  'MemoryEmpty': {'AddMemory'},
  'SearchChats': {'Chat'},
  'Menu': {'Main', 'Talk', 'Scheduled', 'Memory', 'Activity', 'SearchChats', 'Settings', 'Chat'},
  'Settings': {'ModelSettings', 'VoiceSettings', 'Memory', 'AlwaysAllowed', 'PhoneControls', 'Scheduled', 'Skills'},
  'PhoneControls': {'ScreenControlOn'},
  'ModelSettings': {'AddModelLink'},
  'ModelDetail': {'ModelSettings'},
  'AddModelLink': {'ModelSettings'},
  'HostedModel': {'ModelSettings'},
};

void main() {
  for (final route in NovaRoutes.names) {
    if (route == NovaRoutes.gallery) continue;
    testWidgets('$route: every tap leads to a known route', (tester) async {
      await _open(tester, route);
      final count = _tappables().evaluate().length;
      await tester.pumpWidget(const SizedBox());
      final to = reached[route] = <String>{};
      for (var i = 0; i < count; i++) {
        final names = await _open(tester, route);
        final f = _tappables();
        if (i >= f.evaluate().length) break;
        // Below the fold: scroll it into view first (drawer items off to
        // the side just miss; the Menu board covers them).
        try {
          await tester.ensureVisible(f.at(i));
          await tester.pump(const Duration(milliseconds: 300));
        } catch (_) {}
        await tester.tap(f.at(i), warnIfMissed: false);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 400));
        for (final n in names.names) {
          expect(NovaRoutes.byName(n), isNotNull, reason: '$route: tap $i asks for "$n", which is no route');
          if (n != route) to.add(n);
        }
        await tester.pumpWidget(const SizedBox());
        await tester.pump(const Duration(seconds: 5));
      }
      // ignore: avoid_print
      print('LINKS $route -> ${(to.toList()..sort()).join(' ')}');
      final missing = (canvasLinks[route] ?? const {}).difference(to);
      expect(missing, isEmpty, reason: '$route: the canvas links to $missing, the app does not');
    });
  }
}
