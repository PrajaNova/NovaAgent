import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show TextField, InputDecoration, InputBorder;

import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import 'pressable.dart';

/// A 48px chip on lite glass. Suggestion chips (above the composer) leave
/// [selected] null; filter chips pass true/false and use the Selected fill.
class NovaChip extends StatelessWidget {
  const NovaChip({
    super.key,
    required this.label,
    required this.onPressed,
    this.selected,
    this.icon,
    this.compact = false,
  });

  final String label;
  final VoidCallback? onPressed;
  final bool? selected;
  final NovaIconData? icon;

  /// 40px tall inside the composer (Tools). The hit area stays 48px.
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final on = selected ?? false;
    return Pressable(
      onTap: onPressed,
      semanticLabel: label,
      toggled: selected,
      excludeChildSemantics: true,
      builder: (context, s) => Center(
        widthFactor: 1,
        child: AnimatedContainer(
          duration: NovaMotion.of(context),
          // A finite max width even in a sideways scroll, so the label can
          // flex and ellipsise ("I work 9 to 6, Monday to Friday").
          constraints: BoxConstraints(minHeight: compact ? 40 : NovaSpace.target, maxWidth: 360),
          padding: EdgeInsets.symmetric(horizontal: compact ? 14 : 16, vertical: 6),
          decoration: BoxDecoration(
            color: on
                ? NovaColors.selected
                : (s.hovered || s.pressed)
                    ? const Color.fromRGBO(255, 255, 255, 0.75)
                    : NovaColors.lite,
            borderRadius: NovaRadii.rPill,
            border: Border.all(color: on ? const Color(0x00000000) : NovaColors.liteEdge),
          ),
          child: Row(mainAxisSize: MainAxisSize.min, children: [
            if (icon != null) ...[
              NovaIcon(icon!, size: 18, color: NovaColors.ink2),
              const SizedBox(width: 6),
            ],
            Flexible(
              child: Text(
                label,
                maxLines: 1,
                softWrap: false,
                overflow: TextOverflow.ellipsis,
                style: on ? NovaText.label : NovaText.labelMedium,
              ),
            ),
          ]),
        ),
      ),
    );
  }
}

/// The 52x32 switch: indigo when on, #c5cde3 off, white knob with knob shadow.
class NovaSwitch extends StatelessWidget {
  const NovaSwitch({super.key, required this.value, required this.onChanged, this.semanticLabel});

  final bool value;
  final ValueChanged<bool>? onChanged;
  final String? semanticLabel;

  @override
  Widget build(BuildContext context) {
    final d = NovaMotion.of(context);
    return Pressable(
      onTap: onChanged == null ? null : () => onChanged!(!value),
      semanticLabel: semanticLabel,
      toggled: value,
      isButton: false,
      excludeChildSemantics: true,
      minSize: const Size(52, NovaSpace.target),
      builder: (context, s) => Center(
        widthFactor: 1,
        child: Opacity(
          opacity: s.enabled ? 1 : 0.45,
          child: AnimatedContainer(
            duration: d,
            curve: NovaMotion.curve,
            width: 52,
            height: 32,
            padding: const EdgeInsets.all(4),
            decoration: BoxDecoration(
              color: value ? NovaColors.indigo : NovaColors.switchOff,
              borderRadius: NovaRadii.rPill,
            ),
            child: AnimatedAlign(
              duration: d,
              curve: NovaMotion.curve,
              alignment: value ? Alignment.centerRight : Alignment.centerLeft,
              child: Container(
                width: 24,
                height: 24,
                decoration: const BoxDecoration(
                  color: NovaColors.surface,
                  shape: BoxShape.circle,
                  boxShadow: NovaShadows.knob,
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// A segmented control (`.nv-seg`): pill track, the selected segment white
/// with the segment shadow.
class NovaSegmented<T> extends StatelessWidget {
  const NovaSegmented({
    super.key,
    required this.segments,
    required this.value,
    required this.onChanged,
  });

  final List<(T value, String label)> segments;
  final T value;
  final ValueChanged<T>? onChanged;

  @override
  Widget build(BuildContext context) => Container(
        padding: const EdgeInsets.all(3),
        decoration: const BoxDecoration(color: NovaColors.segTrack, borderRadius: NovaRadii.rPill),
        child: Row(mainAxisSize: MainAxisSize.min, children: [
          for (final (v, label) in segments)
            Pressable(
              onTap: onChanged == null ? null : () => onChanged!(v),
              semanticLabel: label,
              selected: v == value,
              excludeChildSemantics: true,
              minSize: const Size(NovaSpace.target, 42),
              builder: (context, s) => AnimatedContainer(
                duration: NovaMotion.of(context),
                constraints: const BoxConstraints(minHeight: 42),
                padding: const EdgeInsets.symmetric(horizontal: 18),
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: v == value ? NovaColors.surface : const Color(0x00FFFFFF),
                  borderRadius: NovaRadii.rPill,
                  boxShadow: v == value ? NovaShadows.segment : null,
                ),
                child: Text(label, style: NovaText.label),
              ),
            ),
        ]),
      );
}

/// A text input: label above, hint below, 48px tall, 16px corners; focus
/// adds the indigo ring; [error] turns border and hint red and replaces the
/// hint (say what to do next).
class NovaTextField extends StatefulWidget {
  const NovaTextField({
    super.key,
    required this.label,
    this.controller,
    this.hint,
    this.error,
    this.placeholder,
    this.onChanged,
    this.onSubmitted,
    this.obscure = false,
    this.maxLines = 1,
    this.minLines,
    this.keyboardType,
    this.mono = false,
    this.enabled = true,
    this.autofocus = false,
    this.trailing,
  });

  final String label;
  final TextEditingController? controller;
  final String? hint;
  final String? error;
  final String? placeholder;
  final ValueChanged<String>? onChanged;
  final ValueChanged<String>? onSubmitted;
  final bool obscure;
  final int? maxLines;
  final int? minLines;
  final TextInputType? keyboardType;

  /// Data type (URLs, sizes).
  final bool mono;
  final bool enabled;
  final bool autofocus;
  final Widget? trailing;

  @override
  State<NovaTextField> createState() => _NovaTextFieldState();
}

class _NovaTextFieldState extends State<NovaTextField> {
  final _focus = FocusNode();

  @override
  void initState() {
    super.initState();
    _focus.addListener(() => setState(() {}));
  }

  @override
  void dispose() {
    _focus.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final err = widget.error != null;
    final focused = _focus.hasFocus;
    final style = (widget.mono ? NovaText.data.copyWith(fontSize: 15, height: 24 / 15) : NovaText.bodyLg);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(widget.label, style: NovaText.label),
        const SizedBox(height: 6),
        CustomPaint(
          foregroundPainter: _OutlinePainter(focused ? (err ? NovaColors.danger : NovaColors.indigo) : null),
          child: Container(
          constraints: const BoxConstraints(minHeight: NovaSpace.target),
          padding: const EdgeInsets.symmetric(horizontal: 16),
          decoration: BoxDecoration(
            color: NovaColors.fieldFill,
            borderRadius: NovaRadii.rMd,
            border: Border.all(color: err ? NovaColors.danger : NovaColors.lineStrong),
          ),
          child: Row(children: [
            Expanded(
              child: Semantics(
                label: widget.label,
                hint: widget.error ?? widget.hint,
                child: TextField(
                  controller: widget.controller,
                  focusNode: _focus,
                  enabled: widget.enabled,
                  autofocus: widget.autofocus,
                  obscureText: widget.obscure,
                  maxLines: widget.obscure ? 1 : widget.maxLines,
                  minLines: widget.minLines,
                  keyboardType: widget.keyboardType,
                  onChanged: widget.onChanged,
                  onSubmitted: widget.onSubmitted,
                  style: style,
                  cursorColor: NovaColors.indigo,
                  decoration: InputDecoration(
                    isDense: true,
                    border: InputBorder.none,
                    contentPadding: const EdgeInsets.symmetric(vertical: 12),
                    hintText: widget.placeholder,
                    hintStyle: style.copyWith(color: NovaColors.placeholder),
                  ),
                ),
              ),
            ),
            if (widget.trailing != null) widget.trailing!,
          ]),
        ),
        ),
        if (widget.error != null || widget.hint != null) ...[
          const SizedBox(height: 6),
          Text(widget.error ?? widget.hint!,
              style: NovaText.caption.copyWith(color: err ? NovaColors.danger : NovaColors.muted)),
        ],
      ],
    );
  }
}

/// Outcome tags.
enum NovaTagKind { done, waiting, stopped, info }

class NovaTag extends StatelessWidget {
  const NovaTag(this.label, {super.key, this.kind = NovaTagKind.done});

  const NovaTag.done({super.key, this.label = 'Done'}) : kind = NovaTagKind.done;
  const NovaTag.waiting({super.key, this.label = 'Waiting'}) : kind = NovaTagKind.waiting;
  const NovaTag.stopped({super.key, this.label = 'Stopped'}) : kind = NovaTagKind.stopped;

  final String label;
  final NovaTagKind kind;

  @override
  Widget build(BuildContext context) {
    final (bg, fg) = switch (kind) {
      NovaTagKind.done => (NovaColors.successTint, NovaColors.success),
      NovaTagKind.waiting => (NovaColors.warningTint, NovaColors.warning),
      NovaTagKind.stopped => (NovaColors.dangerTint, NovaColors.danger),
      NovaTagKind.info => (NovaColors.indigoTint, NovaColors.indigoText),
    };
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
      decoration: BoxDecoration(color: bg, borderRadius: NovaRadii.rPill),
      child: Text(label, style: NovaText.overline.weight(600).copyWith(color: fg)),
    );
  }
}

/// A progress bar (6px, indigo) with real numbers in Data type.
class NovaProgress extends StatelessWidget {
  const NovaProgress({
    super.key,
    required this.value,
    this.title,
    this.numbers,
    this.note,
    this.semanticLabel = 'Progress',
  });

  /// 0..1, or null for "not known yet" (shows an empty track).
  final double? value;
  final String? title;

  /// "412 MB of 1.0 GB" in Data type, at the right of the title.
  final String? numbers;
  final String? note;
  final String semanticLabel;

  @override
  Widget build(BuildContext context) {
    final v = (value ?? 0).clamp(0.0, 1.0);
    return Semantics(
      label: semanticLabel,
      value: value == null ? null : '${(v * 100).round()}%',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          if (title != null || numbers != null) ...[
            Row(children: [
              if (title != null) Expanded(child: Text(title!, style: NovaText.label)),
              if (numbers != null)
                Text(numbers!, style: NovaText.data.copyWith(fontSize: 14, color: NovaColors.muted)),
            ]),
            const SizedBox(height: 8),
          ],
          ClipRRect(
            borderRadius: BorderRadius.circular(3),
            child: SizedBox(
              height: 6,
              width: double.infinity,
              child: ColoredBox(
                color: NovaColors.progressTrack,
                child: Align(
                  alignment: Alignment.centerLeft,
                  child: FractionallySizedBox(
                    widthFactor: v,
                    heightFactor: 1,
                    child: DecoratedBox(
                      decoration: BoxDecoration(
                          color: NovaColors.indigo, borderRadius: BorderRadius.circular(3)),
                    ),
                  ),
                ),
              ),
            ),
          ),
          if (note != null) ...[
            const SizedBox(height: 8),
            Text(note!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
          ],
        ],
      ),
    );
  }
}

/// `outline: 2px; outline-offset: 1px` around a 16px-corner field.
class _OutlinePainter extends CustomPainter {
  _OutlinePainter(this.color);
  final Color? color;

  @override
  void paint(Canvas canvas, Size size) {
    if (color == null) return;
    canvas.drawRRect(
      NovaRadii.rMd.toRRect(Offset.zero & size).inflate(2),
      Paint()
        ..style = PaintingStyle.stroke
        ..strokeWidth = 2
        ..color = color!,
    );
  }

  @override
  bool shouldRepaint(_OutlinePainter old) => old.color != color;
}
