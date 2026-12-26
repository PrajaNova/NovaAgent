import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/composer.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart' show NovaSpinner;
import '../../widgets/surfaces.dart';
import 'chat_items.dart';
import 'sheets.dart';

export 'chat_items.dart' show ChatItemView;
export 'sheets.dart' show PlusMenuScreen, showModelForChat;

/// A sheet the chat opens on start (canvas boards that show one).
enum ChatSheet { none, model, rename, delete }

/// The chat screen. Canvas boards Chat, Working, FileAttached, FileMade,
/// Missed, DeleteConfirm and ModelPicker are this one screen in different
/// host states; everything comes from `chat.state` (with its order/upserts
/// diff applied by NovaHost) and `chat.list`.
class ChatScreen extends StatefulWidget {
  const ChatScreen({super.key, this.openSheet = ChatSheet.none});

  final ChatSheet openSheet;

  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final _text = TextEditingController();
  final _scroll = ScrollController();

  /// Recent values we sent with chat.setQuery: their echoes are ignored so
  /// a late echo can't overwrite newer typing.
  final List<String> _sent = [];
  StreamSubscription<int>? _resets;
  String? _appliedQuery;
  bool _atBottom = true;
  Object? _lastSignature;
  int _lastCount = -1;
  String _title = 'New chat';
  String? _chatId;
  bool _skillsLoaded = false;
  Map<String, String> _skillNames = const {};

  @override
  void initState() {
    super.initState();
    _scroll.addListener(() {
      final p = _scroll.position;
      _atBottom = p.pixels >= p.maxScrollExtent - 80;
    });
    if (widget.openSheet != ChatSheet.none) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _openStartSheet());
    }
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _resets ??= context.host.chatInputReset.listen((_) {
      _appliedQuery = '';
      _text.clear();
    }, onError: (Object _) {});
    if (!_skillsLoaded) {
      _skillsLoaded = true;
      context.host.skillsList().then((skills) {
        if (!mounted) return;
        setState(() => _skillNames = {for (final s in skills) s.id: s.name});
      }, onError: (Object _) {});
    }
  }

  @override
  void dispose() {
    _resets?.cancel();
    _text.dispose();
    _scroll.dispose();
    super.dispose();
  }

  Future<void> _openStartSheet() async {
    if (!mounted) return;
    switch (widget.openSheet) {
      case ChatSheet.model:
        await showModelForChat(context);
      case ChatSheet.rename:
        await showRenameChat(context, chatId: _chatId, title: _title);
      case ChatSheet.delete:
        await showDeleteChat(context, chatId: _chatId, title: _title);
      case ChatSheet.none:
        break;
    }
  }

  void _onChanged(String t) {
    _sent.add(t);
    if (_sent.length > 40) _sent.removeAt(0);
    _appliedQuery = t;
    context.host.chatSetQuery(t);
  }

  void _syncQuery(String query) {
    if (query == _appliedQuery || _sent.contains(query)) return;
    _appliedQuery = query;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || _text.text == query) return;
      _text.value = TextEditingValue(
        text: query,
        selection: TextSelection.collapsed(offset: query.length),
      );
    });
  }

  void _prefill(String text) {
    _onChanged(text);
    _text.value = TextEditingValue(
      text: text,
      selection: TextSelection.collapsed(offset: text.length),
    );
  }

  Future<void> _submit(String text) async {
    _atBottom = true;
    _text.clear();
    _appliedQuery = '';
    try {
      await context.host.chatSubmit(text);
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't send that. Try again.");
    }
  }

  Future<void> _dictate() async {
    final host = context.host;
    try {
      final needsSetup = await host.voiceTapMic();
      if (needsSetup && mounted) context.novaPush('VoiceSetup');
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't start the microphone.");
    }
  }

  /// Follows the newest item while the person is at the bottom (and always
  /// when a new item arrives, such as their own message).
  void _follow(ChatState s) {
    final last = s.items.isEmpty ? null : s.items.last;
    final card = last is AgentItem ? last.card : null;
    final sig = (
      last?.key,
      card is StreamCard
          ? (card.text.length, card.steps.length, card.toolCard != null, card.running, card.media.length, card.failed != null)
          : card,
    );
    final grew = s.items.length != _lastCount;
    if (sig == _lastSignature && !grew) return;
    _lastSignature = sig;
    _lastCount = s.items.length;
    if (!_atBottom && !grew) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !_scroll.hasClients) return;
      final max = _scroll.position.maxScrollExtent;
      final d = NovaMotion.of(context, NovaMotion.slow);
      if (d == Duration.zero) {
        _scroll.jumpTo(max);
      } else {
        _scroll.animateTo(max, duration: d, curve: NovaMotion.curve);
      }
    });
  }

  @override
  Widget build(BuildContext context) => HostStreamBuilder<List<ChatEntry>>(
    stream: (h) => h.chatList,
    initial: const [],
    builder: (context, chats) => HostStreamBuilder<ChatState?>(
      stream: (h) => h.chatState,
      initial: null,
      builder: (context, state) {
        _chatId = state?.chatId;
        _title = chats.where((c) => c.id == state?.chatId).map((c) => c.title).firstOrNull ?? 'New chat';
        if (state != null) {
          _syncQuery(state.query);
          _follow(state);
        }
        return Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _header(context, state),
            Expanded(child: _body(context, state)),
            if (state != null) _composer(context, state),
          ],
        );
      },
    ),
  );

  Widget _header(BuildContext context, ChatState? state) {
    final shell = ShellScope.maybeOf(context);
    final phone = shell != null ? !shell.hasSidebar : isPhoneWidth(context);
    final top = MediaQuery.viewPaddingOf(context).top;
    final chatId = state?.chatId;
    final actions = <Widget>[
      if (chatId != null) ...[
        NovaIconButton(icon: NovaIcons.model, semanticLabel: 'Model for this chat', onPressed: () => showModelForChat(context)),
        NovaIconButton(
          icon: NovaIcons.edit,
          semanticLabel: 'Rename chat',
          onPressed: () => showRenameChat(context, chatId: chatId, title: _title),
        ),
        NovaIconButton(
          icon: NovaIcons.trash,
          semanticLabel: 'Delete chat',
          color: NovaColors.danger,
          onPressed: () => showDeleteChat(context, chatId: chatId, title: _title),
        ),
      ],
    ];
    final lead = phone && shell != null
        ? NovaIconButton(icon: NovaIcons.menu, semanticLabel: 'Menu', iconSize: 22, onPressed: shell.openDrawer)
        : const SizedBox(width: 48, height: 48);
    // Balance the centred title on desktop; on a phone keep the room for it.
    final balance = actions.isEmpty || phone ? 0.0 : 48.0 * (actions.length - 1);
    return Padding(
      padding: EdgeInsets.fromLTRB(8, 12 + top, 8, 4),
      child: Row(
        children: [
          lead,
          SizedBox(width: balance),
          Expanded(
            child: Semantics(
              header: true,
              child: Text(
                _title,
                textAlign: TextAlign.center,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: NovaText.rowTitle.weight(600),
              ),
            ),
          ),
          if (actions.isEmpty) const SizedBox(width: 48) else ...actions,
        ],
      ),
    );
  }

  Widget _body(BuildContext context, ChatState? state) {
    if (state == null) {
      return const Center(child: NovaSpinner(size: 24));
    }
    if (state.items.isEmpty) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(20, 16, 20, 24),
          child: Text(
            state.attachment != null ? 'Ask anything about the file.' : 'Ask NovaAgent anything.',
            textAlign: TextAlign.center,
            style: NovaText.body.copyWith(color: NovaColors.muted),
          ),
        ),
      );
    }
    final items = state.items;
    return ListView.builder(
      controller: _scroll,
      padding: const EdgeInsets.fromLTRB(0, 16, 0, 24),
      itemCount: items.length,
      itemBuilder: (context, i) => NovaColumn(
        key: ValueKey(items[i].key),
        padding: EdgeInsets.fromLTRB(20, i == 0 ? 0 : NovaSpace.message, 20, 0),
        child: ChatItemView(item: items[i], state: state, skillNames: _skillNames, onPrefill: _prefill),
      ),
    );
  }

  Widget _composer(BuildContext context, ChatState state) {
    final host = context.host;
    final working = state.running && !state.toolCardPending;
    String? runningTurn;
    for (final it in state.items.reversed) {
      if (it is AgentItem) {
        runningTurn = it.turnId;
        break;
      }
    }
    final a = state.attachment;
    Widget? attachment;
    if (a != null || state.attaching || state.attachError != null) {
      attachment = Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          if (a != null || state.attaching)
            Row(
              children: [
                Flexible(
                  flex: 3,
                  child: AttachedFileChip(
                    attachment: a ?? const ChatAttachment(name: 'Attaching…', kind: 'TEXT'),
                    loading: a == null,
                  ),
                ),
                if (a != null) ...[
                  const SizedBox(width: 6),
                  NovaIconButton(
                    icon: NovaIcons.close,
                    semanticLabel: 'Remove file',
                    iconSize: 18,
                    color: NovaColors.muted,
                    onPressed: () => host.attachRemove(),
                  ),
                  Expanded(
                    flex: 2,
                    child: Align(
                      alignment: Alignment.centerRight,
                      child: FittedBox(
                        fit: BoxFit.scaleDown,
                        child: NovaButton.text(label: 'Summarise', onPressed: () => host.attachSummarise()),
                      ),
                    ),
                  ),
                ],
              ],
            ),
          if (state.attachError != null)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(state.attachError!, style: NovaText.caption.copyWith(color: NovaColors.danger)),
            ),
        ],
      );
    }
    final turn = runningTurn;
    return HostStreamBuilder<VoiceState>(
      stream: (h) => h.voiceState,
      initial: const VoiceState(),
      builder: (context, voice) {
        final listening = voice.phase == 'Listening' && !voice.talkMode;
        final skill = state.skill;
        final hint = skill?.hint;
        return ComposerDock(
          child: Composer(
            mode: working ? ComposerMode.working : ComposerMode.chat,
            controller: _text,
            placeholder: listening
                ? (voice.partial.isEmpty ? 'Listening…' : voice.partial)
                : (hint != null && hint.isNotEmpty ? hint : null),
            onChanged: _onChanged,
            onSubmit: _submit,
            onDictate: _dictate,
            onTalk: () => context.novaPush(NovaRoutes.talk),
            onStop: turn == null ? null : () => host.chatStop(turn),
            attachment: attachment,
            above: skill == null ? null : SkillChip(skill: skill, onRemove: () => host.chatSetSkill(null)),
          ),
        );
      },
    );
  }
}
