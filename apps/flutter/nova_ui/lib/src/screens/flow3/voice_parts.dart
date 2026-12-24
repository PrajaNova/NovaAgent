// Shared pieces of the voice screens (flow 3): the live voice state with the
// fields the typed model doesn't carry yet, the transcript text with its faint
// tail, and the voice bars.
import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';

/// Icons the voice screens need that the shared set doesn't have.
abstract final class VoiceIcons {
  static final keyboard = NovaIconData('keyboard', const [
    'M4 6h16a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2Z',
    'M6 10h.01M10 10h.01M14 10h.01M18 10h.01M8 14h8',
  ]);
  static final pause = NovaIconData('pause', const [
    'M7 5h2a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1H7a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1Z',
    'M15 5h2a1 1 0 0 1 1 1v12a1 1 0 0 1-1 1h-2a1 1 0 0 1-1-1V6a1 1 0 0 1 1-1Z',
  ]);
}

/// `voice.state` plus three fields that are not in SPEC.md yet (all
/// optional; the screens fall back when they are missing):
/// - `stableChars`: how much of `partial` the recogniser has settled on; the
///   rest is drawn faint.
/// - `spokenChars`: how much of the reply has been spoken; the rest is faint.
/// - `muted`: the microphone is muted in talk mode (`voice.setMuted`).
class LiveVoice {
  const LiveVoice(this.state, {this.stableChars, this.spokenChars, this.muted = false});

  final VoiceState state;
  final int? stableChars, spokenChars;
  final bool muted;

  static const idle = LiveVoice(VoiceState());

  factory LiveVoice.fromMap(JsonMap m) => LiveVoice(
    VoiceState.fromMap(m),
    stableChars: m['stableChars'] is int ? m['stableChars'] as int : null,
    spokenChars: m['spokenChars'] is int ? m['spokenChars'] as int : null,
    muted: m['muted'] == true,
  );

  String get phase => state.phase;
}

/// Watches `voice.state` with the extra fields above.
Stream<LiveVoice> watchLiveVoice(NovaHost host) => host.watchTopic('voice.state').map((d) => LiveVoice.fromMap(asMap(d)));

/// Splits [text] into the settled part (ink) and the tail (faint). [at] is a
/// character index from the host; without it the last [tailWords] words are
/// the tail.
(String, String) splitTail(String text, {int? at, int tailWords = 2}) {
  if (at != null) {
    final i = at.clamp(0, text.length);
    return (text.substring(0, i), text.substring(i));
  }
  if (tailWords <= 0) return (text, '');
  final words = RegExp(r'\S+\s*').allMatches(text).toList();
  if (words.length <= tailWords) return ('', text);
  final i = words[words.length - tailWords].start;
  return (text.substring(0, i), text.substring(i));
}

/// Plain text from a short Markdown reply, for the big Talk transcript.
String plainReply(String markdown) =>
    markdown.replaceAll(RegExp(r'[*_`#>]+'), '').replaceAll(RegExp(r'\[([^\]]*)\]\([^)]*\)'), r'$1').replaceAll(RegExp(r'\s+'), ' ').trim();

/// The text of the newest reply in [state], or null.
String? lastReplyText(ChatState state) {
  for (final it in state.items.reversed) {
    if (it is AgentItem) {
      final c = it.card;
      final t = switch (c) {
        StreamCard() => c.text,
        AnswerCard() => c.text,
        DoneCard() => c.text,
        FallbackCard() => c.message,
        _ => '',
      };
      return t.trim().isEmpty ? null : plainReply(t);
    }
  }
  return null;
}

/// The newest agent item, or null.
AgentItem? lastAgent(ChatState state) {
  for (final it in state.items.reversed) {
    if (it is AgentItem) return it;
  }
  return null;
}

/// A transcript line: settled words in ink, the rest in Faint.
class Transcript extends StatelessWidget {
  const Transcript({super.key, required this.ink, required this.faint, required this.style});

  final String ink, faint;
  final TextStyle style;

  @override
  Widget build(BuildContext context) => Text.rich(
    TextSpan(
      children: [
        TextSpan(text: ink),
        if (faint.isNotEmpty)
          TextSpan(
            text: faint,
            style: const TextStyle(color: NovaColors.faint),
          ),
      ],
    ),
    style: style,
  );
}

/// Voice bars whose height follows [level] (0..1, from `voice.levels`): at
/// rest they sit at 35% of their height, at full voice they reach it. Under
/// Reduce Motion they stand still at full height, as on the canvas.
class VoiceBars extends StatelessWidget {
  const VoiceBars({
    super.key,
    required this.level,
    required this.heights,
    required this.width,
    required this.gap,
    required this.color,
    this.opacities,
    this.active = true,
  });

  final double level;
  final List<double> heights;
  final double width, gap;
  final Color color;
  final List<double>? opacities;

  /// False while nothing is heard or spoken: the bars rest low.
  final bool active;

  @override
  Widget build(BuildContext context) {
    final reduced = NovaMotion.reduced(context);
    final shaped = active ? (level * 3).clamp(0.0, 1.0) : 0.0;
    final scale = reduced ? 1.0 : 0.35 + 0.65 * shaped;
    return ExcludeSemantics(
      child: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          for (var i = 0; i < heights.length; i++) ...[
            if (i > 0) SizedBox(width: gap),
            AnimatedContainer(
              duration: reduced ? Duration.zero : const Duration(milliseconds: 90),
              curve: Curves.easeOut,
              width: width,
              height: heights[i] * scale,
              decoration: BoxDecoration(
                color: color.withValues(alpha: color.a * (opacities?[i] ?? 1)),
                borderRadius: BorderRadius.circular(width / 2),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
