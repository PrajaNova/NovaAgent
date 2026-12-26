// Shared pieces of the flow 7 settings screens, as the canvas draws them:
// a back header, a 640px column with a Headline and a muted line, sections
// with a 14px title over one lite card of 64px rows, and the small 36–40px
// pill buttons used inside those rows (hit area stays 48px).
import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/pressable.dart';

/// Route names of flow 7 and the screens it links to.
abstract final class Flow7Routes {
  static const settings = NovaRoutes.settings;
  static const modelSettings = NovaRoutes.modelSettings;
  static const hostedModel = 'HostedModel';
  static const voiceSettings = 'VoiceSettings';
  static const alwaysAllowed = 'AlwaysAllowed';
  static const phoneControls = 'PhoneControls';
  static const skills = 'Skills';
  static const scheduled = NovaRoutes.scheduled;
  static const memory = NovaRoutes.memory;
  static const screenControlOn = 'ScreenControlOn';
}

/// Settings keys the canvas shows that `SettingKeys` doesn't have yet (no
/// field in `LauncherSettings`): native must add them (see the flow 7 report).
abstract final class Flow7SettingKeys {
  /// The voice bubble over other apps. Default on.
  static const voiceBubble = 'voiceBubble';

  /// Keep the model loaded for the bubble. Default on.
  static const keepModelLoaded = 'keepModelLoaded';
}

/// Back to the screen before, or to Settings when this route was opened first.
void flow7Back(BuildContext context) {
  final nav = Navigator.of(context);
  if (nav.canPop()) {
    nav.pop();
  } else {
    context.novaGo(Flow7Routes.settings);
  }
}

/// A settings sub-page: back button, then a 640px column with the title,
/// a muted line under it and the sections, 12px apart.
class SettingsPage extends StatelessWidget {
  const SettingsPage({super.key, required this.title, required this.subtitle, required this.children});

  final String title;
  final String subtitle;
  final List<Widget> children;

  @override
  Widget build(BuildContext context) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        NovaTopBar(
          leading: NovaIconButtonBack(onPressed: () => flow7Back(context)),
        ),
        Expanded(
          child: SingleChildScrollView(
            child: Align(
              alignment: Alignment.topCenter,
              child: ConstrainedBox(
                constraints: const BoxConstraints(maxWidth: NovaSpace.columnNarrow),
                child: Padding(
                  padding: EdgeInsets.fromLTRB(20, 4, 20, 32 + MediaQuery.viewPaddingOf(context).bottom),
                  child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                    Semantics(header: true, child: Text(title, style: NovaText.headline)),
                    const SizedBox(height: 6),
                    Text(subtitle, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
                    for (final c in children) ...[const SizedBox(height: 12), c],
                  ]),
                ),
              ),
            ),
          ),
        ),
      ]);
}

/// The canvas back button: a 48px circle with a 22px chevron.
class NovaIconButtonBack extends StatelessWidget {
  const NovaIconButtonBack({super.key, required this.onPressed});
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onPressed,
        semanticLabel: 'Back',
        tooltip: 'Back',
        excludeChildSemantics: true,
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          width: 48,
          height: 48,
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: (s.hovered || s.pressed) ? NovaColors.hoverWash : const Color(0x00000000),
            shape: BoxShape.circle,
          ),
          child: NovaIcon(NovaIcons.chevronLeft, size: 22),
        ),
      );
}

/// A section: a 14px semibold title, one card, and an optional note under it.
/// [top] is the gap above (12px on sub-pages; the desktop pane uses 0 and
/// spaces sections 28px apart).
class SettingsSection extends StatelessWidget {
  const SettingsSection({super.key, this.title, required this.children, this.note, this.top = 12});

  final String? title;
  final List<Widget> children;
  final String? note;
  final double top;

  @override
  Widget build(BuildContext context) => Padding(
        padding: EdgeInsets.only(top: top),
        child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          if (title != null)
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
              child: Semantics(header: true, child: Text(title!, style: NovaText.label)),
            ),
          SettingsCard(children: children),
          if (note != null)
            Padding(
              padding: const EdgeInsets.fromLTRB(4, 10, 4, 0),
              child: Text(note!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
            ),
        ]),
      );
}

/// One lite card (20px corners) with full-width dividers between rows.
class SettingsCard extends StatelessWidget {
  const SettingsCard({super.key, required this.children});
  final List<Widget> children;

  @override
  Widget build(BuildContext context) => DecoratedBox(
        decoration: BoxDecoration(
          color: NovaColors.lite,
          borderRadius: NovaRadii.rLg,
          border: Border.all(color: NovaColors.liteEdge),
        ),
        child: ClipRRect(
          borderRadius: NovaRadii.rLg,
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            for (var i = 0; i < children.length; i++) ...[
              if (i > 0) const SizedBox(height: 1, child: ColoredBox(color: NovaColors.line)),
              children[i],
            ],
          ]),
        ),
      );
}

/// A card row: at least 64px, 12px/18px padding, title 15px medium, the
/// description in caption Muted, a control at the end. [onTap] makes the whole
/// row pressable (Skills).
class SettingsItem extends StatelessWidget {
  const SettingsItem({
    super.key,
    required this.title,
    this.description,
    this.leading,
    this.trailing,
    this.onTap,
    this.semanticLabel,
  });

  final String title;
  final String? description;
  final Widget? leading;
  final Widget? trailing;
  final VoidCallback? onTap;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    Widget body(PressState s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 64),
          padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
          color: (s.hovered || s.pressed) ? const Color.fromRGBO(255, 255, 255, 0.5) : const Color(0x00FFFFFF),
          child: Row(children: [
            if (leading != null) ...[leading!, const SizedBox(width: 14)],
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, mainAxisSize: MainAxisSize.min, children: [
                Text(title, style: NovaText.rowTitle),
                if (description != null) ...[
                  const SizedBox(height: 2),
                  Text(description!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                ],
              ]),
            ),
            if (trailing != null) ...[const SizedBox(width: 16), trailing!],
          ]),
        );
    // A row with its own control keeps that control's node; others read as one.
    if (onTap == null) return trailing == null ? MergeSemantics(child: body(const PressState(enabled: false))) : body(const PressState(enabled: false));
    return Pressable(
      onTap: onTap,
      radius: BorderRadius.zero,
      semanticLabel: semanticLabel ?? title,
      builder: (context, s) => body(s),
    );
  }
}

/// A muted value at the end of a row ("Ready", "Moonshine").
class SettingsValue extends StatelessWidget {
  const SettingsValue(this.text, {super.key, this.mono = false});
  final String text;
  final bool mono;

  @override
  Widget build(BuildContext context) => Text(
        text,
        style: mono
            ? NovaText.data.copyWith(fontSize: 14, color: NovaColors.muted)
            : NovaText.label.weight(400).copyWith(color: NovaColors.muted),
      );
}

enum CompactKind {
  /// White pill with a thin line, 36px, 13px label ("Manage", "Open").
  pill,

  /// Indigo wash, 40px, 14px label ("Connect", "Turn on").
  tonal,

  /// White with the strong outline, 40px ("Preview", "Set up").
  outlined,

  /// Indigo text, 40px ("Remove").
  text,

  /// Indigo filled, 40px (the one primary action of a row).
  filled,
}

/// The small in-row buttons of the canvas. Visually 36–40px; the touch
/// target stays 48px.
class CompactButton extends StatelessWidget {
  const CompactButton({
    super.key,
    required this.label,
    required this.onPressed,
    this.kind = CompactKind.pill,
    this.semanticLabel,
    this.icon,
  });

  final String label;
  final VoidCallback? onPressed;
  final CompactKind kind;
  final String? semanticLabel;
  final NovaIconData? icon;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onPressed,
        semanticLabel: semanticLabel ?? label,
        excludeChildSemantics: true,
        builder: (context, s) {
          final active = s.hovered || s.pressed;
          final enabled = s.enabled;
          final (Color bg, Color fg, Border? border) = !enabled
              ? (NovaColors.disabledFill, NovaColors.disabledText, null)
              : switch (kind) {
                  CompactKind.pill => (
                      active ? NovaColors.surface : NovaColors.outlinedFill,
                      NovaColors.ink,
                      Border.all(color: const Color.fromRGBO(15, 23, 42, 0.1)),
                    ),
                  CompactKind.tonal => (active ? NovaColors.indigoTintHover : NovaColors.indigoTint, NovaColors.indigoText, null),
                  CompactKind.outlined => (
                      active ? NovaColors.surface : NovaColors.outlinedFill,
                      NovaColors.ink,
                      Border.all(color: NovaColors.lineStrong),
                    ),
                  CompactKind.text => (active ? NovaColors.hoverWash : const Color(0x00000000), NovaColors.indigoText, null),
                  CompactKind.filled => (active ? NovaColors.indigoDeep : NovaColors.indigo, NovaColors.surface, null),
                };
          final pill = kind == CompactKind.pill;
          final style = (pill ? NovaText.label.copyWith(fontSize: 13, height: 18 / 13) : NovaText.label).copyWith(color: fg);
          return Center(
            widthFactor: 1,
            heightFactor: 1,
            child: AnimatedContainer(
              duration: NovaMotion.of(context),
              height: pill ? 36 : 40,
              padding: EdgeInsets.symmetric(horizontal: kind == CompactKind.text ? 12 : (kind == CompactKind.tonal ? 16 : 14)),
              decoration: BoxDecoration(color: bg, borderRadius: NovaRadii.rPill, border: border),
              // No alignment: the pill hugs its label (the tight height centres it).
              child: Row(mainAxisSize: MainAxisSize.min, children: [
                if (icon != null) ...[NovaIcon(icon!, size: 16, color: fg), const SizedBox(width: 6)],
                Text(label, style: style),
              ]),
            ),
          );
        },
      );
}

/// The small segmented control in rows (CPU / GPU): a 3px track, 32px
/// segments, the selected one white with the segment shadow.
class CompactSegmented<T> extends StatelessWidget {
  const CompactSegmented({super.key, required this.segments, required this.value, required this.onChanged});

  final List<(T value, String label)> segments;
  final T? value;
  final ValueChanged<T>? onChanged;

  @override
  Widget build(BuildContext context) => Stack(alignment: Alignment.center, children: [
        // The 38px track; the segments' touch targets reach 48px over it.
        Positioned(
          left: 0,
          right: 0,
          child: Container(
            height: 38,
            decoration: const BoxDecoration(color: NovaColors.segTrack, borderRadius: NovaRadii.rPill),
          ),
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 3),
          child: Row(mainAxisSize: MainAxisSize.min, children: [
            for (final (v, label) in segments)
              Pressable(
                onTap: onChanged == null ? null : () => onChanged!(v),
                semanticLabel: label,
                selected: v == value,
                excludeChildSemantics: true,
                builder: (context, s) => Center(
                  widthFactor: 1,
                  heightFactor: 1,
                  child: AnimatedContainer(
                    duration: NovaMotion.of(context),
                    height: 32,
                    padding: const EdgeInsets.symmetric(horizontal: 16),
                    alignment: Alignment.center,
                    decoration: BoxDecoration(
                      color: v == value ? NovaColors.surface : const Color(0x00FFFFFF),
                      borderRadius: NovaRadii.rPill,
                      boxShadow: v == value ? NovaShadows.segment : null,
                    ),
                    child: Text(label, style: NovaText.label.copyWith(fontSize: 13, height: 18 / 13)),
                  ),
                ),
              ),
          ]),
        ),
      ]);
}

/// A one-line error with a Try again button, inside a card.
class SettingsError extends StatelessWidget {
  const SettingsError({super.key, required this.message, required this.onRetry});
  final String message;
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) => SettingsCard(children: [
        SettingsItem(
          title: message,
          trailing: CompactButton(label: 'Try again', kind: CompactKind.outlined, onPressed: onRetry),
        ),
      ]);
}

/// A row-shaped loading line, while the first data comes.
class SettingsLoading extends StatelessWidget {
  const SettingsLoading({super.key});

  @override
  Widget build(BuildContext context) => SettingsCard(children: [
        Semantics(
          label: 'Loading',
          child: Container(
            constraints: const BoxConstraints(minHeight: 64),
            padding: const EdgeInsets.symmetric(horizontal: 18),
            alignment: Alignment.centerLeft,
            child: NovaMotion.reduced(context)
                ? Text('Loading…', style: NovaText.caption.copyWith(color: NovaColors.muted))
                : const NovaSpinner(size: 18),
          ),
        ),
      ]);
}
