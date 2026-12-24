import 'package:flutter/widgets.dart';

import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import 'buttons.dart';
import 'pressable.dart';
import 'surfaces.dart';

/// A list or settings row (`.nv-row`): at least 56px (64px with a
/// description), title 15px medium, description in caption, a control at the
/// end. Pressable when [onTap] is set; [selected] uses the Selected fill.
class NovaRow extends StatelessWidget {
  const NovaRow({
    super.key,
    required this.title,
    this.description,
    this.leading,
    this.trailing,
    this.onTap,
    this.selected = false,
    this.chevron = false,
    this.danger = false,
    this.titleWidget,
    this.semanticLabel,
  });

  final String title;
  final String? description;

  /// An icon or small widget at the start (20px icon).
  final Widget? leading;

  /// A switch, tag, button or check at the end.
  final Widget? trailing;
  final VoidCallback? onTap;
  final bool selected;

  /// Adds a chevron at the end (opens another screen).
  final bool chevron;

  /// Red title (Delete).
  final bool danger;

  /// Replaces the title text (e.g. Data type title).
  final Widget? titleWidget;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    Widget body(PressState s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: BoxConstraints(minHeight: description == null ? 56 : 64),
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
          decoration: BoxDecoration(
            color: selected
                ? NovaColors.selected
                : (s.hovered || s.pressed)
                    ? const Color.fromRGBO(255, 255, 255, 0.5)
                    : const Color(0x00FFFFFF),
            borderRadius: NovaRadii.rMd,
          ),
          child: Row(children: [
            if (leading != null) ...[leading!, const SizedBox(width: 16)],
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  titleWidget ??
                      Text(title,
                          style: NovaText.rowTitle
                              .copyWith(color: danger ? NovaColors.danger : NovaColors.ink)),
                  if (description != null) ...[
                    const SizedBox(height: 2),
                    Text(description!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                  ],
                ],
              ),
            ),
            if (trailing != null) ...[const SizedBox(width: 16), trailing!],
            if (chevron) ...[
              const SizedBox(width: 8),
              NovaIcon(NovaIcons.chevronRight, size: 18, color: NovaColors.muted),
            ],
          ]),
        );
    if (onTap == null) {
      return MergeSemantics(child: body(const PressState(enabled: false)));
    }
    return Pressable(
      onTap: onTap,
      selected: selected,
      radius: NovaRadii.rMd,
      semanticLabel: semanticLabel,
      builder: (context, s) => body(s),
    );
  }
}

/// Rows that share one lite card, with dividers between them.
class NovaRowGroup extends StatelessWidget {
  const NovaRowGroup({super.key, required this.children, this.padding = const EdgeInsets.all(4)});

  final List<Widget> children;
  final EdgeInsetsGeometry padding;

  @override
  Widget build(BuildContext context) => LiteCard(
        padding: padding,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            for (var i = 0; i < children.length; i++) ...[
              if (i > 0)
                const Padding(
                  padding: EdgeInsets.symmetric(horizontal: 16),
                  child: SizedBox(height: 1, child: ColoredBox(color: NovaColors.line)),
                ),
              children[i],
            ],
          ],
        ),
      );
}

/// A section title above a group: caption-size medium in Muted, 28px above.
class NovaSectionTitle extends StatelessWidget {
  const NovaSectionTitle(this.text, {super.key, this.top = 28, this.action});

  final String text;
  final double top;

  /// One text button at the end ("See all").
  final Widget? action;

  @override
  Widget build(BuildContext context) => Padding(
        padding: EdgeInsets.fromLTRB(4, top, 4, 8),
        child: Row(children: [
          Expanded(
            child: Semantics(
              header: true,
              child: Text(text, style: NovaText.caption.weight(500).copyWith(color: NovaColors.muted)),
            ),
          ),
          ?action,
        ]),
      );
}

/// A screen title (Headline) with an optional back button, for list and
/// settings screens.
class NovaScreenTitle extends StatelessWidget {
  const NovaScreenTitle(this.text, {super.key, this.subtitle});
  final String text;
  final String? subtitle;

  @override
  Widget build(BuildContext context) => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Semantics(header: true, child: Text(text, style: NovaText.headline)),
          if (subtitle != null) ...[
            const SizedBox(height: 6),
            Text(subtitle!, style: NovaText.body.copyWith(color: NovaColors.muted)),
          ],
        ],
      );
}

/// An empty state: one tinted icon, what will appear, the exact words to
/// say, and one tonal button.
class NovaEmptyState extends StatelessWidget {
  const NovaEmptyState({
    super.key,
    required this.icon,
    required this.title,
    required this.message,
    this.actionLabel,
    this.onAction,
  });

  final NovaIconData icon;
  final String title;
  final String message;
  final String? actionLabel;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) => ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 360),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Container(
              width: 48,
              height: 48,
              decoration: const BoxDecoration(color: NovaColors.indigoTint, shape: BoxShape.circle),
              alignment: Alignment.center,
              child: NovaIcon(icon, size: 22, color: NovaColors.indigo),
            ),
            const SizedBox(height: 10),
            Text(title, style: NovaText.title),
            const SizedBox(height: 10),
            Text(message, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
            if (actionLabel != null) ...[
              const SizedBox(height: 10),
              NovaButton.tonal(label: actionLabel!, onPressed: onAction),
            ],
          ],
        ),
      );
}
