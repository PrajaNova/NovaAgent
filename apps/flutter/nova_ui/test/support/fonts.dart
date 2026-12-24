import 'dart:io';

import 'package:flutter/services.dart';

/// Loads the real Plus Jakarta Sans and Geist Mono into the test engine
/// under their package family names (tests otherwise draw boxes).
Future<void> loadNovaFonts() async {
  const fonts = {
    'packages/nova_ui/PlusJakartaSans': 'assets/fonts/PlusJakartaSans-Variable.ttf',
    'packages/nova_ui/GeistMono': 'assets/fonts/GeistMono-Variable.ttf',
  };
  for (final e in fonts.entries) {
    final bytes = File(e.value).readAsBytesSync();
    final loader = FontLoader(e.key)..addFont(Future.value(ByteData.sublistView(bytes)));
    await loader.load();
  }
}
