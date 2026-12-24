import 'package:flutter/widgets.dart';

import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import 'pressable.dart';

/// Button kinds from the design system (`.nv-btn--*`).
enum NovaButtonKind {
  /// Indigo: the one primary action on a screen or card.
  filled,

  /// Indigo wash: the softer second action, and always "Always allow".
  tonal,

  /// White with a line: the safe way out (No, Cancel, Keep it).
  outlined,

  /// Indigo text: small in-row actions (Change, Remove).
  text,

  /// Red: replaces filled only when something is deleted.
  danger,

  /// Night ink: ends or stops something running (End, Stop).
  dark,
}

/// A 48px pill button. Disabled when [onPressed] is null. With [loading] it
/// keeps its width, shows a spinner and [loadingLabel] ("Connecting…").
class NovaButton extends StatelessWidget {
  const NovaButton({
    super.key,
    required this.label,
    required this.onPressed,
    this.kind = NovaButtonKind.filled,
    this.icon,
    this.loading = false,
    this.loadingLabel,
    this.expand = false,
    this.semanticLabel,
    this.textColor,
  });

  const NovaButton.filled({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel})
      : kind = NovaButtonKind.filled,
        textColor = null;
  const NovaButton.tonal({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel})
      : kind = NovaButtonKind.tonal,
        textColor = null;
  const NovaButton.outlined({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel})
      : kind = NovaButtonKind.outlined,
        textColor = null;
  const NovaButton.text({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel, this.textColor})
      : kind = NovaButtonKind.text;
  const NovaButton.danger({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel})
      : kind = NovaButtonKind.danger,
        textColor = null;
  const NovaButton.dark({super.key, required this.label, required this.onPressed, this.icon, this.loading = false, this.loadingLabel, this.expand = false, this.semanticLabel})
      : kind = NovaButtonKind.dark,
        textColor = null;

  final String label;
  final VoidCallback? onPressed;
  final NovaButtonKind kind;
  final NovaIconData? icon;
  final bool loading;
  final String? loadingLabel;

  /// Fill the available width (e.g. inside a Row with Expanded, or a column).
  final bool expand;
  final String? semanticLabel;

  /// Override for text buttons on dark surfaces (snackbar action).
  final Color? textColor;

  (Color bg, Color fg, Color? edge) _colors(PressState s) {
    if (!s.enabled && !loading) {
      return (NovaColors.disabledFill, NovaColors.disabledText, null);
    }
    final active = s.hovered || s.pressed;
    return switch (kind) {
      NovaButtonKind.filled => (active ? NovaColors.indigoDeep : NovaColors.indigo, NovaColors.surface, null),
      NovaButtonKind.tonal => (active ? NovaColors.indigoTintHover : NovaColors.indigoTint, NovaColors.indigoText, null),
      NovaButtonKind.outlined => (active ? NovaColors.surface : NovaColors.outlinedFill, NovaColors.ink, NovaColors.lineStrong),
      NovaButtonKind.text => (active ? NovaColors.hoverWash : const Color(0x00000000), textColor ?? NovaColors.indigoText, null),
      NovaButtonKind.danger => (active ? const Color(0xFFB8262B) : NovaColors.danger, NovaColors.surface, null),
      NovaButtonKind.dark => (active ? const Color(0xFF1E293B) : NovaColors.ink, NovaColors.surface, null),
    };
  }

  @override
  Widget build(BuildContext context) {
    final enabled = onPressed != null && !loading;
    final hPad = kind == NovaButtonKind.text ? 12.0 : 20.0;
    final button = Pressable(
      onTap: enabled ? onPressed : null,
      semanticLabel: semanticLabel ?? (loading ? (loadingLabel ?? label) : label),
      excludeChildSemantics: true,
      builder: (context, s) {
        final (bg, fg, edge) = _colors(s);
        final showLabel = loading ? (loadingLabel ?? label) : label;
        final content = Row(
          mainAxisSize: expand ? MainAxisSize.max : MainAxisSize.min,
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            if (loading) ...[
              NovaSpinner(size: 16, color: fg, stroke: 2.4),
              const SizedBox(width: 8),
            ] else if (icon != null) ...[
              NovaIcon(icon!, size: 18, color: fg),
              const SizedBox(width: 8),
            ],
            Flexible(
              child: Text(showLabel,
                  style: NovaText.label.copyWith(color: fg),
                  maxLines: 2,
                  textAlign: TextAlign.center,
                  overflow: TextOverflow.ellipsis),
            ),
          ],
        );
        return AnimatedContainer(
          duration: NovaMotion.of(context),
          curve: NovaMotion.curve,
          constraints: const BoxConstraints(minHeight: NovaSpace.target),
          padding: EdgeInsets.symmetric(horizontal: hPad, vertical: 8),
          decoration: BoxDecoration(
            color: bg,
            borderRadius: NovaRadii.rPill,
            border: edge == null ? null : Border.all(color: edge),
          ),
          alignment: expand ? Alignment.center : null,
          child: content,
        );
      },
    );
    return expand ? SizedBox(width: double.infinity, child: button) : button;
  }
}

/// A 48px circle with one 20–22px line icon. [accent] is indigo (only Talk).
/// [dark] is the Night Ink Stop. A [semanticLabel] is required.
class NovaIconButton extends StatelessWidget {
  const NovaIconButton({
    super.key,
    required this.icon,
    required this.semanticLabel,
    required this.onPressed,
    this.accent = false,
    this.dark = false,
    this.iconSize = 20,
    this.color,
    this.child,
  });

  final NovaIconData icon;
  final String semanticLabel;
  final VoidCallback? onPressed;
  final bool accent;
  final bool dark;
  final double iconSize;

  /// Icon colour (e.g. danger red for Delete chat).
  final Color? color;

  /// Replaces the icon (e.g. a spinner).
  final Widget? child;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onPressed,
        semanticLabel: semanticLabel,
        tooltip: semanticLabel,
        excludeChildSemantics: true,
        builder: (context, s) {
          final active = s.hovered || s.pressed;
          final Color bg;
          final Color fg;
          if (accent) {
            bg = active ? NovaColors.indigoDeep : NovaColors.indigo;
            fg = NovaColors.surface;
          } else if (dark) {
            bg = active ? const Color(0xFF1E293B) : NovaColors.ink;
            fg = NovaColors.surface;
          } else {
            bg = active ? NovaColors.hoverWash : const Color(0x00000000);
            fg = color ?? NovaColors.ink2;
          }
          return AnimatedContainer(
            duration: NovaMotion.of(context),
            width: NovaSpace.target,
            height: NovaSpace.target,
            decoration: BoxDecoration(color: bg, shape: BoxShape.circle),
            alignment: Alignment.center,
            child: Opacity(
              opacity: s.enabled ? 1 : 0.38,
              child: child ??
                  NovaIcon(icon,
                      size: icon == NovaIcons.stop ? 16 : iconSize,
                      color: fg,
                      strokeWidth: accent && icon == NovaIcons.talk ? 2 : null),
            ),
          );
        },
      );
}
