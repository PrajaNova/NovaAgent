import 'dart:async';

import 'package:flutter/widgets.dart';

import '../icons/logo.dart';
import '../icons/nova_icons.dart';
import '../markdown/markdown_view.dart';
import '../theme/tokens.dart';
import 'buttons.dart';
import 'pressable.dart' show NovaSpinner;
import 'surfaces.dart';

/// The person's message: a white-glass bubble on the right, at most 80% wide.
class UserMessage extends StatelessWidget {
  const UserMessage(this.text, {super.key, this.attachment});

  final String text;

  /// An attachment chip shown above the text.
  final Widget? attachment;

  @override
  Widget build(BuildContext context) => Align(
        alignment: Alignment.centerRight,
        child: FractionallySizedBox(
          widthFactor: 0.8,
          alignment: Alignment.centerRight,
          child: Align(
            alignment: Alignment.centerRight,
            child: Column(crossAxisAlignment: CrossAxisAlignment.end, mainAxisSize: MainAxisSize.min, children: [
              if (attachment != null) ...[attachment!, const SizedBox(height: 6)],
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
                decoration: BoxDecoration(
                  color: NovaColors.userBubble,
                  borderRadius: NovaRadii.rLg,
                  border: Border.all(color: const Color.fromRGBO(255, 255, 255, 0.9)),
                ),
                child: Text(text, style: NovaText.bubble),
              ),
            ]),
          ),
        ),
      );
}

/// One tool NovaAgent ran: a caption line with a green check. [data] is
/// appended in Data type ("Set a timer · 10:00").
class ToolLine extends StatelessWidget {
  const ToolLine(this.label, {super.key, this.data});

  final String label;
  final String? data;

  /// Splits "Set a timer · 10:00" into label and data when the tail looks
  /// like data (digits, times, sizes, file names).
  factory ToolLine.parse(String line, {Key? key}) {
    final i = line.lastIndexOf(' · ');
    if (i > 0) {
      final tail = line.substring(i + 3);
      if (RegExp(r'[0-9]|\.[a-z0-9]{2,4}$').hasMatch(tail)) {
        return ToolLine(line.substring(0, i), key: key, data: tail);
      }
    }
    return ToolLine(line, key: key);
  }

  @override
  Widget build(BuildContext context) {
    final style = NovaText.caption.copyWith(color: NovaColors.muted);
    return Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Padding(
        padding: const EdgeInsets.only(top: 2, right: 6),
        child: NovaIcon(NovaIcons.check, size: 14, color: NovaColors.success, strokeWidth: 2.4),
      ),
      Flexible(
        child: Text.rich(TextSpan(children: [
          TextSpan(text: label),
          if (data != null) ...[
            const TextSpan(text: ' · '),
            TextSpan(text: data, style: NovaText.data.copyWith(color: NovaColors.muted)),
          ],
        ]), style: style),
      ),
    ]);
  }
}

/// Reply stats under an on-device reply, in Data type:
/// "48 tokens · 21 tok/s · 2.3 s".
class ReplyStatsLine extends StatelessWidget {
  const ReplyStatsLine(this.text, {super.key});
  final String text;

  @override
  Widget build(BuildContext context) => Semantics(
        label: 'Reply stats: $text',
        excludeSemantics: true,
        child: Text(text, style: NovaText.dataSmall.copyWith(color: NovaColors.muted)),
      );
}

/// NovaAgent's reply: plain text beside the 22px logo. Children stack with
/// 12px between them: tool lines, the Markdown text, a card, stats.
class AssistantReply extends StatelessWidget {
  const AssistantReply({
    super.key,
    this.toolLines = const [],
    this.text,
    this.onLink,
    this.children = const [],
    this.stats,
  });

  final List<String> toolLines;

  /// Reply Markdown.
  final String? text;
  final ValueChanged<String>? onLink;

  /// Extra widgets after the text (confirm card, step list, files).
  final List<Widget> children;
  final String? stats;

  @override
  Widget build(BuildContext context) {
    final parts = <Widget>[
      for (final l in toolLines) ToolLine.parse(l),
      if (text != null && text!.trim().isNotEmpty) NovaMarkdown(text!, onLink: onLink),
      ...children,
      if (stats != null) ReplyStatsLine(stats!),
    ];
    return Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
      const NovaLogo(size: 22),
      const SizedBox(width: 12),
      Expanded(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            for (var i = 0; i < parts.length; i++) ...[
              if (i > 0) const SizedBox(height: 12),
              parts[i],
            ],
          ],
        ),
      ),
    ]);
  }
}

/// The confirm card (signature): names the action and target, shows exactly
/// what will be sent, then No (outlined) / "[verb] once" (filled) and
/// "Always allow …" (tonal). [danger] (delete) uses the danger button and
/// never offers Always allow.
///
/// Tap arm: for 600 ms after the card appears (and again after the app
/// resumes, via [shownAtMs] changing) taps on the buttons are ignored, so a
/// tap meant for something else can't approve it. Native re-checks
/// `cardId`/`shownAtMs` in `chat.confirm`.
class ConfirmCard extends StatefulWidget {
  const ConfirmCard({
    super.key,
    required this.title,
    this.target,
    this.lines = const [],
    required this.verb,
    this.alwaysLabel,
    this.danger = false,
    this.note,
    this.onNo,
    this.onOnce,
    this.onAlways,
    this.noLabel,
    this.shownAtMs,
    this.armDelay = NovaMotion.confirmArm,
  });

  /// "Send text to" — [target] ("Mom") is appended in ink and bold.
  final String title;
  final String? target;

  /// What will be sent or done, in Body large.
  final List<String> lines;

  /// "Send": the button reads "Send once" (danger: just "Delete").
  final String verb;
  final String? alwaysLabel;
  final bool danger;

  /// A caption under the lines ("This can't be undone.").
  final String? note;
  final VoidCallback? onNo;
  final VoidCallback? onOnce;
  final VoidCallback? onAlways;

  /// Default "No" (danger: "Keep it").
  final String? noLabel;

  /// Re-arms when it changes (native re-stamps on resume).
  final int? shownAtMs;
  final Duration armDelay;

  @override
  State<ConfirmCard> createState() => _ConfirmCardState();
}

class _ConfirmCardState extends State<ConfirmCard> {
  bool _armed = false;
  Timer? _t;

  @override
  void initState() {
    super.initState();
    _arm();
  }

  @override
  void didUpdateWidget(ConfirmCard old) {
    super.didUpdateWidget(old);
    if (old.shownAtMs != widget.shownAtMs) _arm();
  }

  void _arm() {
    _t?.cancel();
    _armed = widget.armDelay == Duration.zero;
    if (!_armed) {
      _t = Timer(widget.armDelay, () {
        if (mounted) setState(() => _armed = true);
      });
    }
  }

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  VoidCallback? _guard(VoidCallback? f) => f == null ? null : () => _armed ? f() : null;

  @override
  Widget build(BuildContext context) {
    final w = widget;
    final caption = NovaText.caption.copyWith(color: NovaColors.muted);
    return Semantics(
      container: true,
      label: 'Confirm card',
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 440),
        child: LiteCard(
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
            Text.rich(
              TextSpan(children: [
                TextSpan(text: w.title),
                if (w.target != null && w.target!.isNotEmpty) ...[
                  const TextSpan(text: ' '),
                  TextSpan(text: w.target, style: const TextStyle(color: NovaColors.ink).weight(600)),
                ],
              ]),
              style: caption,
            ),
            for (final l in w.lines) ...[
              const SizedBox(height: 12),
              Text(l, style: NovaText.bodyLg),
            ],
            if (w.note != null) ...[
              const SizedBox(height: 12),
              Text(w.note!, style: caption),
            ],
            const SizedBox(height: 12),
            Row(children: [
              Expanded(
                child: NovaButton.outlined(
                  label: w.noLabel ?? (w.danger ? 'Keep it' : 'No'),
                  onPressed: w.onNo,
                  expand: true,
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: w.danger
                    ? NovaButton.danger(label: w.verb, onPressed: _guard(w.onOnce), expand: true)
                    : NovaButton.filled(label: '${w.verb} once', onPressed: _guard(w.onOnce), expand: true),
              ),
            ]),
            if (!w.danger && w.alwaysLabel != null) ...[
              const SizedBox(height: 12),
              NovaButton.tonal(label: w.alwaysLabel!, onPressed: _guard(w.onAlways), expand: true),
            ],
          ]),
        ),
      ),
    );
  }
}

/// A step's state in a [StepList].
enum NovaStepState { done, running, todo }

/// Steps of a running turn: done steps muted with a green check, the running
/// one in ink with a spinner, later ones with an empty ring, then one honest
/// line about the wait.
class StepList extends StatelessWidget {
  const StepList({super.key, required this.steps, this.waitLine});

  final List<(String label, NovaStepState state)> steps;

  /// "Running on your device, so this can take a few seconds."
  final String? waitLine;

  @override
  Widget build(BuildContext context) => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          for (var i = 0; i < steps.length; i++) ...[
            if (i > 0) const SizedBox(height: 14),
            _step(steps[i].$1, steps[i].$2),
          ],
          if (waitLine != null) ...[
            SizedBox(height: steps.isEmpty ? 0 : 18),
            Text(waitLine!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
          ],
        ],
      );

  Widget _step(String label, NovaStepState s) {
    final Widget mark = switch (s) {
      NovaStepState.done => NovaIcon(NovaIcons.check, size: 16, color: NovaColors.success, strokeWidth: 2.4),
      NovaStepState.running => const NovaSpinner(size: 16),
      NovaStepState.todo => Container(
          width: 16,
          height: 16,
          decoration: BoxDecoration(shape: BoxShape.circle, border: Border.all(color: NovaColors.switchOff, width: 2)),
        ),
    };
    final style = s == NovaStepState.running
        ? NovaText.label.weight(500)
        : NovaText.label.weight(400).copyWith(color: NovaColors.muted);
    return Semantics(
      label: '${switch (s) { NovaStepState.done => 'Done', NovaStepState.running => 'Now', NovaStepState.todo => 'Next' }}: $label',
      excludeSemantics: true,
      child: Row(mainAxisSize: MainAxisSize.min, children: [
        mark,
        const SizedBox(width: 10),
        Flexible(child: Text(label, style: style)),
      ]),
    );
  }
}

/// A file NovaAgent made or found: a lite row with the name in Data type and
/// Open / Share.
class FileCard extends StatelessWidget {
  const FileCard({super.key, required this.name, this.detail, this.onOpen, this.onShare});

  final String name;
  final String? detail;
  final VoidCallback? onOpen;
  final VoidCallback? onShare;

  @override
  Widget build(BuildContext context) => ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 440),
        child: LiteCard(
          padding: const EdgeInsets.fromLTRB(16, 8, 8, 8),
          child: Row(children: [
            NovaIcon(NovaIcons.file, size: 22),
            const SizedBox(width: 12),
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, mainAxisSize: MainAxisSize.min, children: [
                Text(name, style: NovaText.data, overflow: TextOverflow.ellipsis),
                if (detail != null) Text(detail!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
              ]),
            ),
            if (onShare != null) NovaIconButton(icon: NovaIcons.share, semanticLabel: 'Share $name', onPressed: onShare),
            if (onOpen != null) NovaButton.text(label: 'Open', onPressed: onOpen),
          ]),
        ),
      );
}
