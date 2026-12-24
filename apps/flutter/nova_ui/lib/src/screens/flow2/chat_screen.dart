import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/chat.dart';
import '../../widgets/composer.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import '../../widgets/surfaces.dart';

/// The chat screen. Canvas boards Chat, Working, FileAttached, Missed and
/// DeleteConfirm are this one screen in different host states.
class ChatScreen extends StatelessWidget {
  const ChatScreen({super.key});

  @override
  Widget build(BuildContext context) => HostStreamBuilder<List<ChatEntry>>(
        stream: (h) => h.chatList,
        initial: const [],
        builder: (context, chats) => HostStreamBuilder<ChatState>(
          stream: (h) => h.chatState,
          initial: const ChatState(),
          builder: (context, state) {
            final title = chats.where((c) => c.id == state.chatId).map((c) => c.title).firstOrNull ?? 'New chat';
            return _ChatBody(state: state, title: title);
          },
        ),
      );
}

class _ChatBody extends StatelessWidget {
  const _ChatBody({required this.state, required this.title});
  final ChatState state;
  final String title;

  Future<void> _rename(BuildContext context) async {
    final c = TextEditingController(text: title);
    await showNovaSheet<void>(
      context,
      alert: true,
      title: 'Rename chat',
      builder: (ctx) => Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        NovaTextField(label: 'Chat name', controller: c, autofocus: true),
        const SizedBox(height: 16),
        Row(children: [
          Expanded(child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: () => Navigator.pop(ctx))),
          const SizedBox(width: 8),
          // Renaming is not in NovaHost yet; Save closes the dialog.
          Expanded(child: NovaButton.filled(label: 'Save', expand: true, onPressed: () => Navigator.pop(ctx))),
        ]),
      ]),
    );
    c.dispose();
  }

  Future<void> _delete(BuildContext context) => showNovaSheet<void>(
        context,
        alert: true,
        title: 'Delete this chat?',
        builder: (ctx) => Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          Text('“$title” will be removed. You can’t undo this.', style: NovaText.bubble.copyWith(color: NovaColors.muted)),
          const SizedBox(height: 16),
          Row(children: [
            Expanded(child: NovaButton.outlined(label: 'Keep it', expand: true, onPressed: () => Navigator.pop(ctx))),
            const SizedBox(width: 8),
            Expanded(
              child: NovaButton.danger(
                label: 'Delete',
                expand: true,
                onPressed: () {
                  Navigator.pop(ctx);
                  ctx.host.chatDelete(state.chatId);
                  context.novaGo(NovaRoutes.main);
                },
              ),
            ),
          ]),
        ]),
      );

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    final working = state.running && !state.toolCardPending;
    final turnId = state.items.isEmpty ? null : state.items.last.turnId;
    final a = state.attachment;
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      NovaTopBar(title: title, actions: [
        NovaIconButton(icon: NovaIcons.edit, semanticLabel: 'Rename chat', onPressed: () => _rename(context)),
        NovaIconButton(icon: NovaIcons.trash, semanticLabel: 'Delete chat', color: NovaColors.danger, onPressed: () => _delete(context)),
      ]),
      Expanded(
        child: ListView(
          reverse: false,
          padding: EdgeInsets.zero,
          children: [
            NovaColumn(
              padding: const EdgeInsets.fromLTRB(20, 16, 20, 24),
              child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                for (var i = 0; i < state.items.length; i++) ...[
                  if (i > 0) const SizedBox(height: NovaSpace.message),
                  ChatItemView(item: state.items[i], state: state),
                ],
              ]),
            ),
          ],
        ),
      ),
      ComposerDock(
        child: Composer(
          mode: working ? ComposerMode.working : ComposerMode.chat,
          onSubmit: (t) => host.chatSubmit(t),
          onDictate: () => host.voiceTapMic(),
          onTalk: () => context.novaPush(NovaRoutes.talk),
          onStop: turnId == null ? null : () => host.chatStop(turnId),
          attachment: a == null
              ? null
              : AttachmentChip(
                  name: a.name,
                  detail: a.label.isEmpty ? null : a.label,
                  icon: a.kind == 'PICTURE' ? NovaIcons.image : NovaIcons.file,
                  onRemove: () => host.attachRemove(),
                ),
        ),
      ),
    ]);
  }
}

/// One item of a chat: the person's bubble or NovaAgent's reply with its
/// tool lines, steps, card and stats. Exposed for other screens (bubble
/// previews, Missed) to reuse.
class ChatItemView extends StatelessWidget {
  const ChatItemView({super.key, required this.item, required this.state});
  final ChatItem item;
  final ChatState state;

  @override
  Widget build(BuildContext context) {
    final it = item;
    switch (it) {
      case UserItem():
        return UserMessage(
          it.text,
          attachment: it.attachment == null ? null : AttachmentChip(name: it.attachment!.name, detail: it.attachment!.label),
        );
      case AgentItem():
        return _agent(context, it);
    }
  }

  Widget _agent(BuildContext context, AgentItem it) {
    final host = context.host;
    final card = it.card;
    switch (card) {
      case StreamCard():
        final done = [for (final s in card.steps) if (s.state == 'done') s.label];
        final active = card.steps.any((s) => s.state != 'done');
        final showSteps = card.running && active && card.toolCard == null;
        return AssistantReply(
          toolLines: showSteps ? const [] : done,
          text: card.text,
          stats: card.running ? null : card.stats?.label,
          children: [
            if (showSteps)
              StepList(
                steps: [
                  for (final s in card.steps)
                    (s.label, switch (s.state) { 'done' => NovaStepState.done, 'running' => NovaStepState.running, _ => NovaStepState.todo }),
                ],
                waitLine: card.status,
              )
            else if (card.running && card.text.isEmpty && card.toolCard == null)
              StepList(steps: const [], waitLine: card.status ?? 'Working…'),
            if (card.toolCard != null) _toolCard(context, it.turnId, card.toolCard!, card.tainted),
            for (final m in card.media)
              FileCard(
                name: m.name,
                detail: m.sizeLabel,
                onOpen: () => host.filesOpen(path: m.path, mime: m.mime, name: m.name),
                onShare: () => host.filesShare(path: m.path, mime: m.mime, name: m.name),
              ),
            if (card.failed != null) _failure(host, it.turnId, card.failed!),
          ],
        );
      case WorkingCard():
        return AssistantReply(children: [
          StepList(steps: [(card.label.isEmpty ? 'Working' : card.label, NovaStepState.running)]),
        ]);
      case AnswerCard():
        return AssistantReply(text: card.text);
      case DoneCard():
        return AssistantReply(text: card.text);
      case StatusCard():
        return AssistantReply(children: [Text(card.text, style: NovaText.caption.copyWith(color: NovaColors.muted))]);
      case FallbackCard():
        return AssistantReply(text: card.message);
      case ConfirmCardData() || ChooseContactCard() || NeedsPermissionCard():
        return AssistantReply(children: [_toolCard(context, it.turnId, card, false)]);
      case UnknownCard():
        return const SizedBox.shrink();
    }
  }

  Widget _failure(NovaHost host, String turnId, TurnFailure f) => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text(f.message, style: NovaText.body.copyWith(color: NovaColors.danger)),
          if (f.retryable || f.action != null) ...[
            const SizedBox(height: 8),
            Wrap(spacing: 8, runSpacing: 8, children: [
              if (f.retryable) NovaButton.tonal(label: 'Try again', icon: NovaIcons.retry, onPressed: () => host.chatRetry(turnId)),
              if (f.action == 'OPEN_PHONE_BRAIN_SETTINGS')
                NovaButton.outlined(label: 'Model settings', onPressed: () => host.chatFailureAction(f.action!)),
              if (f.action == 'USE_DEFAULT_MODEL')
                NovaButton.outlined(label: 'Use the default model', onPressed: () => host.chatFailureAction(f.action!)),
            ]),
          ],
        ],
      );

  Widget _toolCard(BuildContext context, String turnId, ChatCard card, bool tainted) {
    final host = context.host;
    switch (card) {
      case ConfirmCardData():
        // "Send text to Mom": the target is shown in bold ink.
        final t = card.target;
        final title = t.isNotEmpty && card.title.endsWith(t) ? card.title.substring(0, card.title.length - t.length).trimRight() : card.title;
        return ConfirmCard(
          title: title,
          target: title == card.title ? null : t,
          lines: card.lines,
          verb: card.verb,
          danger: card.danger,
          alwaysLabel: card.danger ? null : card.alwaysLabel,
          note: card.danger
              ? "This can't be undone."
              : tainted
                  ? 'This chat read outside text, so actions here ask first.'
                  : null,
          shownAtMs: card.shownAtMs,
          onNo: () => host.chatCancelCard(turnId),
          onOnce: () => host.chatConfirm(turnId: turnId, cardId: card.id, choice: 'once'),
          onAlways: () => host.chatConfirm(turnId: turnId, cardId: card.id, choice: 'always'),
        );
      case ChooseContactCard():
        return LiteCard(
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
            Text('Which one?', style: NovaText.caption.copyWith(color: NovaColors.muted)),
            for (final o in card.options) ...[
              const SizedBox(height: 8),
              NovaButton.outlined(
                label: o.label.isEmpty ? '${o.name} · ${o.number}' : '${o.name} · ${o.label}',
                expand: true,
                onPressed: () => host.chatPickContact(turnId, o, cardId: card.id),
              ),
            ],
            const SizedBox(height: 8),
            NovaButton.text(label: 'Cancel', onPressed: () => host.chatCancelCard(turnId)),
          ]),
        );
      case NeedsPermissionCard():
        return LiteCard(
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
            Text(card.message, style: NovaText.body),
            const SizedBox(height: 12),
            Row(children: [
              Expanded(child: NovaButton.outlined(label: 'Not now', expand: true, onPressed: () => host.chatCancelCard(turnId))),
              const SizedBox(width: 8),
              Expanded(
                child: NovaButton.filled(
                  label: 'Allow access',
                  expand: true,
                  onPressed: () => host.chatRequestPermission(turnId, card.permission, cardId: card.id),
                ),
              ),
            ]),
          ]),
        );
      default:
        return const SizedBox.shrink();
    }
  }
}
