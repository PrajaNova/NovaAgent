// Building blocks the model screens share (canvas boards ModelSettings,
// ModelDetail, AddModelLink, HostedModel).
import 'package:flutter/widgets.dart';

import '../../../app/shell.dart';
import '../../../icons/nova_icons.dart';
import '../../../theme/tokens.dart';
import '../../../widgets/buttons.dart';
import '../../../widgets/overlays.dart';
import '../../../widgets/pressable.dart';
import '../../../widgets/surfaces.dart';

/// A settings sub-page: the back button, then a 640px column with the
/// Headline title, a muted line, and [children] 12px apart. [floating] sits
/// 20px from the right and 24px from the bottom (Add a model).
class ModelsPage extends StatelessWidget {
  const ModelsPage({
    super.key,
    required this.title,
    required this.subtitle,
    required this.children,
    required this.backTo,
    this.floating,
    this.overlay,
  });

  final String title;
  final String subtitle;
  final List<Widget> children;

  /// Where Back goes when there is nothing to pop (a route name).
  final String backTo;
  final Widget? floating;
  final Widget? overlay;

  @override
  Widget build(BuildContext context) {
    final bottom = MediaQuery.viewPaddingOf(context).bottom;
    return Stack(
      children: [
        Column(
          children: [
            NovaTopBar(
              leading: NovaIconButton(
                icon: NovaIcons.chevronLeft,
                semanticLabel: 'Back',
                iconSize: 22,
                onPressed: () {
                  final nav = Navigator.of(context);
                  if (nav.canPop()) {
                    nav.pop();
                  } else {
                    context.novaGo(backTo);
                  }
                },
              ),
            ),
            Expanded(
              child: SingleChildScrollView(
                child: NovaColumn(
                  maxWidth: NovaSpace.columnNarrow,
                  // With a floating button, room for it (24 + 48) and a gap,
                  // so it never covers the last card.
                  padding: EdgeInsets.fromLTRB(20, 4, 20, (floating == null ? 32 : 112) + bottom),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      Semantics(header: true, child: Text(title, style: NovaText.headline)),
                      const SizedBox(height: 18),
                      Text(subtitle, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
                      for (final c in children) ...[const SizedBox(height: 12), c],
                    ],
                  ),
                ),
              ),
            ),
          ],
        ),
        if (floating != null) Positioned(right: 20, bottom: 24 + bottom, child: floating!),
        ?overlay,
      ],
    );
  }
}

/// A titled group: "On this device" (14px 600) over one lite card whose
/// rows are split by 1px lines. [top] is the extra space above (canvas
/// `margin-top: 12px`).
class ModelSection extends StatelessWidget {
  const ModelSection({super.key, this.title, required this.children, this.top = 12});

  final String? title;
  final List<Widget> children;
  final double top;

  @override
  Widget build(BuildContext context) => Padding(
    padding: EdgeInsets.only(top: top),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (title != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
            child: Semantics(header: true, child: Text(title!, style: NovaText.label)),
          ),
        ModelCard(children: children),
      ],
    ),
  );
}

/// The lite card of a [ModelSection]: 20px corners, rows split by lines.
class ModelCard extends StatelessWidget {
  const ModelCard({super.key, required this.children});
  final List<Widget> children;

  @override
  Widget build(BuildContext context) => ClipRRect(
    borderRadius: NovaRadii.rLg,
    child: DecoratedBox(
      decoration: BoxDecoration(
        color: NovaColors.lite,
        borderRadius: NovaRadii.rLg,
        border: Border.all(color: NovaColors.liteEdge),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          for (var i = 0; i < children.length; i++) ...[
            if (i > 0) const SizedBox(height: 1, child: ColoredBox(color: NovaColors.line)),
            children[i],
          ],
        ],
      ),
    ),
  );
}

/// One row: at least 64px, 12/18 padding, title, a muted line, then a
/// control or a chevron. [strong] titles are 600 (lists), else 500
/// (settings rows).
class ModelRowTile extends StatelessWidget {
  const ModelRowTile({
    super.key,
    required this.title,
    this.description,
    this.descriptionWidget,
    this.tag,
    this.trailing,
    this.onTap,
    this.chevron = false,
    this.strong = false,
    this.below,
    this.semanticLabel,
  });

  final String title;
  final String? description;
  final Widget? descriptionWidget;
  final Widget? tag;
  final Widget? trailing;
  final VoidCallback? onTap;
  final bool chevron;
  final bool strong;

  /// Full-width content under the row text (a progress bar).
  final Widget? below;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    Widget body(PressState s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      constraints: const BoxConstraints(minHeight: 64),
      padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
      color: s.hovered || s.pressed ? NovaColors.navHover : const Color(0x00FFFFFF),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Wrap(
                      spacing: 8,
                      runSpacing: 4,
                      crossAxisAlignment: WrapCrossAlignment.center,
                      children: [
                        Text(title, style: strong ? NovaText.rowTitle.weight(600) : NovaText.rowTitle),
                        ?tag,
                      ],
                    ),
                    if (description != null) ...[
                      const SizedBox(height: 2),
                      Text(description!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                    ],
                    if (descriptionWidget != null) ...[const SizedBox(height: 2), descriptionWidget!],
                  ],
                ),
              ),
              if (trailing != null) ...[SizedBox(width: strong ? 14 : 16), trailing!],
              if (chevron) ...[const SizedBox(width: 14), NovaIcon(NovaIcons.chevronRight, size: 18, color: NovaColors.muted)],
            ],
          ),
          if (below != null) ...[const SizedBox(height: 12), below!],
        ],
      ),
    );
    if (onTap == null) return MergeSemantics(child: body(const PressState(enabled: false)));
    return Pressable(onTap: onTap, radius: BorderRadius.zero, semanticLabel: semanticLabel, builder: (context, s) => body(s));
  }
}

/// The green "In use" tag beside a model name.
class InUseTag extends StatelessWidget {
  const InUseTag({super.key, this.label = 'In use'});
  final String label;

  @override
  Widget build(BuildContext context) => Container(
    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
    decoration: BoxDecoration(color: NovaColors.successTint, borderRadius: BorderRadius.circular(10)),
    child: Text(label, style: NovaText.overline.weight(600).copyWith(color: NovaColors.success)),
  );
}

/// The 40px pill inside a row (Remove, Change key). The hit area is 48px.
class RowPillButton extends StatelessWidget {
  const RowPillButton({super.key, required this.label, required this.onPressed, this.danger = false, this.loading = false});

  final String label;
  final VoidCallback? onPressed;
  final bool danger;
  final bool loading;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: loading ? null : onPressed,
    semanticLabel: label,
    excludeChildSemantics: true,
    builder: (context, s) {
      final fg = danger ? NovaColors.danger : NovaColors.indigoText;
      final bg = danger
          ? (s.hovered || s.pressed ? const Color.fromRGBO(229, 72, 77, 0.16) : NovaColors.dangerTint)
          : (s.hovered || s.pressed ? NovaColors.indigoTintHover : NovaColors.indigoTint);
      return Center(
        widthFactor: 1,
        child: Opacity(
          opacity: s.enabled || loading ? 1 : 0.45,
          child: AnimatedContainer(
            duration: NovaMotion.of(context),
            constraints: const BoxConstraints(minHeight: 40),
            padding: const EdgeInsets.symmetric(horizontal: 16),
            alignment: Alignment.center,
            decoration: BoxDecoration(color: bg, borderRadius: NovaRadii.rPill),
            child: loading ? NovaSpinner(size: 16, color: fg) : Text(label, style: NovaText.label.copyWith(color: fg)),
          ),
        ),
      );
    },
  );
}

/// A data value at the end of a row that opens a choice ("4,096").
class RowValueButton extends StatelessWidget {
  const RowValueButton({super.key, required this.value, required this.semanticLabel, required this.onPressed});
  final String value;
  final String semanticLabel;
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onPressed,
    semanticLabel: '$semanticLabel: $value',
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      constraints: const BoxConstraints(minHeight: NovaSpace.target),
      padding: const EdgeInsets.symmetric(horizontal: 10),
      alignment: Alignment.center,
      decoration: BoxDecoration(
        color: s.hovered || s.pressed ? NovaColors.hoverWash : const Color(0x00000000),
        borderRadius: NovaRadii.rPill,
      ),
      child: Text(value, style: NovaText.data.copyWith(fontSize: 14)),
    ),
  );
}

/// A tinted box with an icon and a line of text (warnings, notices).
class ModelNote extends StatelessWidget {
  const ModelNote({super.key, required this.text, this.icon, this.warning = true, this.action, this.top = 8});
  final String text;
  final NovaIconData? icon;
  final bool warning;
  final Widget? action;
  final double top;

  @override
  Widget build(BuildContext context) => Padding(
    padding: EdgeInsets.only(top: top),
    child: Container(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      decoration: BoxDecoration(color: warning ? NovaColors.warningTint : NovaColors.dangerTint, borderRadius: NovaRadii.rLg),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          NovaIcon(icon ?? NovaIcons.warning, size: 20, color: warning ? NovaColors.warning : NovaColors.danger),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(text, style: NovaText.label.weight(400).copyWith(color: warning ? const Color(0xFF5C3A00) : NovaColors.danger)),
                if (action != null) ...[const SizedBox(height: 8), action!],
              ],
            ),
          ),
        ],
      ),
    ),
  );
}

/// A footnote line (13px muted).
class ModelFootnote extends StatelessWidget {
  const ModelFootnote(this.text, {super.key, this.padding = const EdgeInsets.fromLTRB(4, 4, 4, 0)});
  final String text;
  final EdgeInsetsGeometry padding;

  @override
  Widget build(BuildContext context) => Padding(
    padding: padding,
    child: Text(text, style: NovaText.caption.copyWith(color: NovaColors.muted)),
  );
}

/// The alert dialog of the canvas (Remove LFM3 1.7B?): a 380px near-white
/// panel, centred at every width, with a tinted icon, a title, a line of
/// text and two buttons. Returns true for [confirmLabel], false or null
/// otherwise. With [cancelLabel] null there is one button.
Future<bool?> showModelDialog(
  BuildContext context, {
  required String title,
  required String message,
  required String confirmLabel,
  String? cancelLabel = 'Cancel',
  NovaIconData? icon,
  bool danger = false,
}) => showGeneralDialog<bool>(
  context: context,
  barrierDismissible: true,
  barrierLabel: 'Close',
  barrierColor: NovaColors.scrim,
  transitionDuration: NovaMotion.of(context, NovaMotion.medium),
  transitionBuilder: (ctx, anim, _, child) => FadeTransition(
    opacity: CurvedAnimation(parent: anim, curve: NovaMotion.curve),
    child: child,
  ),
  pageBuilder: (ctx, _, _) => NovaOverlayContent(
    child: ModelDialog(
      title: title,
      message: message,
      confirmLabel: confirmLabel,
      cancelLabel: cancelLabel,
      icon: icon ?? (danger ? NovaIcons.trash : NovaIcons.warning),
      danger: danger,
      onConfirm: () => Navigator.of(ctx).pop(true),
      onCancel: () => Navigator.of(ctx).pop(false),
    ),
  ),
);

class ModelDialog extends StatelessWidget {
  const ModelDialog({
    super.key,
    required this.title,
    required this.message,
    required this.confirmLabel,
    required this.icon,
    required this.onConfirm,
    required this.onCancel,
    this.cancelLabel = 'Cancel',
    this.danger = false,
  });

  final String title, message, confirmLabel;
  final String? cancelLabel;
  final NovaIconData icon;
  final bool danger;
  final VoidCallback onConfirm, onCancel;

  @override
  Widget build(BuildContext context) => Center(
    child: Padding(
      padding: const EdgeInsets.all(24),
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 380),
        child: Semantics(
          scopesRoute: true,
          namesRoute: true,
          explicitChildNodes: true,
          label: title,
          child: CustomPaint(
            painter: const OuterShadowPainter(NovaRadii.rXl, NovaShadows.float),
            child: Container(
              padding: const EdgeInsets.all(24),
              decoration: BoxDecoration(
                color: const Color.fromRGBO(255, 255, 255, 0.97),
                borderRadius: NovaRadii.rXl,
                border: Border.all(color: NovaColors.liteEdge),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Align(
                    alignment: Alignment.centerLeft,
                    child: Container(
                      width: 48,
                      height: 48,
                      decoration: BoxDecoration(color: danger ? NovaColors.dangerTint : NovaColors.warningTint, shape: BoxShape.circle),
                      alignment: Alignment.center,
                      child: NovaIcon(icon, size: 22, color: danger ? NovaColors.danger : NovaColors.warning),
                    ),
                  ),
                  const SizedBox(height: 16),
                  Semantics(header: true, child: Text(title, style: NovaText.titleLg)),
                  const SizedBox(height: 8),
                  Text(message, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
                  const SizedBox(height: 20),
                  Row(
                    children: [
                      if (cancelLabel != null) ...[
                        Expanded(
                          child: NovaButton.outlined(label: cancelLabel!, expand: true, onPressed: onCancel),
                        ),
                        const SizedBox(width: 8),
                      ],
                      Expanded(
                        child: danger
                            ? NovaButton.danger(label: confirmLabel, expand: true, onPressed: onConfirm)
                            : NovaButton.filled(label: confirmLabel, expand: true, onPressed: onConfirm),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    ),
  );
}

/// A sheet with one row per choice; the current one has a check. Pops
/// with the chosen value.
Future<T?> showChoiceSheet<T>(
  BuildContext context, {
  required String title,
  required List<(T value, String label, String? note)> choices,
  required T current,
}) => showNovaSheet<T>(
  context,
  title: title,
  builder: (ctx) => SingleChildScrollView(
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (final (v, label, note) in choices)
          Pressable(
            onTap: () => Navigator.of(ctx).pop(v),
            selected: v == current,
            radius: NovaRadii.rMd,
            semanticLabel: note == null ? label : '$label. $note',
            excludeChildSemantics: true,
            builder: (context, s) => AnimatedContainer(
              duration: NovaMotion.of(context),
              constraints: const BoxConstraints(minHeight: 56),
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
              decoration: BoxDecoration(
                color: v == current
                    ? NovaColors.selected
                    : (s.hovered || s.pressed)
                    ? const Color.fromRGBO(255, 255, 255, 0.5)
                    : const Color(0x00FFFFFF),
                borderRadius: NovaRadii.rMd,
              ),
              child: Row(
                children: [
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(label, style: NovaText.rowTitle),
                        if (note != null) Text(note, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                      ],
                    ),
                  ),
                  if (v == current) NovaIcon(NovaIcons.check, size: 20, color: NovaColors.indigo),
                ],
              ),
            ),
          ),
      ],
    ),
  ),
);
