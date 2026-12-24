import 'dart:math' as math;

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../theme/tokens.dart';

/// Interaction states a [Pressable] reports to its builder.
@immutable
class PressState {
  const PressState({
    this.hovered = false,
    this.pressed = false,
    this.focused = false,
    this.enabled = true,
  });
  final bool hovered, pressed, focused, enabled;
}

/// The base of everything you press: hover, press, keyboard focus with the
/// 2px indigo ring 2px outside, button semantics, Enter/Space to activate,
/// and a hit area of at least 48x48.
class Pressable extends StatefulWidget {
  const Pressable({
    super.key,
    required this.builder,
    this.onTap,
    this.onLongPress,
    this.semanticLabel,
    this.tooltip,
    this.selected,
    this.toggled,
    this.isButton = true,
    this.radius = NovaRadii.rPill,
    this.focusNode,
    this.autofocus = false,
    this.minSize = const Size(NovaSpace.target, NovaSpace.target),
    this.excludeChildSemantics = false,
  });

  final Widget Function(BuildContext context, PressState state) builder;
  final VoidCallback? onTap;
  final VoidCallback? onLongPress;
  final String? semanticLabel;
  final String? tooltip;

  /// Current item (nav) — announced as selected.
  final bool? selected;

  /// On/off state for toggles (switch, pressed chip).
  final bool? toggled;
  final bool isButton;

  /// Shape of the focus ring.
  final BorderRadius radius;
  final FocusNode? focusNode;
  final bool autofocus;
  final Size minSize;
  final bool excludeChildSemantics;

  @override
  State<Pressable> createState() => _PressableState();
}

class _PressableState extends State<Pressable> {
  bool _hovered = false, _pressed = false, _focused = false;

  bool get _enabled => widget.onTap != null || widget.onLongPress != null;

  void _activate() {
    if (widget.onTap == null) return;
    HapticFeedback.selectionClick();
    widget.onTap!();
  }

  @override
  Widget build(BuildContext context) {
    final state = PressState(
      hovered: _hovered && _enabled,
      pressed: _pressed && _enabled,
      focused: _focused,
      enabled: _enabled,
    );
    Widget child = widget.builder(context, state);
    child = CustomPaint(
      foregroundPainter: _FocusRing(widget.radius, _focused),
      child: child,
    );
    child = ConstrainedBox(
      constraints: BoxConstraints(
          minWidth: widget.minSize.width, minHeight: widget.minSize.height),
      child: child,
    );
    child = FocusableActionDetector(
      enabled: _enabled,
      focusNode: widget.focusNode,
      autofocus: widget.autofocus,
      mouseCursor: _enabled ? SystemMouseCursors.click : MouseCursor.defer,
      onShowHoverHighlight: (v) => setState(() => _hovered = v),
      onShowFocusHighlight: (v) => setState(() => _focused = v),
      actions: {
        ActivateIntent: CallbackAction<ActivateIntent>(onInvoke: (_) {
          _activate();
          return null;
        }),
      },
      child: GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTapDown: _enabled ? (_) => setState(() => _pressed = true) : null,
        onTapUp: _enabled ? (_) => setState(() => _pressed = false) : null,
        onTapCancel: _enabled ? () => setState(() => _pressed = false) : null,
        onTap: widget.onTap == null ? null : _activate,
        onLongPress: widget.onLongPress,
        child: child,
      ),
    );
    child = Semantics(
      button: widget.isButton,
      enabled: _enabled,
      selected: widget.selected,
      toggled: widget.toggled,
      label: widget.semanticLabel,
      tooltip: widget.tooltip,
      excludeSemantics: widget.excludeChildSemantics,
      onTap: widget.onTap == null ? null : _activate,
      child: child,
    );
    return child;
  }
}

class _FocusRing extends CustomPainter {
  _FocusRing(this.radius, this.visible);
  final BorderRadius radius;
  final bool visible;

  @override
  void paint(Canvas canvas, Size size) {
    if (!visible) return;
    // 2px ring, 2px outside the shape: stroke centred 3px out.
    final r = radius.toRRect(Offset.zero & size).inflate(3);
    final clamped = r.scaleRadii();
    canvas.drawRRect(
      clamped,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2
        ..color = NovaColors.indigo,
    );
  }

  @override
  bool shouldRepaint(_FocusRing old) => old.visible != visible || old.radius != radius;
}

/// An arc spinner (`M21 12a9 9 0 1 1-6.2-8.6`, 0.9s a turn). Stops under
/// Reduce Motion.
class NovaSpinner extends StatefulWidget {
  const NovaSpinner({super.key, this.size = 16, this.color = NovaColors.indigo, this.stroke = 2.4});
  final double size;
  final Color color;
  final double stroke;

  @override
  State<NovaSpinner> createState() => _NovaSpinnerState();
}

class _NovaSpinnerState extends State<NovaSpinner> with SingleTickerProviderStateMixin {
  late final AnimationController _c =
      AnimationController(vsync: this, duration: const Duration(milliseconds: 900));

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (NovaMotion.reduced(context)) {
      _c.stop();
    } else if (!_c.isAnimating) {
      _c.repeat();
    }
  }

  @override
  void dispose() {
    _c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Semantics(
        label: 'Working',
        child: RotationTransition(
          turns: _c,
          child: CustomPaint(
            size: Size.square(widget.size),
            painter: _ArcPainter(widget.color, widget.stroke),
          ),
        ),
      );
}

class _ArcPainter extends CustomPainter {
  _ArcPainter(this.color, this.stroke);
  final Color color;
  final double stroke;

  @override
  void paint(Canvas canvas, Size size) {
    final s = size.shortestSide / 24;
    canvas.scale(s);
    // A 9-radius arc from 3 o'clock round to about 1 o'clock (300 degrees).
    canvas.drawArc(
      Rect.fromCircle(center: const Offset(12, 12), radius: 9),
      0,
      math.pi * 2 * 0.86,
      false,
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = stroke
        ..strokeCap = StrokeCap.round
        ..color = color,
    );
  }

  @override
  bool shouldRepaint(_ArcPainter old) => old.color != color || old.stroke != stroke;
}
