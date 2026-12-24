import 'dart:async';
import 'dart:ui' show ImageFilter;

import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart' show OuterShadowPainter;
import 'voice_parts.dart';

/// What the voice bubble shows, derived like `BubbleController.look` on
/// Android: a pending confirm card wins, then the voice phase, then a running
/// turn, then the last result.
enum BubbleLook { idle, listening, working, approval, speaking }

/// A Flutter preview of the voice bubble over another app (canvas boards
/// BubbleIdle, BubbleListening, BubbleWorking, Bubble and BubbleResult).
///
/// On Android the real bubble is a native Compose overlay
/// (`ui/bubble/BubbleOverlay.kt`, restyled per apps/flutter/BUBBLE.md); this
/// screen is the reference for iOS/macOS and for screenshots. It reads the
/// same host state the native bubble does: `voice.state`, `voice.levels` and
/// `chat.state`, and its buttons make the same calls.
class BubblePreviewScreen extends StatefulWidget {
  const BubblePreviewScreen({super.key});

  @override
  State<BubblePreviewScreen> createState() => _BubblePreviewScreenState();
}

class _BubblePreviewScreenState extends State<BubblePreviewScreen> {
  NovaHost? _host;
  final _subs = <StreamSubscription<Object?>>[];
  LiveVoice _voice = LiveVoice.idle;
  ChatState _chat = const ChatState();
  VoiceLevels _levels = const VoiceLevels(0, 0);

  /// `undo` of each agent card by key, from the raw `chat.state` (not in the
  /// typed model yet: `{label}`, run with `chat.undo {turnId}`).
  final Map<String, JsonMap?> _undo = {};

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h == _host) return;
    for (final s in _subs) {
      s.cancel();
    }
    _subs.clear();
    _host = h;
    _subs
      ..add(watchLiveVoice(h).listen((v) => _set(() => _voice = v), onError: (Object _) {}))
      ..add(h.chatState.listen((s) => _set(() => _chat = s), onError: (Object _) {}))
      ..add(h.voiceLevels.listen((l) => _set(() => _levels = l), onError: (Object _) {}))
      ..add(h.watchTopic('chat.state').listen(_readUndo, onError: (Object _) {}));
  }

  void _set(VoidCallback f) {
    if (mounted) setState(f);
  }

  void _readUndo(Object? data) {
    final m = asMap(data);
    final raw = m['items'] ?? m['upserts'];
    if (m.containsKey('items')) _undo.clear();
    final list = raw is Map ? raw.values.toList() : asList(raw);
    for (final it in list) {
      final im = asMap(it);
      if (im['type'] != 'agent') continue;
      final u = asMap(im['card'])['undo'];
      _undo['agent:${im['turnId']}'] = u == null ? null : asMap(u);
    }
    _set(() {});
  }

  @override
  void dispose() {
    for (final s in _subs) {
      s.cancel();
    }
    super.dispose();
  }

  BubbleLook get _look {
    final agent = lastAgent(_chat);
    final card = agent?.card;
    final confirm = card is ConfirmCardData || (card is StreamCard && card.toolCard is ConfirmCardData);
    if (confirm) return BubbleLook.approval;
    if (_voice.phase == 'Listening') return BubbleLook.listening;
    if (_voice.phase == 'Speaking') return BubbleLook.speaking;
    if (_chat.running || _voice.phase == 'Thinking') return BubbleLook.working;
    return BubbleLook.idle;
  }

  @override
  Widget build(BuildContext context) {
    final look = _look;
    final agent = lastAgent(_chat);
    final pad = MediaQuery.viewPaddingOf(context);
    final width = MediaQuery.sizeOf(context).width;
    final cardWidth = (width - 32).clamp(0.0, 380.0);
    final card = _card(look, agent);
    return Stack(
      children: [
        Positioned.fill(child: ColoredBox(color: look == BubbleLook.approval ? const Color(0xFFF1F3F8) : const Color(0xFFEEF0F5))),
        Positioned.fill(child: _AnotherApp(dim: look == BubbleLook.approval)),
        if (look == BubbleLook.approval) const Positioned.fill(child: ColoredBox(color: Color.fromRGBO(15, 23, 42, 0.18))),
        if (card != null) Positioned(right: 16, bottom: 116 + pad.bottom, width: cardWidth, child: card),
        if (look == BubbleLook.idle && card == null)
          Positioned(
            right: 96,
            bottom: 50 + pad.bottom,
            child: ExcludeSemantics(
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                decoration: BoxDecoration(color: NovaColors.ink, borderRadius: BorderRadius.circular(14)),
                child: Text('Tap to talk', style: NovaText.overline.copyWith(color: NovaColors.surface)),
              ),
            ),
          ),
        Positioned(right: 20, bottom: 32 + pad.bottom, child: _bubble(look, agent)),
      ],
    );
  }

  Widget _bubble(BubbleLook look, AgentItem? agent) {
    final h = _host!;
    return switch (look) {
      BubbleLook.idle => VoiceBubble(look: look, label: 'NovaAgent voice bubble', onTap: () => h.voiceTapMic()),
      BubbleLook.listening => VoiceBubble(look: look, label: 'Listening, tap to stop', onTap: () => h.voiceTapMic()),
      BubbleLook.working => VoiceBubble(look: look, label: 'Working', onTap: agent == null ? null : () => h.chatStop(agent.turnId)),
      // Approve or refuse on the card (or by voice); the bubble keeps listening.
      BubbleLook.approval => VoiceBubble(look: look, label: 'NovaAgent is listening', onTap: null),
      BubbleLook.speaking => VoiceBubble(look: look, label: 'Speaking, tap to stop', level: _levels.output, onTap: () => h.voiceTapMic()),
    };
  }

  Widget? _card(BubbleLook look, AgentItem? agent) {
    final h = _host!;
    final input = _input(agent);
    switch (look) {
      case BubbleLook.listening:
        final p = _voice.state.partial;
        final (ink, faint) = p.isEmpty ? ('', 'Go ahead, I’m listening.') : splitTail(p, at: _voice.stableChars);
        return BubbleCard(
          header: 'Listening…',
          children: [Transcript(ink: ink, faint: faint, style: novaSans(18, 26, 500))],
        );
      case BubbleLook.working:
        final c = agent?.card;
        final steps = c is StreamCard ? c.steps : const <TurnStep>[];
        return BubbleCard(
          header: input == null ? 'Working…' : 'You said: “$input”',
          children: [
            if (steps.isEmpty) const BubbleSteps([TurnStep('Working on it', 'running')]) else BubbleSteps(steps),
          ],
        );
      case BubbleLook.approval:
        final c = agent!.card;
        final confirm = (c is StreamCard ? c.toolCard : c) as ConfirmCardData;
        return BubbleConfirmCard(
          header: input == null ? null : 'You said: “$input”',
          card: confirm,
          onNo: () => h.chatCancelCard(agent.turnId),
          onOnce: () => h.chatConfirm(turnId: agent.turnId, cardId: confirm.id, choice: 'once'),
          onAlways: () => h.chatConfirm(turnId: agent.turnId, cardId: confirm.id, choice: 'always'),
        );
      case BubbleLook.speaking:
      case BubbleLook.idle:
        final text = agent == null ? null : lastReplyText(_chat);
        if (agent == null || text == null || _chat.running) return null;
        final c = agent.card;
        final failed = c is StreamCard && c.failed != null;
        final undo = _undo[agent.key];
        return BubbleCard(
          header: failed ? 'Could not finish' : 'Done',
          children: [
            Text(failed ? c.failed!.message : text, style: NovaText.bodyLg),
            Row(
              children: [
                Expanded(
                  child: NovaButton.outlined(
                    label: 'Open chat',
                    expand: true,
                    onPressed: () {
                      if (_chat.chatId != null) h.chatOpen(_chat.chatId!);
                      Navigator.of(context).pushNamedAndRemoveUntil(NovaRoutes.chat, (_) => false);
                    },
                  ),
                ),
                if (undo != null) ...[
                  const SizedBox(width: 8),
                  Expanded(
                    child: NovaButton.text(
                      label: str(undo, 'label', 'Undo'),
                      expand: true,
                      onPressed: () => h.invoke('chat.undo', {'turnId': agent.turnId}).catchError((Object _) => null),
                    ),
                  ),
                ],
              ],
            ),
          ],
        );
    }
  }

  String? _input(AgentItem? agent) {
    final c = agent?.card;
    if (c is StreamCard && c.input.isNotEmpty) return c.input;
    for (final it in _chat.items.reversed) {
      if (it is UserItem) return it.text;
    }
    return null;
  }
}

/// The app under the bubble: grey placeholder blocks.
class _AnotherApp extends StatelessWidget {
  const _AnotherApp({this.dim = false});
  final bool dim;

  @override
  Widget build(BuildContext context) {
    Widget block(double widthFactor, double height, double r) => FractionallySizedBox(
      widthFactor: widthFactor,
      alignment: Alignment.centerLeft,
      child: Container(
        height: height,
        decoration: BoxDecoration(color: const Color(0xFFE6E9F2), borderRadius: BorderRadius.circular(r)),
      ),
    );
    final top = MediaQuery.viewPaddingOf(context).top;
    return ExcludeSemantics(
      child: Opacity(
        opacity: dim ? 0.9 : 1,
        child: Padding(
          padding: EdgeInsets.fromLTRB(24, 28 + top, 24, 28),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('Another app', style: NovaText.caption.copyWith(color: NovaColors.muted)),
              for (final (w, h, r) in const [
                (0.6, 28.0, 8.0),
                (1.0, 160.0, 16.0),
                (0.85, 16.0, 8.0),
                (0.7, 16.0, 8.0),
                (1.0, 120.0, 16.0),
                (0.5, 16.0, 8.0),
              ]) ...[const SizedBox(height: 16), block(w, h, r)],
            ],
          ),
        ),
      ),
    );
  }
}

/// The 64px voice bubble: white with the logo (idle), indigo with voice bars
/// (listening, approval, speaking), white with a spinner (working).
class VoiceBubble extends StatelessWidget {
  const VoiceBubble({super.key, required this.look, required this.label, required this.onTap, this.level = 0});
  final BubbleLook look;
  final String label;
  final VoidCallback? onTap;

  /// Output level for the speaking bars.
  final double level;

  @override
  Widget build(BuildContext context) {
    final indigo = look == BubbleLook.listening || look == BubbleLook.approval || look == BubbleLook.speaking;
    final Widget inner = switch (look) {
      BubbleLook.idle => const NovaLogo(size: 30),
      BubbleLook.working => const NovaSpinner(size: 26),
      BubbleLook.speaking => VoiceBars(level: level, heights: const [10, 20, 14], width: 4, gap: 4, color: NovaColors.surface),
      _ => NovaIcon(NovaIcons.talk, size: 26, color: NovaColors.surface, strokeWidth: 2),
    };
    return Pressable(
      onTap: onTap,
      semanticLabel: label,
      excludeChildSemantics: true,
      builder: (context, s) => CustomPaint(
        painter: OuterShadowPainter(const BorderRadius.all(Radius.circular(32)), [
          BoxShadow(
            color: indigo ? const Color.fromRGBO(62, 99, 221, 0.4) : const Color.fromRGBO(15, 23, 42, 0.18),
            offset: const Offset(0, 8),
            blurRadius: 24,
          ),
        ]),
        child: AnimatedContainer(
          duration: NovaMotion.of(context, NovaMotion.medium),
          width: 64,
          height: 64,
          decoration: BoxDecoration(shape: BoxShape.circle, color: indigo ? (s.pressed ? NovaColors.indigoDeep : NovaColors.indigo) : NovaColors.surface),
          alignment: Alignment.center,
          child: inner,
        ),
      ),
    );
  }
}

/// A card that rises above the bubble: 24px corners, 18px padding, white at
/// 94% with a 24px blur ([solid]: plain white, for the confirm card), float
/// shadow. A header line with the 20px logo, then [children] 12px apart.
class BubbleCard extends StatelessWidget {
  const BubbleCard({super.key, this.header, required this.children, this.solid = false, this.semanticLabel});
  final String? header;
  final List<Widget> children;
  final bool solid;
  final String? semanticLabel;

  static const _radius = BorderRadius.all(Radius.circular(24));

  @override
  Widget build(BuildContext context) {
    final parts = [
      if (header != null)
        Row(
          children: [
            const NovaLogo(size: 20),
            const SizedBox(width: 10),
            Expanded(
              child: Text(header!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
            ),
          ],
        ),
      ...children,
    ];
    Widget body = DecoratedBox(
      decoration: BoxDecoration(
        color: solid ? NovaColors.surface : const Color.fromRGBO(255, 255, 255, 0.94),
        borderRadius: _radius,
        border: solid ? null : Border.all(color: NovaColors.liteEdge),
      ),
      child: Padding(
        padding: const EdgeInsets.all(18),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            for (var i = 0; i < parts.length; i++) ...[if (i > 0) const SizedBox(height: 12), parts[i]],
          ],
        ),
      ),
    );
    if (!solid) {
      body = ClipRRect(
        borderRadius: _radius,
        child: BackdropFilter(filter: ImageFilter.blur(sigmaX: 24, sigmaY: 24), child: body),
      );
    }
    return Semantics(
      container: true,
      label: semanticLabel,
      liveRegion: true,
      child: CustomPaint(painter: const OuterShadowPainter(_radius, NovaShadows.float), child: body),
    );
  }
}

/// The bubble's step list: 14px lines 10px apart; done muted with a green
/// check, the running one in ink 500 with a spinner, later ones with a ring.
class BubbleSteps extends StatelessWidget {
  const BubbleSteps(this.steps, {super.key});
  final List<TurnStep> steps;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      for (var i = 0; i < steps.length; i++) ...[if (i > 0) const SizedBox(height: 10), _step(steps[i])],
    ],
  );

  Widget _step(TurnStep s) {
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
    final style = s.state == 'running' ? NovaText.label.weight(500) : NovaText.label.weight(400).copyWith(color: NovaColors.muted);
    final prefix = switch (s.state) {
      'done' => 'Done',
      'running' => 'Now',
      _ => 'Next',
    };
    return Semantics(
      label: '$prefix: ${s.label}',
      excludeSemantics: true,
      child: Row(
        children: [
          mark,
          const SizedBox(width: 10),
          Expanded(child: Text(s.label, style: style)),
        ],
      ),
    );
  }
}

/// The bubble's confirm card: the question (17/24 600), why it asks (14/20
/// muted), No / "[verb] once", and the tonal Always allow at 13px. Taps are
/// ignored for 600 ms after it appears, as in the chat's ConfirmCard.
class BubbleConfirmCard extends StatefulWidget {
  const BubbleConfirmCard({super.key, this.header, required this.card, this.onNo, this.onOnce, this.onAlways});
  final String? header;
  final ConfirmCardData card;
  final VoidCallback? onNo, onOnce, onAlways;

  @override
  State<BubbleConfirmCard> createState() => _BubbleConfirmCardState();
}

class _BubbleConfirmCardState extends State<BubbleConfirmCard> {
  bool _armed = false;
  Timer? _t;

  @override
  void initState() {
    super.initState();
    _arm();
  }

  @override
  void didUpdateWidget(BubbleConfirmCard old) {
    super.didUpdateWidget(old);
    if (old.card.shownAtMs != widget.card.shownAtMs || old.card.id != widget.card.id) _arm();
  }

  void _arm() {
    _t?.cancel();
    _armed = false;
    _t = Timer(NovaMotion.confirmArm, () {
      if (mounted) setState(() => _armed = true);
    });
  }

  @override
  void dispose() {
    _t?.cancel();
    super.dispose();
  }

  VoidCallback? _guard(VoidCallback? f) => f == null ? null : () => _armed ? f() : null;

  @override
  Widget build(BuildContext context) {
    final c = widget.card;
    return BubbleCard(
      header: widget.header,
      solid: true,
      semanticLabel: 'Confirm card',
      children: [
        Text(c.title, style: novaSans(17, 24, 600)),
        for (final l in c.lines) Text(l, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
        Row(
          children: [
            Expanded(
              child: NovaButton.outlined(label: c.danger ? 'Keep it' : 'No', expand: true, onPressed: widget.onNo),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: c.danger
                  ? NovaButton.danger(label: c.verb, expand: true, onPressed: _guard(widget.onOnce))
                  : NovaButton.filled(label: '${c.verb} once', expand: true, onPressed: _guard(widget.onOnce)),
            ),
          ],
        ),
        if (!c.danger && c.alwaysLabel != null) _AlwaysButton(label: c.alwaysLabel!, onTap: _guard(widget.onAlways)),
      ],
    );
  }
}

/// Tonal Always allow at 13px (the bubble card's smaller label).
class _AlwaysButton extends StatelessWidget {
  const _AlwaysButton({required this.label, required this.onTap});
  final String label;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onTap,
    semanticLabel: label,
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      constraints: const BoxConstraints(minHeight: 48),
      padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 8),
      alignment: Alignment.center,
      decoration: BoxDecoration(color: s.hovered || s.pressed ? NovaColors.indigoTintHover : NovaColors.indigoTint, borderRadius: NovaRadii.rPill),
      child: Text(
        label,
        textAlign: TextAlign.center,
        style: NovaText.label.copyWith(fontSize: 13, height: 18 / 13, color: NovaColors.indigoText),
      ),
    ),
  );
}
