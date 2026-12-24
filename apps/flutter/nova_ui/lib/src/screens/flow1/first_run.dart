// Shared pieces of the first-run screens (flow 1): the full-screen column,
// the tall call-to-action, canvas icons and byte sizes.
import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/pressable.dart';

/// Route names of the first-run flow.
abstract final class FirstRunRoutes {
  static const welcome = 'Welcome';
  static const chooseModel = 'ChooseModel';
  static const lowMemory = 'LowMemory';
  static const download = 'Download';
  static const voiceSetup = 'VoiceSetup';
}

/// The built-in model first run falls back to ("Use LFM3 1.7B instead").
const kDefaultModelId = 'lfm3_1_7b';

/// The icons as drawn on the first-run boards.
abstract final class FirstRunIcons {
  static final lock = NovaIconData('fr.lock', const [
    'M7 11h10a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2v-6a2 2 0 0 1 2-2Z',
    'M8 11V7a4 4 0 0 1 8 0v4',
  ]);
  static final shieldCheck = NovaIconData('fr.shieldCheck', const [
    'M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10Z',
    'm9 12 2 2 4-4',
  ]);
  static final warning = NovaIconData('fr.warning', const [
    'm21.7 18-8-14a2 2 0 0 0-3.4 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.7-3Z',
    'M12 9v4',
    'M12 17h.01',
  ]);
  static final speaker = NovaIconData('fr.speaker', const [
    'M11 5 6 9H2v6h4l5 4Z',
    'M15.5 8.5a5 5 0 0 1 0 7',
    'M19 5a10 10 0 0 1 0 14',
  ]);
  static final download = NovaIconData('fr.download', const ['M12 3v12', 'm7 10 5 5 5-5', 'M5 21h14'], stroke: 2);
}

/// "1.0 GB", "412 MB" (binary units, one decimal for GB).
String formatBytes(int bytes) {
  const mb = 1024 * 1024;
  const gb = 1024 * mb;
  if (bytes >= gb) return '${(bytes / gb).toStringAsFixed(1)} GB';
  if (bytes >= mb) return '${(bytes / mb).round()} MB';
  return '${(bytes / 1024).round()} KB';
}

/// "3.1" (GB, one decimal) for sentences that already say "GB".
String formatGb(int bytes) => (bytes / (1024 * 1024 * 1024)).toStringAsFixed(1);

/// A full-screen first-run page: a column at most [maxWidth] wide, centred,
/// at least as tall as the screen, scrolling when it doesn't fit. Children
/// may use [Spacer]-like `Expanded` to push the actions to the bottom.
class FirstRunPage extends StatelessWidget {
  const FirstRunPage({super.key, required this.children, this.maxWidth = 480, required this.padding});

  final List<Widget> children;
  final double maxWidth;
  final EdgeInsets padding;

  @override
  Widget build(BuildContext context) {
    final safe = MediaQuery.viewPaddingOf(context);
    return LayoutBuilder(
      builder: (context, c) => SingleChildScrollView(
        child: ConstrainedBox(
          constraints: BoxConstraints(minHeight: c.maxHeight),
          child: Center(
            child: ConstrainedBox(
              constraints: BoxConstraints(maxWidth: maxWidth, minHeight: c.maxHeight),
              child: IntrinsicHeight(
                child: Padding(
                  padding: padding + EdgeInsets.only(top: safe.top, bottom: safe.bottom),
                  child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: children),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// The flexible gap above the actions (`flex: 1; min-height: 32px`).
class FirstRunGap extends StatelessWidget {
  const FirstRunGap({super.key});
  @override
  Widget build(BuildContext context) => const Expanded(child: SizedBox(height: 32));
}

/// The tall indigo call-to-action of Welcome and Choose a model: 56px, 16px
/// label. Shows a spinner and [loadingLabel] while [loading].
class TallCta extends StatelessWidget {
  const TallCta({super.key, required this.label, required this.onPressed, this.loading = false, this.loadingLabel});

  final String label;
  final VoidCallback? onPressed;
  final bool loading;
  final String? loadingLabel;

  @override
  Widget build(BuildContext context) {
    final shown = loading ? (loadingLabel ?? label) : label;
    return Pressable(
      onTap: loading ? null : onPressed,
      semanticLabel: shown,
      excludeChildSemantics: true,
      radius: BorderRadius.circular(28),
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        curve: NovaMotion.curve,
        height: 56,
        alignment: Alignment.center,
        decoration: BoxDecoration(
          color: (s.hovered || s.pressed) ? NovaColors.indigoDeep : NovaColors.indigo,
          borderRadius: BorderRadius.circular(28),
        ),
        child: Row(mainAxisSize: MainAxisSize.min, children: [
          if (loading) ...[
            const NovaSpinner(size: 18, color: NovaColors.surface),
            const SizedBox(width: 10),
          ],
          Text(shown, style: novaSans(16, 24, 600, color: NovaColors.surface)),
        ]),
      ),
    );
  }
}

/// A tinted circle with one icon (warning on Not enough memory, voice bars
/// on Voice setup, the speaker on Downloading).
class TintedIcon extends StatelessWidget {
  const TintedIcon({super.key, required this.icon, required this.color, required this.tint, this.size = 56, this.iconSize = 26});

  final NovaIconData icon;
  final Color color, tint;
  final double size, iconSize;

  @override
  Widget build(BuildContext context) => Align(
        alignment: Alignment.centerLeft,
        child: Container(
          width: size,
          height: size,
          alignment: Alignment.center,
          decoration: BoxDecoration(color: tint, shape: BoxShape.circle),
          child: NovaIcon(icon, size: iconSize, color: color),
        ),
      );
}

/// The back button at the top left of a first-run page (48px, 8px in).
class FirstRunBack extends StatelessWidget {
  const FirstRunBack({super.key, required this.onPressed});
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) => Padding(
        padding: const EdgeInsets.only(left: 8),
        child: Align(
          alignment: Alignment.centerLeft,
          child: NovaIconButton(icon: NovaIcons.chevronLeft, semanticLabel: 'Back', iconSize: 22, onPressed: onPressed),
        ),
      );
}

/// Pops, or opens [fallback] when there is nothing to pop (a board opened
/// on its own).
void firstRunBack(BuildContext context, String fallback) {
  final nav = Navigator.of(context);
  if (nav.canPop()) {
    nav.pop();
  } else {
    nav.pushReplacementNamed(fallback);
  }
}

/// Watches a host stream and keeps its latest value, error and whether
/// anything arrived yet.
class HostWatch<T> extends StatefulWidget {
  const HostWatch({super.key, required this.stream, required this.builder});

  final Stream<T> Function(NovaHost host) stream;
  final Widget Function(BuildContext context, AsyncSnapshot<T> snap) builder;

  @override
  State<HostWatch<T>> createState() => _HostWatchState<T>();
}

class _HostWatchState<T> extends State<HostWatch<T>> {
  NovaHost? _host;
  StreamSubscription<T>? _sub;
  AsyncSnapshot<T> _snap = AsyncSnapshot<T>.waiting();

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h == _host) return;
    _host = h;
    _sub?.cancel();
    _sub = widget.stream(h).listen(
          (v) => setState(() => _snap = AsyncSnapshot.withData(ConnectionState.active, v)),
          onError: (Object e, StackTrace st) => setState(() => _snap = AsyncSnapshot.withError(ConnectionState.active, e, st)),
        );
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.builder(context, _snap);
}

/// The words for a failed host call.
String hostErrorText(Object e) {
  final s = '$e';
  final m = RegExp(r'PlatformException\([^,]*, ([^,]*)').firstMatch(s);
  return (m?.group(1)?.trim().isNotEmpty ?? false) ? m!.group(1)!.trim() : 'Something went wrong. Try again.';
}
