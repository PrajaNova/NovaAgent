import 'dart:ui' show ImageFilter;

import 'package:flutter/widgets.dart';

import '../theme/tokens.dart';

/// The Morning Ground: #f3f6ff with the four daylight blobs in the corners,
/// sized to the screen (each about 60% x 45%, fading out at 62%).
class MorningGround extends StatelessWidget {
  const MorningGround({super.key, this.child});

  final Widget? child;

  @override
  Widget build(BuildContext context) => CustomPaint(
        painter: const _GroundPainter(),
        child: child ?? const SizedBox.expand(),
      );
}

class _GroundPainter extends CustomPainter {
  const _GroundPainter();

  // (centre x %, centre y %, radius x %, radius y %, colour), from .nv-ground.
  static const _blobs = [
    (0.08, 0.02, 0.60, 0.45, NovaColors.blobBlue),
    (0.98, 0.12, 0.55, 0.40, NovaColors.blobPink),
    (0.85, 0.95, 0.58, 0.42, NovaColors.blobPeach),
    (0.10, 1.00, 0.58, 0.42, NovaColors.blobMint),
  ];

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    canvas.drawRect(rect, Paint()..color = NovaColors.ground);
    // CSS paints the first gradient on top, so draw in reverse.
    for (final b in _blobs.reversed) {
      final (cx, cy, rx, ry, color) = b;
      final c = Offset(size.width * cx, size.height * cy);
      final w = size.width * rx, h = size.height * ry;
      canvas.save();
      canvas.translate(c.dx, c.dy);
      canvas.scale(1, h / w);
      final paint = Paint()
        ..shader = RadialGradient(
          colors: [color, color.withValues(alpha: 0)],
          stops: const [0, 0.62],
        ).createShader(Rect.fromCircle(center: Offset.zero, radius: w));
      canvas.drawCircle(Offset.zero, w, paint);
      canvas.restore();
    }
  }

  @override
  bool shouldRepaint(_GroundPainter old) => false;
}

/// A frosted glass panel for layers that float over the page: the composer,
/// sidebar, sheets and dialogs. Never for content that scrolls.
class Glass extends StatelessWidget {
  const Glass({
    super.key,
    required this.child,
    this.radius = const BorderRadius.all(Radius.circular(NovaRadii.xl)),
    this.padding = EdgeInsets.zero,
    this.shadow = true,
    this.blur = true,
  });

  final Widget child;
  final BorderRadius radius;
  final EdgeInsetsGeometry padding;
  final bool shadow;

  /// Backdrop blur (24px, saturate 180%). Off only when it can't show.
  final bool blur;

  @override
  Widget build(BuildContext context) {
    Widget body = DecoratedBox(
      decoration: BoxDecoration(
        borderRadius: radius,
        gradient: const LinearGradient(
          begin: Alignment.topLeft,
          end: Alignment.bottomRight,
          colors: [NovaColors.glassTop, NovaColors.glassBottom],
        ),
        border: Border.all(color: NovaColors.glassEdge),
      ),
      child: CustomPaint(
        foregroundPainter: _InsetHighlight(radius),
        child: Padding(padding: padding, child: child),
      ),
    );
    if (blur) {
      body = ClipRRect(
        borderRadius: radius,
        child: BackdropFilter(
          filter: ImageFilter.compose(
            outer: ImageFilter.blur(sigmaX: 24, sigmaY: 24),
            inner: const ColorFilter.matrix(_saturate180),
          ),
          child: body,
        ),
      );
    }
    if (!shadow) return body;
    return CustomPaint(painter: OuterShadowPainter(radius, NovaShadows.glass), child: body);
  }
}

/// Paints [shadows] only outside the rounded shape, like CSS `box-shadow`.
/// (A Flutter BoxShadow also paints under the box, which would show through
/// translucent glass and get picked up by its backdrop blur.)
class OuterShadowPainter extends CustomPainter {
  const OuterShadowPainter(this.radius, this.shadows);
  final BorderRadius radius;
  final List<BoxShadow> shadows;

  @override
  void paint(Canvas canvas, Size size) {
    final rrect = radius.toRRect(Offset.zero & size);
    canvas.save();
    canvas.clipPath(Path.combine(
      PathOperation.difference,
      Path()..addRect((Offset.zero & size).inflate(200)),
      Path()..addRRect(rrect),
    ));
    for (final s in shadows) {
      // Blur through a layer image filter rather than a mask filter: it
      // renders the same on every backend (the test renderer ignores mask
      // filters, which left a hard-edged slab in screenshots).
      final sigma = s.blurSigma;
      final shape = rrect.shift(s.offset).inflate(s.spreadRadius);
      canvas.saveLayer(shape.outerRect.inflate(sigma * 3), Paint()..imageFilter = ImageFilter.blur(sigmaX: sigma, sigmaY: sigma));
      canvas.drawRRect(shape, Paint()..color = s.color);
      canvas.restore();
    }
    canvas.restore();
  }

  @override
  bool shouldRepaint(OuterShadowPainter old) => old.radius != radius || old.shadows != shadows;
}

// saturate(1.8) as a colour matrix (luminance weights from the CSS filter spec).
const _saturate180 = <double>[
  1.5726, -0.5720, -0.0006, 0, 0, //
  -0.1274, 1.2280, -0.1006, 0, 0,
  -0.1274, -0.5720, 1.6994, 0, 0,
  0, 0, 0, 1, 0,
];

/// `inset 0 1px rgba(255,255,255,0.95)`: a 1px bright line along the top edge.
class _InsetHighlight extends CustomPainter {
  _InsetHighlight(this.radius);
  final BorderRadius radius;

  @override
  void paint(Canvas canvas, Size size) {
    final outer = radius.toRRect(Offset.zero & size);
    final inner = radius.toRRect(Rect.fromLTWH(0, 1, size.width, size.height));
    final edge = Path.combine(PathOperation.difference,
        Path()..addRRect(outer), Path()..addRRect(inner));
    canvas.drawPath(edge, Paint()..color = NovaShadows.glassInsetHighlight);
  }

  @override
  bool shouldRepaint(_InsetHighlight old) => old.radius != radius;
}

/// A lite card: content in the flow (lists, confirm cards). No shadow, never
/// nested.
class LiteCard extends StatelessWidget {
  const LiteCard({
    super.key,
    required this.child,
    this.padding = const EdgeInsets.all(NovaSpace.s4),
    this.radius = NovaRadii.rLg,
    this.color = NovaColors.lite,
  });

  final Widget child;
  final EdgeInsetsGeometry padding;
  final BorderRadius radius;
  final Color color;

  @override
  Widget build(BuildContext context) => DecoratedBox(
        decoration: BoxDecoration(
          color: color,
          borderRadius: radius,
          border: Border.all(color: NovaColors.liteEdge),
        ),
        child: Padding(padding: padding, child: child),
      );
}

/// Centres [child] in a column at most [maxWidth] wide (760 chat, 640 lists).
class NovaColumn extends StatelessWidget {
  const NovaColumn({
    super.key,
    required this.child,
    this.maxWidth = NovaSpace.column,
    this.padding = EdgeInsets.zero,
  });

  final Widget child;
  final double maxWidth;
  final EdgeInsetsGeometry padding;

  @override
  Widget build(BuildContext context) => Align(
        alignment: Alignment.topCenter,
        child: ConstrainedBox(
          constraints: BoxConstraints(maxWidth: maxWidth),
          child: SizedBox(width: double.infinity, child: Padding(padding: padding, child: child)),
        ),
      );
}

/// Lifts [child] above the on-screen keyboard, as a Scaffold would: the
/// child is laid out in the space above `viewInsets.bottom`, so a bottom
/// composer sits on the keyboard and scroll views shrink (the focused field
/// scrolls into view). Inside, the bottom inset and the bottom system
/// padding are removed: the keyboard covers the navigation bar, and
/// `ComposerDock` and page paddings would otherwise add it again.
///
/// Every route page (`NovaRoutePage`) and every sheet or dialog
/// (`NovaOverlayContent`) is wrapped in one; screens don't need their own.
class NovaKeyboardLift extends StatelessWidget {
  const NovaKeyboardLift({super.key, required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) {
    // Always the same widgets, only the values change: switching shape when
    // the keyboard opens would remount the focused text field, which loses
    // focus and closes the keyboard again.
    final mq = MediaQuery.of(context);
    final keyboard = mq.viewInsets.bottom;
    final open = keyboard > 0;
    return Padding(
      padding: EdgeInsets.only(bottom: keyboard),
      child: MediaQuery(
        data: open
            ? mq.copyWith(
                viewInsets: mq.viewInsets.copyWith(bottom: 0),
                viewPadding: mq.viewPadding.copyWith(bottom: 0),
                padding: mq.padding.copyWith(bottom: 0),
              )
            : mq,
        child: child,
      ),
    );
  }
}
