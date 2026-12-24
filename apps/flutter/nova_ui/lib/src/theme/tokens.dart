// Design tokens from DESIGN.md (frontmatter). Change them there first.
import 'package:flutter/widgets.dart';

/// Every colour token in DESIGN.md.
abstract final class NovaColors {
  static const ground = Color(0xFFF3F6FF);
  static const blobBlue = Color.fromRGBO(96, 165, 250, 0.55);
  static const blobPink = Color.fromRGBO(244, 114, 182, 0.4);
  static const blobPeach = Color.fromRGBO(253, 186, 116, 0.45);
  static const blobMint = Color.fromRGBO(110, 231, 183, 0.4);
  static const ink = Color(0xFF0F172A);
  static const ink2 = Color(0xFF334155);
  static const muted = Color(0xFF4A5572);

  /// Only for text of 24px and larger.
  static const faint = Color(0xFF6F7B9C);
  static const indigo = Color(0xFF3E63DD);
  static const indigoDeep = Color(0xFF3358D4);
  static const indigoText = Color(0xFF3A5BC7);
  static const indigoTint = Color.fromRGBO(62, 99, 221, 0.1);

  /// Tonal hover (bundle.css `.nv-btn--tonal:hover`).
  static const indigoTintHover = Color.fromRGBO(62, 99, 221, 0.16);
  static const selected = Color(0xFFE8EDFF);
  static const surface = Color(0xFFFFFFFF);
  static const glassTop = Color.fromRGBO(255, 255, 255, 0.62);
  static const glassBottom = Color.fromRGBO(255, 255, 255, 0.3);
  static const glassEdge = Color.fromRGBO(255, 255, 255, 0.65);
  static const lite = Color.fromRGBO(255, 255, 255, 0.55);
  static const liteEdge = Color.fromRGBO(255, 255, 255, 0.8);
  static const userBubble = Color.fromRGBO(255, 255, 255, 0.75);
  static const line = Color.fromRGBO(15, 23, 42, 0.08);
  static const lineStrong = Color.fromRGBO(15, 23, 42, 0.14);
  static const switchOff = Color(0xFFC5CDE3);
  static const scrim = Color.fromRGBO(15, 23, 42, 0.28);
  static const success = Color(0xFF18794E);
  static const successTint = Color.fromRGBO(48, 164, 108, 0.12);
  static const warning = Color(0xFFAB6400);
  static const warningTint = Color.fromRGBO(255, 186, 24, 0.16);
  static const danger = Color(0xFFCE2C31);
  static const dangerTint = Color.fromRGBO(229, 72, 77, 0.1);

  // Component-level values from bundle.css and the canvas.
  static const disabledFill = Color.fromRGBO(15, 23, 42, 0.06);
  static const disabledText = Color.fromRGBO(15, 23, 42, 0.38);
  static const hoverWash = Color.fromRGBO(15, 23, 42, 0.05);
  static const navHover = Color(0xFFEEF2FF);
  static const placeholder = Color(0xFF6B7591);
  static const sidebar = Color.fromRGBO(255, 255, 255, 0.35);
  static const sidebarEdge = Color.fromRGBO(255, 255, 255, 0.7);
  static const dialog = Color.fromRGBO(255, 255, 255, 0.96);
  static const snackbarAction = Color(0xFFB8C7FF);
  static const handle = Color.fromRGBO(15, 23, 42, 0.2);
  static const progressTrack = Color.fromRGBO(15, 23, 42, 0.08);
  static const segTrack = Color.fromRGBO(15, 23, 42, 0.06);
  static const outlinedFill = Color.fromRGBO(255, 255, 255, 0.8);
  static const fieldFill = Color.fromRGBO(255, 255, 255, 0.85);
}

const String _pkg = 'nova_ui';
const String kSansFamily = 'PlusJakartaSans';
const String kMonoFamily = 'GeistMono';

/// A text style in Plus Jakarta Sans at [weight]; sets the variable-font
/// `wght` axis too, so the weight renders from the variable TTF.
TextStyle novaSans(double size, double lineHeight, int weight,
        {double letterSpacing = 0, Color color = NovaColors.ink}) =>
    TextStyle(
      fontFamily: kSansFamily,
      package: _pkg,
      fontSize: size,
      height: lineHeight / size,
      fontWeight: _weight(weight),
      fontVariations: [FontVariation.weight(weight.toDouble())],
      letterSpacing: letterSpacing,
      color: color,
      leadingDistribution: TextLeadingDistribution.even,
    );

FontWeight _weight(int w) => FontWeight.values[(w ~/ 100 - 1).clamp(0, 8)];

/// Type roles from DESIGN.md. Sizes are logical pixels and scale with the
/// system text size (MediaQuery.textScaler), like sp on Android.
abstract final class NovaText {
  static final display = novaSans(40, 48, 600, letterSpacing: -1);
  static final headline = novaSans(30, 38, 600, letterSpacing: -0.7);
  static final titleLg = novaSans(20, 28, 600, letterSpacing: -0.2);
  static final title = novaSans(16, 24, 600);
  static final bodyLg = novaSans(16, 24, 400);
  static final body = novaSans(15, 24, 400);
  static final label = novaSans(14, 20, 600);
  static final caption = novaSans(13, 18, 400);
  static final overline = novaSans(12, 16, 500);
  static final data = TextStyle(
    fontFamily: kMonoFamily,
    package: _pkg,
    fontSize: 13,
    height: 18 / 13,
    fontWeight: FontWeight.w400,
    fontVariations: const [FontVariation('wght', 400)],
    fontFeatures: const [FontFeature.tabularFigures()],
    color: NovaColors.ink,
    leadingDistribution: TextLeadingDistribution.even,
  );

  // Component styles from bundle.css that are not one of the roles above.
  /// `.nv-row__title`: 500 15/22.
  static final rowTitle = novaSans(15, 22, 500);

  /// User bubble text: 400 15/22.
  static final bubble = novaSans(15, 22, 400);

  /// Chips and nav labels at 500 14/20.
  static final labelMedium = novaSans(14, 20, 500);

  /// Nav item text: 15px.
  static final nav = novaSans(15, 22, 400);

  /// Wordmark beside the logo: 700 17px, -0.3.
  static final wordmark = novaSans(17, 24, 700, letterSpacing: -0.3);

  /// Reply stats: Geist Mono 12px.
  static final dataSmall = data.copyWith(fontSize: 12, height: 16 / 12);
}

/// Changes weight on any NovaText style and keeps the variable axis in step.
extension NovaTextWeight on TextStyle {
  TextStyle weight(int w) => copyWith(
        fontWeight: _weight(w),
        fontVariations: [FontVariation.weight(w.toDouble())],
      );
}

abstract final class NovaRadii {
  static const double sm = 12;
  static const double md = 16;
  static const double lg = 20;
  static const double xl = 28;
  static const double pill = 9999;

  static const rSm = BorderRadius.all(Radius.circular(sm));
  static const rMd = BorderRadius.all(Radius.circular(md));
  static const rLg = BorderRadius.all(Radius.circular(lg));
  static const rXl = BorderRadius.all(Radius.circular(xl));
  static const rPill = BorderRadius.all(Radius.circular(pill));
}

abstract final class NovaSpace {
  static const double s1 = 4;
  static const double s2 = 8;
  static const double s3 = 12;
  static const double s4 = 16;
  static const double s5 = 20;
  static const double s6 = 24;
  static const double s8 = 32;
  static const double s12 = 48;

  /// Minimum touch target.
  static const double target = 48;

  /// Phone gutter.
  static const double gutter = 20;

  /// Chat and Home column.
  static const double column = 760;

  /// Lists and settings column.
  static const double columnNarrow = 640;

  /// Sidebar width and the breakpoint where it appears.
  static const double sidebar = 280;
  static const double breakpoint = 860;

  /// Gap between chat messages.
  static const double message = 22;
}

abstract final class NovaShadows {
  /// Glass: inset 0 1px white 0.95 (drawn by [Glass]) + 0 12px 40px navy 0.14.
  static const glass = [
    BoxShadow(
        color: Color.fromRGBO(30, 58, 138, 0.14),
        offset: Offset(0, 12),
        blurRadius: 40),
  ];
  static const glassInsetHighlight = Color.fromRGBO(255, 255, 255, 0.95);

  /// Over other apps, snackbars, dialogs.
  static const float = [
    BoxShadow(
        color: Color.fromRGBO(15, 23, 42, 0.18),
        offset: Offset(0, 12),
        blurRadius: 40),
  ];

  /// Switch knobs.
  static const knob = [
    BoxShadow(
        color: Color.fromRGBO(15, 23, 42, 0.2),
        offset: Offset(0, 1),
        blurRadius: 3),
  ];

  /// Selected segment.
  static const segment = [
    BoxShadow(
        color: Color.fromRGBO(15, 23, 42, 0.12),
        offset: Offset(0, 1),
        blurRadius: 3),
  ];

  static const scrim = NovaColors.scrim;
}

abstract final class NovaMotion {
  static const fast = Duration(milliseconds: 150);
  static const medium = Duration(milliseconds: 200);
  static const slow = Duration(milliseconds: 250);
  static const curve = Curves.easeOut;

  /// Tap arm for confirm cards (PERMISSION_ARM_MS).
  static const confirmArm = Duration(milliseconds: 600);

  /// True when the user asked for less motion.
  static bool reduced(BuildContext context) =>
      MediaQuery.maybeDisableAnimationsOf(context) ?? false;

  /// [d], or zero under Reduce Motion.
  static Duration of(BuildContext context, [Duration d = fast]) =>
      reduced(context) ? Duration.zero : d;
}
