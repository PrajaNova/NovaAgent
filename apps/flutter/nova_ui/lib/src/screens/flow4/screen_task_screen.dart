import 'dart:ui' show ImageFilter;

import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/lists.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'screen_control_screen.dart';

const _appGround = Color(0xFFEEF0F5);
const _appBlock = Color(0xFFE6E9F2);
const _floatFill = Color.fromRGBO(255, 255, 255, 0.94);

/// A screen task as seen inside NovaAgent (canvas boards TaskRunning and
/// HandBack). On Android the real bar floats over the other app and is
/// native; this is the in-app view of the same `screen.state`: the app in
/// front stands behind as a quiet sketch, with the running bar (Stop) or the
/// hand-back card (Stop task, Continue) on top.
class ScreenTaskScreen extends StatelessWidget {
  const ScreenTaskScreen({super.key});

  @override
  Widget build(BuildContext context) => HostStreamBuilder<ScreenState?>(
        stream: (h) => h.screenStateUpdates,
        initial: null,
        builder: (context, s) {
          if (s == null) return const _Frame(child: Center(child: NovaSpinner(size: 24)));
          final task = s.task;
          if (task == null) return const _NoTask();
          final appName = s.frontLabel ?? s.frontPackage ?? 'Another app';
          final hb = s.handBack;
          return _Frame(
            child: Stack(children: [
              Positioned.fill(child: _AppSketch(name: appName, highlight: hb == null)),
              if (hb == null)
                Positioned(left: 16, right: 16, bottom: 24, child: _RunningBar(label: task, step: s.step))
              else ...[
                Positioned(right: 16, left: 16, bottom: 116, child: _HandBackCard(handBack: hb)),
                const Positioned(right: 20, bottom: 32, child: _BubbleButton()),
              ],
            ]),
          );
        },
      );
}

Future<void> _stop(BuildContext context) async {
  try {
    await context.host.screenStop();
  } catch (_) {}
  if (context.mounted) context.novaGo(NovaRoutes.activity);
}

Future<void> _resume(BuildContext context, {required bool go}) async {
  try {
    await context.host.screenResume(go: go);
  } catch (_) {}
  if (!go && context.mounted) context.novaGo(NovaRoutes.activity);
}

class _Frame extends StatelessWidget {
  const _Frame({required this.child});
  final Widget child;

  @override
  Widget build(BuildContext context) => ColoredBox(
        color: _appGround,
        child: Padding(padding: EdgeInsets.only(bottom: MediaQuery.paddingOf(context).bottom), child: child),
      );
}

/// The app in front, drawn as grey blocks (NovaAgent can't show it).
class _AppSketch extends StatelessWidget {
  const _AppSketch({required this.name, required this.highlight});
  final String name;
  final bool highlight;

  Widget _block(double widthFactor, double height, double radius) => FractionallySizedBox(
        alignment: Alignment.centerLeft,
        widthFactor: widthFactor,
        child: Container(
          height: height,
          decoration: BoxDecoration(color: _appBlock, borderRadius: BorderRadius.circular(radius)),
        ),
      );

  @override
  Widget build(BuildContext context) {
    final top = MediaQuery.paddingOf(context).top;
    return ExcludeSemantics(
      child: Stack(children: [
        Padding(
          padding: EdgeInsets.fromLTRB(24, 28 + top, 24, 0),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(name, style: NovaText.caption.copyWith(color: NovaColors.muted)),
            const SizedBox(height: 16),
            _block(0.6, 28, 8),
            const SizedBox(height: 16),
            _block(1, 160, 16),
            const SizedBox(height: 16),
            _block(0.85, 16, 8),
            const SizedBox(height: 16),
            _block(0.7, 16, 8),
            const SizedBox(height: 16),
            _block(1, 120, 16),
            const SizedBox(height: 16),
            _block(0.5, 16, 8),
          ]),
        ),
        // Where the task is about to tap.
        if (highlight)
          Positioned(
            left: 24,
            top: 210 + top,
            child: Container(
              width: 120,
              height: 44,
              decoration: BoxDecoration(
                borderRadius: NovaRadii.rSm,
                border: Border.all(color: NovaColors.indigo, width: 3, strokeAlign: BorderSide.strokeAlignOutside),
              ),
            ),
          ),
      ]),
    );
  }
}

/// White 94% frosted float, radius 24, float shadow.
class _Float extends StatelessWidget {
  const _Float({required this.child, required this.padding});
  final Widget child;
  final EdgeInsetsGeometry padding;

  static const _radius = BorderRadius.all(Radius.circular(24));

  @override
  Widget build(BuildContext context) => CustomPaint(
        painter: const OuterShadowPainter(_radius, NovaShadows.float),
        child: ClipRRect(
          borderRadius: _radius,
          child: BackdropFilter(
            filter: ImageFilter.blur(sigmaX: 24, sigmaY: 24),
            child: Container(
              padding: padding,
              decoration: BoxDecoration(
                color: _floatFill,
                borderRadius: _radius,
                border: Border.all(color: NovaColors.liteEdge),
              ),
              child: child,
            ),
          ),
        ),
      );
}

class _RunningBar extends StatelessWidget {
  const _RunningBar({required this.label, this.step});
  final String label;
  final int? step;

  @override
  Widget build(BuildContext context) => Align(
        alignment: Alignment.centerRight,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 420),
          child: Semantics(
            container: true,
            label: 'NovaAgent is working',
            liveRegion: true,
            child: _Float(
              padding: const EdgeInsets.fromLTRB(16, 12, 12, 12),
              child: Row(children: [
                const ExcludeSemantics(child: NovaSpinner(size: 20)),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(crossAxisAlignment: CrossAxisAlignment.start, mainAxisSize: MainAxisSize.min, children: [
                    Text(step == null ? 'Screen control' : 'Screen control · step $step',
                        style: novaSans(12, 15, 400, color: NovaColors.muted)),
                    Text(label, style: NovaText.rowTitle.copyWith(height: 19 / 15), maxLines: 2, overflow: TextOverflow.ellipsis),
                  ]),
                ),
                const SizedBox(width: 12),
                _CompactDark(label: 'Stop', onPressed: () => _stop(context)),
              ]),
            ),
          ),
        ),
      );
}

/// The canvas Stop: a dark pill with 16px side padding.
class _CompactDark extends StatelessWidget {
  const _CompactDark({required this.label, required this.onPressed});
  final String label;
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onPressed,
        semanticLabel: label,
        excludeChildSemantics: true,
        builder: (context, s) => Container(
          constraints: const BoxConstraints(minHeight: NovaSpace.target, minWidth: NovaSpace.target),
          padding: const EdgeInsets.symmetric(horizontal: 16),
          alignment: Alignment.center,
          decoration: BoxDecoration(
            color: s.hovered || s.pressed ? const Color(0xFF1E293B) : NovaColors.ink,
            borderRadius: NovaRadii.rPill,
          ),
          child: Text(label, style: NovaText.label.copyWith(color: NovaColors.surface)),
        ),
      );
}

class _HandBackCard extends StatelessWidget {
  const _HandBackCard({required this.handBack});
  final ScreenHandBack handBack;

  @override
  Widget build(BuildContext context) {
    final message = handBack.message.isNotEmpty
        ? handBack.message
        : 'NovaAgent never types passwords, codes or card numbers. Do this part yourself, then tap Continue.';
    return Align(
      alignment: Alignment.centerRight,
      child: ConstrainedBox(
        constraints: const BoxConstraints(maxWidth: 380),
        child: Semantics(
          container: true,
          liveRegion: true,
          child: _Float(
            padding: const EdgeInsets.all(18),
            child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
              Row(children: [
                Container(
                  width: 40,
                  height: 40,
                  decoration: const BoxDecoration(color: NovaColors.indigoTint, shape: BoxShape.circle),
                  alignment: Alignment.center,
                  child: NovaIcon(screenControlIcon, size: 18, color: NovaColors.indigo),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Text('Screen control paused', style: novaSans(12, 15, 400, color: NovaColors.muted)),
                    Semantics(header: true, child: Text(handBack.title, style: novaSans(17, 24, 700))),
                  ]),
                ),
              ]),
              const SizedBox(height: 12),
              Text(message, style: NovaText.label.weight(400).copyWith(color: NovaColors.ink2)),
              const SizedBox(height: 12),
              Row(children: [
                Expanded(
                  child: NovaButton.outlined(
                    label: 'Stop task',
                    expand: true,
                    onPressed: () => _resume(context, go: false),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: NovaButton.filled(
                    label: 'Continue',
                    expand: true,
                    onPressed: () => _resume(context, go: true),
                  ),
                ),
              ]),
            ]),
          ),
        ),
      ),
    );
  }
}

/// The voice bubble as it sits over the other app.
class _BubbleButton extends StatelessWidget {
  const _BubbleButton();

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: () => context.host.voiceTapMic().catchError((Object _) => false),
        semanticLabel: 'NovaAgent voice bubble',
        excludeChildSemantics: true,
        builder: (context, s) => CustomPaint(
          painter: const OuterShadowPainter(
            BorderRadius.all(Radius.circular(32)),
            [BoxShadow(color: Color.fromRGBO(15, 23, 42, 0.18), offset: Offset(0, 8), blurRadius: 24)],
          ),
          child: Container(
            width: 64,
            height: 64,
            alignment: Alignment.center,
            decoration: const BoxDecoration(color: NovaColors.surface, shape: BoxShape.circle),
            child: const NovaLogo(size: 30),
          ),
        ),
      );
}

class _NoTask extends StatelessWidget {
  const _NoTask();

  @override
  Widget build(BuildContext context) {
    final top = MediaQuery.paddingOf(context).top;
    return Padding(
      padding: EdgeInsets.only(top: 12 + top),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Padding(
          padding: const EdgeInsets.only(left: 8),
          child: NovaIconButton(
            icon: NovaIcons.chevronLeft,
            semanticLabel: 'Back',
            iconSize: 22,
            onPressed: () {
              final nav = Navigator.of(context);
              if (nav.canPop()) {
                nav.pop();
              } else {
                context.novaGo(NovaRoutes.main);
              }
            },
          ),
        ),
        Expanded(
          child: Center(
            child: Padding(
              padding: const EdgeInsets.all(28),
              child: NovaEmptyState(
                icon: screenControlIcon,
                title: 'No task in another app',
                message: 'Ask NovaAgent to do something in another app, like “book a table for 8 pm”, and you can follow it here.',
                actionLabel: 'See activity',
                onAction: () => context.novaGo(NovaRoutes.activity),
              ),
            ),
          ),
        ),
      ]),
    );
  }
}
