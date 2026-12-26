import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../markdown/markdown_view.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/chat.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'host_ext.dart';
import 'sheets.dart';

/// One item of a chat: the person's bubble or NovaAgent's reply with its
/// tool lines or steps, the reply text, cards, files and stats. Exposed for
/// other screens (bubble previews) to reuse.
class ChatItemView extends StatelessWidget {
  const ChatItemView({super.key, required this.item, required this.state, this.skillNames = const {}, this.onPrefill});
  final ChatItem item;
  final ChatState state;

  /// Skill id → display name for the label under replies made with a skill.
  final Map<String, String> skillNames;

  /// Puts text in the composer (Reply on a "What did I miss" item).
  final ValueChanged<String>? onPrefill;

  @override
  Widget build(BuildContext context) {
    final it = item;
    switch (it) {
      case UserItem():
        final a = it.attachment;
        return UserMessage(it.text, attachment: a == null ? null : AttachedFileChip(attachment: a));
      case AgentItem():
        return _AgentReply(item: it, state: state, skillNames: skillNames, onPrefill: onPrefill);
    }
  }
}

class _AgentReply extends StatelessWidget {
  const _AgentReply({required this.item, required this.state, required this.skillNames, this.onPrefill});
  final AgentItem item;
  final ChatState state;
  final Map<String, String> skillNames;
  final ValueChanged<String>? onPrefill;

  @override
  Widget build(BuildContext context) {
    final card = item.card;
    final turnId = item.turnId;
    final parts = <Widget>[];
    String? replyText;
    switch (card) {
      case StreamCard():
        final showSteps = card.running && card.toolCard == null && card.failed == null && card.text.isEmpty;
        if (showSteps) {
          parts.add(StepsView(steps: card.steps, waitLine: card.status ?? (card.steps.isEmpty ? 'Working…' : null)));
        } else {
          for (final s in card.steps) {
            if (s.state == 'done') parts.add(ToolDoneLine(s.label));
          }
        }
        if (card.text.trim().isNotEmpty) {
          parts.add(NovaMarkdown(card.text));
          replyText = card.text;
        }
        if (card.digest.isNotEmpty) parts.add(DigestView(sections: card.digest, onReply: onPrefill));
        if (card.toolCard != null) parts.add(ToolCardView(turnId: turnId, card: card.toolCard!, tainted: card.tainted));
        for (final m in card.media) {
          parts.add(MediaFileCard(file: m));
        }
        if (card.failed != null) parts.add(FailureView(turnId: turnId, failure: card.failed!));
        if (card.tainted && !card.running && card.toolCard == null) {
          parts.add(Text(taintedLine(card.steps), style: NovaText.overline.weight(400).copyWith(color: NovaColors.muted)));
        }
        if (!card.running && card.stats != null && card.failed == null) parts.add(ReplyStatsLine(card.stats!.label));
        final skillName = card.skillId == null ? null : skillNames[card.skillId!];
        if (skillName != null && skillName.isNotEmpty) {
          parts.add(Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              NovaIcon(NovaIcons.forSkill(card.skillId!), size: 14, color: NovaColors.muted),
              const SizedBox(width: 6),
              Text(skillName, style: NovaText.overline.copyWith(color: NovaColors.muted)),
            ],
          ));
        }
      case WorkingCard():
        parts.add(StepsView(steps: [TurnStep(card.label.isEmpty ? 'Working' : card.label, 'running')]));
      case AnswerCard():
        parts.add(NovaMarkdown(card.text));
        replyText = card.text;
      case DoneCard():
        parts.add(NovaMarkdown(card.text));
        replyText = card.text;
      case StatusCard():
        parts.add(Text(card.text, style: NovaText.caption.copyWith(color: NovaColors.muted)));
      case FallbackCard():
        parts.add(NovaMarkdown(card.message));
        replyText = card.message;
      case ConfirmCardData() || ChooseContactCard() || NeedsPermissionCard():
        parts.add(ToolCardView(turnId: turnId, card: card, tainted: false));
      case UnknownCard():
        return const SizedBox.shrink();
    }
    final reply = Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        const NovaLogo(size: 22),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisSize: MainAxisSize.min,
            children: [
              for (var i = 0; i < parts.length; i++) ...[if (i > 0) const SizedBox(height: 12), parts[i]],
            ],
          ),
        ),
      ],
    );
    final text = replyText;
    final done = !(card is StreamCard && card.running);
    if (text == null || !done) return reply;
    // Copy, share and read aloud: long-press a finished reply.
    return Semantics(
      onLongPressHint: 'Copy, share or read aloud',
      child: GestureDetector(
        behavior: HitTestBehavior.translucent,
        onLongPress: () => showReplyActions(context, turnId: turnId, text: text),
        child: reply,
      ),
    );
  }
}

/// "This chat read your notifications, so any reply will ask first."
String taintedLine(List<TurnStep> steps) {
  for (final s in steps) {
    final l = s.label;
    if (s.state == 'done' && l.startsWith('Read ')) {
      return 'This chat read ${l.substring(5)}, so any reply will ask first.';
    }
  }
  return 'This chat read outside text, so any reply will ask first.';
}

final _dataPattern = RegExp(r'[\w-]+\.[A-Za-z0-9]{1,5}\b|\b\d{1,2}:\d{2}\b');

/// [label] with file names and times in Data type.
TextSpan dataSpans(String label, {Color? dataColor}) {
  final spans = <InlineSpan>[];
  var at = 0;
  for (final m in _dataPattern.allMatches(label)) {
    if (m.start > at) spans.add(TextSpan(text: label.substring(at, m.start)));
    spans.add(
      TextSpan(
        text: m.group(0),
        style: NovaText.data.copyWith(fontSize: 13, color: dataColor),
      ),
    );
    at = m.end;
  }
  if (at < label.length) spans.add(TextSpan(text: label.substring(at)));
  return TextSpan(children: spans);
}

/// A tool NovaAgent ran: caption line with a green check; file names and
/// times in Data type ("Read lease-2026.pdf", "Set a timer · 10:00").
class ToolDoneLine extends StatelessWidget {
  const ToolDoneLine(this.label, {super.key});
  final String label;

  @override
  Widget build(BuildContext context) => Semantics(
    label: 'Done: $label',
    excludeSemantics: true,
    child: Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Padding(
          padding: const EdgeInsets.only(top: 2, right: 6),
          child: NovaIcon(NovaIcons.check, size: 14, color: NovaColors.success, strokeWidth: 2.4),
        ),
        Flexible(
          child: Text.rich(
            dataSpans(label, dataColor: NovaColors.muted),
            style: NovaText.caption.copyWith(color: NovaColors.muted),
          ),
        ),
      ],
    ),
  );
}

/// Steps of a running turn: done (green check, muted), running (spinner,
/// ink), to do (empty ring), then one honest line about the wait.
class StepsView extends StatelessWidget {
  const StepsView({super.key, required this.steps, this.waitLine});
  final List<TurnStep> steps;
  final String? waitLine;

  @override
  Widget build(BuildContext context) => Semantics(
    liveRegion: true,
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      mainAxisSize: MainAxisSize.min,
      children: [
        for (var i = 0; i < steps.length; i++) ...[if (i > 0) const SizedBox(height: 14), _step(steps[i])],
        if (waitLine != null) ...[
          if (steps.isNotEmpty) const SizedBox(height: 16),
          Text(waitLine!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
        ],
      ],
    ),
  );

  Widget _step(TurnStep s) {
    final running = s.state == 'running';
    final Widget mark = switch (s.state) {
      'done' => NovaIcon(NovaIcons.check, size: 16, color: NovaColors.success, strokeWidth: 2.4),
      'running' => const NovaSpinner(size: 16),
      _ => Container(
        width: 16,
        height: 16,
        decoration: BoxDecoration(
          shape: BoxShape.circle,
          border: Border.all(color: NovaColors.switchOff, width: 2),
        ),
      ),
    };
    final style = running ? NovaText.labelMedium : NovaText.label.weight(400).copyWith(color: NovaColors.muted);
    final word = switch (s.state) {
      'done' => 'Done',
      'running' => 'Now',
      _ => 'Next',
    };
    return Semantics(
      label: '$word: ${s.label}',
      excludeSemantics: true,
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          mark,
          const SizedBox(width: 10),
          Flexible(
            child: Text.rich(dataSpans(s.label, dataColor: NovaColors.ink), style: style),
          ),
        ],
      ),
    );
  }
}

/// Shows a refused tap honestly.
void showRefusal(BuildContext context, String? reason) => showNovaSnackbar(context, refusalText(reason));

/// The card a turn is waiting on: confirm (once / always / no), choose a
/// contact, or a permission request. All taps arm 600 ms after the card
/// appears (and again when native re-stamps `shownAtMs` on resume).
class ToolCardView extends StatelessWidget {
  const ToolCardView({super.key, required this.turnId, required this.card, required this.tainted});
  final String turnId;
  final ChatCard card;
  final bool tainted;

  Future<void> _confirm(BuildContext context, NovaHost host, String cardId, String choice) async {
    try {
      final r = await host.chatConfirm(turnId: turnId, cardId: cardId, choice: choice);
      if (!context.mounted) return;
      if (!r.accepted) {
        showRefusal(context, r.reason);
      } else if (r.saved) {
        showNovaSnackbar(context, "Saved. NovaAgent won't ask again for this.");
      }
    } on PlatformException catch (e) {
      if (context.mounted) showRefusal(context, e.message);
    }
  }

  Future<void> _guarded(BuildContext context, Future<void> Function() call) async {
    try {
      await call();
    } on PlatformException catch (e) {
      if (context.mounted) showRefusal(context, e.code == 'refused' ? e.message : null);
    }
  }

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    final c = card;
    switch (c) {
      case ConfirmCardData() when c.danger:
        return DangerConfirmCard(
          title: c.title.endsWith(c.target) && c.target.isNotEmpty
              ? c.title.substring(0, c.title.length - c.target.length).trimRight()
              : c.title,
          lines: c.lines,
          verb: c.verb,
          shownAtMs: c.shownAtMs,
          onKeep: () => host.chatCancelCard(turnId),
          onDelete: () => _confirm(context, host, c.id, 'once'),
        );
      case ConfirmCardData():
        final t = c.target;
        final title = t.isNotEmpty && c.title.endsWith(t) ? c.title.substring(0, c.title.length - t.length).trimRight() : c.title;
        return ConfirmCard(
          title: title,
          target: title == c.title ? null : t,
          lines: c.lines,
          verb: c.verb,
          alwaysLabel: c.alwaysLabel,
          note: tainted ? 'This chat read outside text, so actions here ask first.' : null,
          shownAtMs: c.shownAtMs,
          onNo: () => host.chatCancelCard(turnId),
          onOnce: () => _confirm(context, host, c.id, 'once'),
          onAlways: () => _confirm(context, host, c.id, 'always'),
        );
      case ChooseContactCard():
        return ArmedCard(
          shownAtMs: c.shownAtMs,
          label: 'Choose a contact',
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text('Which one?', style: NovaText.caption.copyWith(color: NovaColors.muted)),
              for (final o in c.options) ...[
                const SizedBox(height: 8),
                NovaButton.outlined(
                  label: o.label.isEmpty ? '${o.name} · ${o.number}' : '${o.name} · ${o.label}',
                  expand: true,
                  onPressed: () => _guarded(context, () => host.chatPickContact(turnId, o, cardId: c.id)),
                ),
              ],
              const SizedBox(height: 8),
              NovaButton.text(label: 'Cancel', onPressed: () => host.chatCancelCard(turnId)),
            ],
          ),
        );
      case NeedsPermissionCard():
        return ArmedCard(
          shownAtMs: c.shownAtMs,
          label: 'Permission needed',
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            mainAxisSize: MainAxisSize.min,
            children: [
              Text(c.message, style: NovaText.body),
              const SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: NovaButton.outlined(label: 'Not now', expand: true, onPressed: () => host.chatCancelCard(turnId)),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: NovaButton.filled(
                      label: 'Allow access',
                      expand: true,
                      onPressed: () => _guarded(context, () => host.chatRequestPermission(turnId, c.permission, cardId: c.id)),
                    ),
                  ),
                ],
              ),
            ],
          ),
        );
      default:
        return const SizedBox.shrink();
    }
  }
}

/// A lite card whose buttons ignore taps for 600 ms after it appears (and
/// again when [shownAtMs] changes).
class ArmedCard extends StatefulWidget {
  const ArmedCard({super.key, required this.child, required this.shownAtMs, required this.label, this.armDelay = NovaMotion.confirmArm});
  final Widget child;
  final int shownAtMs;
  final String label;
  final Duration armDelay;

  @override
  State<ArmedCard> createState() => _ArmedCardState();
}

class _ArmedCardState extends State<ArmedCard> {
  bool _armed = false;
  Timer? _t;

  @override
  void initState() {
    super.initState();
    _arm();
  }

  @override
  void didUpdateWidget(ArmedCard old) {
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

  @override
  Widget build(BuildContext context) => Semantics(
    container: true,
    label: widget.label,
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 440),
      child: LiteCard(
        child: AbsorbPointer(absorbing: !_armed, child: widget.child),
      ),
    ),
  );
}

/// The delete confirm card: what will be deleted (name in bold, then a
/// preview), "This can't be undone.", Keep it / Delete. Never Always allow.
class DangerConfirmCard extends StatelessWidget {
  const DangerConfirmCard({
    super.key,
    required this.title,
    this.lines = const [],
    this.verb = 'Delete',
    this.shownAtMs = 0,
    this.onKeep,
    this.onDelete,
    this.armDelay = NovaMotion.confirmArm,
  });
  final String title;
  final List<String> lines;
  final String verb;
  final int shownAtMs;
  final VoidCallback? onKeep, onDelete;
  final Duration armDelay;

  @override
  Widget build(BuildContext context) => ArmedCard(
    shownAtMs: shownAtMs,
    label: 'Confirm card',
    armDelay: armDelay,
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(title, style: NovaText.caption.copyWith(color: NovaColors.muted)),
        for (var i = 0; i < lines.length; i++) ...[
          const SizedBox(height: 12),
          Text(lines[i], style: i == 0 ? NovaText.bodyLg.weight(600) : novaSans(14, 20, 400).copyWith(color: NovaColors.ink2)),
        ],
        const SizedBox(height: 12),
        Text("This can't be undone.", style: NovaText.caption.copyWith(color: NovaColors.muted)),
        const SizedBox(height: 12),
        Row(
          children: [
            Expanded(
              child: NovaButton.outlined(label: 'Keep it', expand: true, onPressed: onKeep),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: NovaButton.danger(label: verb, expand: true, onPressed: onDelete),
            ),
          ],
        ),
      ],
    ),
  );
}

/// A failed turn: the message in danger red, Try again, and the fix the
/// core suggests (Model settings / Use the default model).
class FailureView extends StatelessWidget {
  const FailureView({super.key, required this.turnId, required this.failure});
  final String turnId;
  final TurnFailure failure;

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    final f = failure;
    return Semantics(
      liveRegion: true,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(f.message, style: NovaText.body.copyWith(color: NovaColors.danger)),
          if (f.retryable || f.action != null) ...[
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                if (f.retryable) NovaButton.tonal(label: 'Try again', icon: NovaIcons.retry, onPressed: () => host.chatRetry(turnId)),
                if (f.action == 'OPEN_PHONE_BRAIN_SETTINGS')
                  NovaButton.outlined(
                    label: 'Model settings',
                    // Native answers with nav.openModels; NovaApp opens Model settings.
                    onPressed: () => host.chatFailureAction(f.action!),
                  ),
                if (f.action == 'USE_DEFAULT_MODEL')
                  NovaButton.outlined(label: 'Use the default model', onPressed: () => host.chatFailureAction(f.action!)),
              ],
            ),
          ],
        ],
      ),
    );
  }
}

/// A file NovaAgent made or found: icon (or thumbnail for a picture), name
/// in Data type, where it is, Open and Share.
class MediaFileCard extends StatefulWidget {
  const MediaFileCard({super.key, required this.file});
  final MediaFile file;

  @override
  State<MediaFileCard> createState() => _MediaFileCardState();
}

class _MediaFileCardState extends State<MediaFileCard> {
  Future<FileThumbnail>? _thumb;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_thumb == null && widget.file.mime.startsWith('image/')) {
      _thumb = context.host.filesThumbnail(widget.file.path, 96).catchError((_) => const FileThumbnail(status: 'invalid'));
    }
  }

  Future<void> _run(Future<bool> Function() f, String failText) async {
    var ok = false;
    try {
      ok = await f();
    } on PlatformException {
      ok = false;
    }
    if (!ok && mounted) showNovaSnackbar(context, failText);
  }

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    final m = widget.file;
    final icon = NovaIcon(m.mime.startsWith('image/') ? NovaIcons.image : NovaIcons.file, size: 24, color: NovaColors.indigo);
    final leading = _thumb == null
        ? icon
        : FutureBuilder<FileThumbnail>(
            future: _thumb,
            builder: (context, snap) {
              final b = snap.data?.bytes;
              if (snap.data?.status != 'ok' || b == null) return icon;
              return ClipRRect(
                borderRadius: NovaRadii.rSm,
                child: Image.memory(Uint8List.fromList(b), width: 40, height: 40, fit: BoxFit.cover, semanticLabel: m.name),
              );
            },
          );
    return ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 440),
      child: LiteCard(
        padding: const EdgeInsets.fromLTRB(14, 8, 4, 8),
        child: Row(
          children: [
            leading,
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(m.name, style: NovaText.data, overflow: TextOverflow.ellipsis),
                  if (m.sizeLabel.isNotEmpty) Text(m.sizeLabel, style: NovaText.overline.weight(400).copyWith(color: NovaColors.muted)),
                ],
              ),
            ),
            const SizedBox(width: 12),
            CompactButton(
              label: 'Open',
              semanticLabel: 'Open ${m.name}',
              onPressed: () => _run(() => host.filesOpen(path: m.path, mime: m.mime, name: m.name), "Couldn't open ${m.name}."),
            ),
            NovaIconButton(
              icon: NovaIcons.share,
              semanticLabel: 'Share ${m.name}',
              onPressed: () => _run(() => host.filesShare(path: m.path, mime: m.mime, name: m.name), "Couldn't share ${m.name}."),
            ),
          ],
        ),
      ),
    );
  }
}

/// "What did I miss": one lite card per group (Messages, Calendar, …), two
/// columns when there is room.
class DigestView extends StatelessWidget {
  const DigestView({super.key, required this.sections, this.onReply});
  final List<DigestSection> sections;
  final ValueChanged<String>? onReply;

  static NovaIconData _icon(String kind) => switch (kind) {
    'messages' => NovaIcons.message,
    'calendar' => NovaIcons.calendar,
    'email' => NovaIcons.message,
    _ => NovaIcons.bell,
  };

  Widget _section(DigestSection s) => LiteCard(
    padding: const EdgeInsets.fromLTRB(16, 16, 16, 4),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Semantics(
          header: true,
          child: Row(
            children: [
              NovaIcon(_icon(s.kind), size: 16, color: NovaColors.indigo),
              const SizedBox(width: 8),
              Text(s.title, style: NovaText.caption.weight(600).copyWith(color: NovaColors.ink2)),
            ],
          ),
        ),
        const SizedBox(height: 8),
        for (final it in s.items)
          Container(
            padding: const EdgeInsets.symmetric(vertical: 12),
            decoration: const BoxDecoration(
              border: Border(top: BorderSide(color: NovaColors.line)),
            ),
            child: Row(
              children: [
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(it.title, style: NovaText.body.weight(600).copyWith(height: 22 / 15)),
                      if (it.text.isNotEmpty) ...[
                        const SizedBox(height: 2),
                        Text(it.text, style: novaSans(14, 20, 400).copyWith(color: NovaColors.muted)),
                      ],
                    ],
                  ),
                ),
                if (it.replyTo != null && onReply != null) ...[
                  const SizedBox(width: 12),
                  CompactButton(
                    label: 'Reply',
                    height: 36,
                    fontSize: 13,
                    semanticLabel: 'Reply to ${it.replyTo}',
                    onPressed: () => onReply!('Reply to ${it.replyTo}: '),
                  ),
                ],
              ],
            ),
          ),
      ],
    ),
  );

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (context, c) {
      final cols = c.maxWidth >= 2 * 280 + 12 ? 2 : 1;
      if (cols == 1) {
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            for (var i = 0; i < sections.length; i++) ...[if (i > 0) const SizedBox(height: 12), _section(sections[i])],
          ],
        );
      }
      return Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          for (var r = 0; r < sections.length; r += 2) ...[
            if (r > 0) const SizedBox(height: 12),
            IntrinsicHeight(
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Expanded(child: _section(sections[r])),
                  const SizedBox(width: 12),
                  Expanded(child: r + 1 < sections.length ? _section(sections[r + 1]) : const SizedBox()),
                ],
              ),
            ),
          ],
        ],
      );
    },
  );
}

/// An attached file as the canvas draws it: icon, name in Data type and the
/// kind ("PDF · 6 pages") under it, on a white chip.
class AttachedFileChip extends StatelessWidget {
  const AttachedFileChip({super.key, required this.attachment, this.loading = false});
  final ChatAttachment attachment;
  final bool loading;

  @override
  Widget build(BuildContext context) {
    final a = attachment;
    return Container(
      padding: const EdgeInsets.fromLTRB(10, 8, 12, 8),
      decoration: BoxDecoration(
        color: NovaColors.outlinedFill,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: NovaColors.line),
      ),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (loading)
            const NovaSpinner(size: 20)
          else
            NovaIcon(a.kind == 'PICTURE' ? NovaIcons.image : NovaIcons.file, size: 20, color: NovaColors.indigo),
          const SizedBox(width: 10),
          Flexible(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(a.name, style: NovaText.data, overflow: TextOverflow.ellipsis),
                if (a.label.isNotEmpty) Text(a.label, style: NovaText.overline.weight(400).copyWith(color: NovaColors.muted)),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

/// A small outlined pill for in-row actions (Open, Get, Reply): drawn
/// [height] tall as on the canvas, inside a 48px touch target.
class CompactButton extends StatelessWidget {
  const CompactButton({super.key, required this.label, required this.onPressed, this.semanticLabel, this.height = 40, this.fontSize = 14});
  final String label;
  final VoidCallback? onPressed;
  final String? semanticLabel;
  final double height, fontSize;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onPressed,
    semanticLabel: semanticLabel ?? label,
    excludeChildSemantics: true,
    builder: (context, s) => Center(
      widthFactor: 1,
      child: Container(
        height: height,
        padding: const EdgeInsets.symmetric(horizontal: 14),
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: s.hovered || s.pressed ? NovaColors.surface : NovaColors.outlinedFill,
          borderRadius: NovaRadii.rPill,
          border: Border.all(color: NovaColors.lineStrong),
        ),
        child: Text(label, style: novaSans(fontSize, 20, 600).copyWith(color: NovaColors.ink)),
      ),
    ),
  );
}
