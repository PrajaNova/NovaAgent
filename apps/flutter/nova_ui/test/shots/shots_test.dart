// Screenshot harness: pumps routes with FakeHost at phone (390x844) and
// desktop (1280x800) size with the real fonts, and writes PNGs to
// build/shots/<Route>-m.png and build/shots/<Route>.png.
//
//   cd apps/flutter/nova_ui && flutter test test/shots
//   ROUTES=Main,Chat flutter test test/shots          (a subset, env)
//   flutter test test/shots --dart-define=ROUTES=Gallery   (a subset, define)
//   SIZES=m flutter test test/shots                    (phone only; "d" desktop only)
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

import '../support/fonts.dart';

const _routesDefine = String.fromEnvironment('ROUTES');
const _sizesDefine = String.fromEnvironment('SIZES');

List<String> _selected() {
  final raw = _routesDefine.isNotEmpty ? _routesDefine : (Platform.environment['ROUTES'] ?? '');
  final names = raw.split(',').map((s) => s.trim()).where((s) => s.isNotEmpty).toList();
  return names.isEmpty ? NovaRoutes.names.toList() : names;
}

void main() {
  setUpAll(loadNovaFonts);

  final sizesRaw = _sizesDefine.isNotEmpty ? _sizesDefine : (Platform.environment['SIZES'] ?? 'm,d');
  final sizes = <(String suffix, Size size, double dpr)>[
    if (sizesRaw.contains('m')) ('-m', const Size(390, 844), 2),
    if (sizesRaw.contains('d')) ('', const Size(1280, 800), 1),
  ];
  Directory('build/shots').createSync(recursive: true);

  for (final name in _selected()) {
    for (final (suffix, size, dpr) in sizes) {
      testWidgets('shot $name$suffix', (tester) async {
        final route = NovaRoutes.byName(name);
        expect(route, isNotNull, reason: 'No route named $name');
        tester.view.physicalSize = size * dpr;
        tester.view.devicePixelRatio = dpr;
        addTearDown(tester.view.reset);
        NovaClock.fixed = DateTime(2026, 12, 24, 18, 30);

        final host = FakeHost(live: false);
        route!.preview?.call(host);
        final key = GlobalKey();
        await tester.pumpWidget(RepaintBoundary(key: key, child: NovaApp(host: host, initialRoute: name)));
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 700));

        final boundary = tester.renderObject<RenderRepaintBoundary>(find.byKey(key));
        await tester.runAsync(() async {
          final image = await boundary.toImage(pixelRatio: dpr);
          final png = await image.toByteData(format: ui.ImageByteFormat.png);
          File('build/shots/$name$suffix.png').writeAsBytesSync(png!.buffer.asUint8List());
          image.dispose();
        });

        await tester.pumpWidget(const SizedBox());
        host.dispose();
      });
    }
  }
}
