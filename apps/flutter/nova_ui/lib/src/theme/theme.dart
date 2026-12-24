import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import 'tokens.dart';

/// The one (light) theme. Components use the Nova tokens directly; this
/// theme only makes stray Material widgets (selection, scrollbars, dialogs,
/// text fields) look like NovaAgent.
ThemeData novaTheme() {
  const scheme = ColorScheme(
    brightness: Brightness.light,
    primary: NovaColors.indigo,
    onPrimary: NovaColors.surface,
    primaryContainer: NovaColors.selected,
    onPrimaryContainer: NovaColors.ink,
    secondary: NovaColors.indigoText,
    onSecondary: NovaColors.surface,
    secondaryContainer: NovaColors.indigoTint,
    onSecondaryContainer: NovaColors.indigoText,
    tertiary: NovaColors.success,
    onTertiary: NovaColors.surface,
    error: NovaColors.danger,
    onError: NovaColors.surface,
    errorContainer: NovaColors.dangerTint,
    onErrorContainer: NovaColors.danger,
    surface: NovaColors.ground,
    onSurface: NovaColors.ink,
    onSurfaceVariant: NovaColors.muted,
    outline: NovaColors.lineStrong,
    outlineVariant: NovaColors.line,
    shadow: Color(0xFF0F172A),
    scrim: NovaColors.scrim,
    inverseSurface: NovaColors.ink,
    onInverseSurface: NovaColors.surface,
    inversePrimary: NovaColors.snackbarAction,
    surfaceTint: Colors.transparent,
  );
  final text = TextTheme(
    displayLarge: NovaText.display,
    displayMedium: NovaText.display,
    displaySmall: NovaText.display,
    headlineLarge: NovaText.headline,
    headlineMedium: NovaText.headline,
    headlineSmall: NovaText.titleLg,
    titleLarge: NovaText.titleLg,
    titleMedium: NovaText.title,
    titleSmall: NovaText.label,
    bodyLarge: NovaText.bodyLg,
    bodyMedium: NovaText.body,
    bodySmall: NovaText.caption,
    labelLarge: NovaText.label,
    labelMedium: NovaText.overline,
    labelSmall: NovaText.overline,
  );
  return ThemeData(
    useMaterial3: true,
    colorScheme: scheme,
    textTheme: text,
    fontFamily: kSansFamily,
    package: 'nova_ui',
    scaffoldBackgroundColor: NovaColors.ground,
    splashFactory: NoSplash.splashFactory,
    highlightColor: Colors.transparent,
    hoverColor: NovaColors.hoverWash,
    focusColor: NovaColors.indigoTint,
    textSelectionTheme: const TextSelectionThemeData(
      cursorColor: NovaColors.indigo,
      selectionColor: Color.fromRGBO(62, 99, 221, 0.25),
      selectionHandleColor: NovaColors.indigo,
    ),
    dividerTheme: const DividerThemeData(color: NovaColors.line, thickness: 1, space: 1),
    appBarTheme: const AppBarTheme(
      systemOverlayStyle: SystemUiOverlayStyle.dark,
      backgroundColor: Colors.transparent,
      foregroundColor: NovaColors.ink,
      elevation: 0,
    ),
    pageTransitionsTheme: const PageTransitionsTheme(builders: {
      TargetPlatform.android: FadeForwardsPageTransitionsBuilder(),
      TargetPlatform.iOS: FadeForwardsPageTransitionsBuilder(),
      TargetPlatform.macOS: FadeForwardsPageTransitionsBuilder(),
    }),
  );
}
