import 'dart:async';

import 'package:flutter/foundation.dart' show defaultTargetPlatform, TargetPlatform;
import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/chat.dart';
import '../../widgets/pressable.dart';
import '../flow2/chat_screen.dart' show ChatItemView;
import 'voice_parts.dart';

/// Talk: the full-screen talk mode. Canvas boards Talk (listening),
/// TalkSpeaking and MicDenied are this one screen in different host states.
///
/// On open it checks `perm.status`; with the microphone on it calls
/// `voice.startTalkMode` (unless talk mode is already running), and it ends
/// talk mode when it closes. `voice.state` picks the state, `voice.levels`
/// drives the bars, and a confirm card in `chat.state` shows under the words.
class TalkScreen extends StatefulWidget {
  const TalkScreen({super.key});

  @override
  State<TalkScreen> createState() => _TalkScreenState();
}

class _TalkScreenState extends State<TalkScreen> {
  NovaHost? _host;
  final _subs = <StreamSubscription<Object?>>[];

  LiveVoice? _voice;
  PermStatus? _perm;
  bool _permFailed = false;
  ChatState _chat = const ChatState();
  VoiceLevels _levels = const VoiceLevels(0, 0);
  DownloadState? _pack;

  bool _started = false;
  bool _ended = false;
  bool _requesting = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h == _host) return;
    _cancel();
    _host = h;
    _subs
      ..add(watchLiveVoice(h).listen((v) => _update(() => _voice = v), onError: (Object _) {}))
      ..add(h.permStatusUpdates.listen((p) => _update(() => _perm = p), onError: (Object _) {}))
      ..add(h.chatState.listen((s) => _update(() => _chat = s), onError: (Object _) {}))
      ..add(h.voiceLevels.listen((l) => _update(() => _levels = l), onError: (Object _) {}))
      ..add(h.voicePack.listen((p) => _update(() => _pack = p), onError: (Object _) {}));
    h.permStatus().then((p) => _update(() => _perm = p), onError: (Object _) => _update(() => _permFailed = true));
  }

  void _update(VoidCallback f) {
    if (!mounted) return;
    setState(f);
    _maybeStart();
  }

  /// The microphone may be used: on, or a platform without `perm.*`.
  bool get _micOk => _permFailed || (_perm != null && (!_perm!.supported || _perm!.microphone));
  bool get _micDenied =>
      (!_permFailed && _perm != null && _perm!.supported && !_perm!.microphone) ||
      _voice?.state.message == 'Microphone permission denied';

  void _maybeStart() {
    if (_started || _ended || _voice == null || !_micOk) return;
    if (_pack != null && _pack!.state != 'Ready' && _pack!.state != 'UpdateAvailable') return;
    _started = true;
    if (!_voice!.state.talkMode) _host?.voiceStartTalkMode();
  }

  void _end() {
    if (_ended) return;
    _ended = true;
    if (_started || (_voice?.state.talkMode ?? false)) _host?.voiceEndTalkMode();
  }

  void _leave(String route) {
    _end();
    Navigator.of(context).pushNamedAndRemoveUntil(route, (_) => false);
  }

  Future<void> _openSettings() async {
    final h = _host!;
    setState(() => _requesting = true);
    try {
      final r = await h.permRequest('microphone');
      if (!r.granted && !r.openedSettings) await h.permOpenSettings('appDetails');
      if (r.granted) {
        final p = await h.permStatus();
        _update(() => _perm = p);
      }
    } catch (_) {
      await h.permOpenSettings('appDetails').catchError((Object _) {});
    } finally {
      if (mounted) setState(() => _requesting = false);
    }
  }

  void _toggleMute() {
    final muted = _voice?.muted ?? false;
    _host?.invoke('voice.setMuted', {'muted': !muted}).catchError((Object _) => null);
  }

  void _cancel() {
    for (final s in _subs) {
      s.cancel();
    }
    _subs.clear();
  }

  @override
  void dispose() {
    _end();
    _cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (_micDenied) {
      return _MicDenied(requesting: _requesting, onBack: () => _leave(NovaRoutes.main), onOpenSettings: _openSettings, onType: () => _leave(NovaRoutes.chat));
    }
    final v = _voice ?? LiveVoice.idle;
    final phase = v.phase;
    final speaking = phase == 'Speaking';
    final listening = phase == 'Listening';
    final packMissing = _pack != null && (_pack!.state == 'Missing' || _pack!.state == 'Failed' || _pack!.state == 'Downloading');

    // What the big line says, and how much of it is faint.
    String label;
    String ink = '', faint = '';
    if (packMissing) {
      label = _pack!.state == 'Downloading' ? 'Downloading voice…' : 'Voice is not set up';
      ink = 'Voice needs a one-time download before you can talk.';
    } else if (speaking) {
      label = 'NovaAgent';
      final text = lastReplyText(_chat) ?? '';
      (ink, faint) = v.spokenChars == null ? (text, '') : splitTail(text, at: v.spokenChars);
    } else if (phase == 'Thinking') {
      label = 'Thinking…';
      final heard = v.state.partial.isNotEmpty ? v.state.partial : _lastUserText();
      ink = heard ?? '';
    } else if (listening) {
      label = v.muted ? 'Microphone muted' : 'Listening…';
      if (v.state.partial.isEmpty) {
        faint = v.muted ? 'Unmute to keep talking.' : 'Go ahead, I’m listening.';
      } else {
        (ink, faint) = splitTail(v.state.partial, at: v.stableChars);
      }
    } else {
      label = _voice == null || !_started ? 'Starting…' : 'Listening…';
    }
    if (v.state.message != null && v.state.message!.isNotEmpty && !packMissing) label = v.state.message!;

    final agent = lastAgent(_chat);
    final toolCard = agent?.card is StreamCard ? (agent!.card as StreamCard).toolCard : null;
    final level = speaking ? _levels.output : _levels.input;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        SizedBox(height: MediaQuery.viewPaddingOf(context).top),
        Padding(
          padding: const EdgeInsets.fromLTRB(20, 12, 8, 0),
          child: Row(
            children: [
              Expanded(
                child: Semantics(
                  header: true,
                  child: Text('Talk', style: NovaText.label.copyWith(fontSize: 15, height: 22 / 15)),
                ),
              ),
              NovaIconButton(icon: NovaIcons.close, semanticLabel: 'Close', iconSize: 22, onPressed: () => _leave(NovaRoutes.main)),
            ],
          ),
        ),
        Expanded(
          child: LayoutBuilder(
            builder: (context, c) => SingleChildScrollView(
              child: ConstrainedBox(
                constraints: BoxConstraints(minHeight: c.maxHeight),
                child: Center(
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(maxWidth: 720),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 28),
                      child: Column(
                        mainAxisSize: MainAxisSize.min,
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          Semantics(
                            liveRegion: true,
                            child: Text(label, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
                          ),
                          const SizedBox(height: 16),
                          Semantics(
                            liveRegion: true,
                            child: Transcript(ink: ink, faint: faint, style: _talkLine),
                          ),
                          if (packMissing && _pack!.state != 'Downloading') ...[
                            const SizedBox(height: 24),
                            Align(
                              alignment: Alignment.centerLeft,
                              child: NovaButton.filled(
                                label: 'Set up voice',
                                onPressed: () {
                                  _host?.voicePackDownload();
                                },
                              ),
                            ),
                          ],
                          if (agent != null && toolCard != null) ...[const SizedBox(height: 24), _card(agent, toolCard, (agent.card as StreamCard).tainted)],
                        ],
                      ),
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
        SizedBox(
          height: 120,
          child: Center(
            child: VoiceBars(
              level: level,
              active: (listening && !v.muted) || speaking,
              heights: const [36, 64, 96, 64, 36],
              opacities: const [0.5, 0.75, 1, 0.75, 0.5],
              width: 10,
              gap: 8,
              color: NovaColors.indigo,
            ),
          ),
        ),
        Padding(
          padding: EdgeInsets.fromLTRB(0, 28, 0, 40 + MediaQuery.viewPaddingOf(context).bottom),
          child: Row(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              _RoundButton(icon: VoiceIcons.keyboard, label: 'Type instead', onTap: () => _leave(NovaRoutes.chat)),
              const SizedBox(width: 20),
              if (speaking)
                _RoundButton(icon: VoiceIcons.pause, label: 'Pause', onTap: () => _host?.voiceBargeIn())
              else
                _RoundButton(
                  icon: v.muted ? NovaIcons.mic : NovaIcons.micOff,
                  label: v.muted ? 'Unmute microphone' : 'Mute microphone',
                  toggled: v.muted,
                  onTap: _toggleMute,
                ),
              const SizedBox(width: 20),
              _EndButton(onTap: () => _leave(NovaRoutes.main)),
            ],
          ),
        ),
      ],
    );
  }

  String? _lastUserText() {
    for (final it in _chat.items.reversed) {
      if (it is UserItem) return it.text;
    }
    return null;
  }

  /// The card the turn waits on, as in the chat.
  Widget _card(AgentItem agent, ChatCard card, bool tainted) {
    final h = _host!;
    if (card is! ConfirmCardData) {
      return ChatItemView(
        item: AgentItem(turnId: agent.turnId, card: card),
        state: _chat,
      );
    }
    final t = card.target;
    final title = t.isNotEmpty && card.title.endsWith(t) ? card.title.substring(0, card.title.length - t.length).trimRight() : card.title;
    return Align(
      alignment: Alignment.centerLeft,
      child: ConfirmCard(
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
        onNo: () => h.chatCancelCard(agent.turnId),
        onOnce: () => h.chatConfirm(turnId: agent.turnId, cardId: card.id, choice: 'once'),
        onAlways: () => h.chatConfirm(turnId: agent.turnId, cardId: card.id, choice: 'always'),
      ),
    );
  }
}

/// The Talk transcript: 500 36/46, -0.6.
final _talkLine = novaSans(36, 46, 500, letterSpacing: -0.6);

/// A 60px lite circle with one 22px icon (Type instead, Mute, Pause).
class _RoundButton extends StatelessWidget {
  const _RoundButton({required this.icon, required this.label, required this.onTap, this.toggled});
  final NovaIconData icon;
  final String label;
  final VoidCallback onTap;
  final bool? toggled;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onTap,
    semanticLabel: label,
    tooltip: label,
    toggled: toggled,
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      width: 60,
      height: 60,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: s.hovered || s.pressed || (toggled ?? false) ? NovaColors.surface : NovaColors.lite,
        border: Border.all(color: NovaColors.liteEdge),
      ),
      alignment: Alignment.center,
      child: NovaIcon(icon, size: 22, color: NovaColors.ink2),
    ),
  );
}

/// The dark End pill, 60px tall.
class _EndButton extends StatelessWidget {
  const _EndButton({required this.onTap});
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onTap,
    semanticLabel: 'End',
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      height: 60,
      padding: const EdgeInsets.symmetric(horizontal: 24),
      decoration: BoxDecoration(color: s.hovered || s.pressed ? const Color(0xFF1E293B) : NovaColors.ink, borderRadius: NovaRadii.rPill),
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          NovaIcon(NovaIcons.close, size: 18, color: NovaColors.surface, strokeWidth: 2),
          const SizedBox(width: 8),
          Text(
            'End',
            style: NovaText.label.copyWith(fontSize: 15, height: 22 / 15, color: NovaColors.surface),
          ),
        ],
      ),
    ),
  );
}

/// MicDenied: the microphone is off for NovaAgent.
class _MicDenied extends StatelessWidget {
  const _MicDenied({required this.requesting, required this.onBack, required this.onOpenSettings, required this.onType});
  final bool requesting;
  final VoidCallback onBack, onOpenSettings, onType;

  @override
  Widget build(BuildContext context) {
    final where = switch (defaultTargetPlatform) {
      TargetPlatform.android => 'Android settings',
      TargetPlatform.macOS => 'System Settings',
      _ => 'Settings',
    };
    final pad = MediaQuery.viewPaddingOf(context);
    return LayoutBuilder(
      builder: (context, c) => SingleChildScrollView(
        child: Center(
          child: ConstrainedBox(
            constraints: BoxConstraints(maxWidth: 520, minHeight: c.maxHeight),
            child: IntrinsicHeight(
              child: Padding(
                padding: EdgeInsets.fromLTRB(0, 12 + pad.top, 0, 32 + pad.bottom),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Align(
                      alignment: Alignment.centerLeft,
                      child: Padding(
                        padding: const EdgeInsets.only(left: 8),
                        child: NovaIconButton(icon: NovaIcons.chevronLeft, semanticLabel: 'Back', iconSize: 22, onPressed: onBack),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(28, 24, 28, 0),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Container(
                            width: 56,
                            height: 56,
                            decoration: const BoxDecoration(color: NovaColors.warningTint, shape: BoxShape.circle),
                            alignment: Alignment.center,
                            child: NovaIcon(NovaIcons.micOff, size: 26, color: NovaColors.warning),
                          ),
                          const SizedBox(height: 16),
                          Semantics(header: true, child: Text("NovaAgent can't hear you", style: NovaText.headline)),
                          const SizedBox(height: 22),
                          Text(
                            'The microphone is off for NovaAgent. Turn it on in $where to talk and use the voice bubble.',
                            style: NovaText.label.weight(400).copyWith(color: NovaColors.muted),
                          ),
                          const SizedBox(height: 16),
                          Text(
                            'Listening happens on your device. Nothing you say is sent anywhere.',
                            style: NovaText.caption.copyWith(color: NovaColors.muted),
                          ),
                        ],
                      ),
                    ),
                    const Expanded(child: SizedBox(height: 32)),
                    const SizedBox(height: 32),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 20),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.stretch,
                        children: [
                          NovaButton.filled(
                            label: 'Open settings',
                            expand: true,
                            loading: requesting,
                            loadingLabel: 'Opening settings…',
                            onPressed: onOpenSettings,
                          ),
                          const SizedBox(height: 8),
                          NovaButton.text(label: 'Type instead', expand: true, onPressed: onType),
                        ],
                      ),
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
}
