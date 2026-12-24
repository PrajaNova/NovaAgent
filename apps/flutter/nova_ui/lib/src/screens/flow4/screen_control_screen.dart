import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/nova_app.dart' show novaPageRoute;
import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/surfaces.dart';

/// The pointing hand of screen control (canvas `hand` icon).
final screenControlIcon = NovaIconData('hand', const [
  'M18 11V6a2 2 0 0 0-4 0',
  'M14 10V4a2 2 0 0 0-4 0v2',
  'M10 10.5V6a2 2 0 0 0-4 0v8',
  'M18 8a2 2 0 1 1 4 0v6a8 8 0 0 1-8 8h-2c-2.8 0-4.5-.9-6-2.4l-3.6-3.6a2 2 0 0 1 2.8-2.8L7 15',
]);

/// Route name of the screen control prompt.
const screenControlRoute = 'ScreenControlOn';

/// Opens the screen control prompt when `app.startupCheck` asks for it.
/// Call once after start (from Main); does nothing on iOS / macOS.
///
/// With [startup] it runs at most once per process, and the prompt opens
/// without a fade once Main's own fade has finished: two fades at once at
/// start-up left the screen looking washed out on the phone.
Future<void> showScreenControlPromptIfNeeded(BuildContext context, {bool startup = false}) async {
  if (startup) {
    if (_startupPromptAsked) return;
    _startupPromptAsked = true;
  }
  final host = context.host;
  final nav = Navigator.of(context);
  try {
    final check = await host.appStartupCheck();
    if (!check.showScreenControlPrompt || !nav.mounted) return;
    final route = NovaRoutes.byName(screenControlRoute)!;
    if (startup) {
      await Future<void>.delayed(const Duration(milliseconds: 300));
      if (!nav.mounted) return;
      await nav.push<void>(novaPageRoute<void>(route, const RouteSettings(name: screenControlRoute), false));
    } else {
      await nav.pushNamed<void>(screenControlRoute);
    }
  } catch (_) {
    // No startup check on this platform: nothing to show.
  }
}

bool _startupPromptAsked = false;

/// Lets tests boot the app more than once in a process.
@visibleForTesting
void resetStartupPrompt() => _startupPromptAsked = false;

/// "Let NovaAgent use other apps" (canvas board ScreenControlOn): what screen
/// control does, then Android's accessibility settings. Also the startup
/// prompt. Watches `perm.status`, so coming back with it on shows Done.
class ScreenControlScreen extends StatefulWidget {
  const ScreenControlScreen({super.key});

  @override
  State<ScreenControlScreen> createState() => _ScreenControlScreenState();
}

class _ScreenControlScreenState extends State<ScreenControlScreen> {
  PermStatus? _perm;
  StreamSubscription<PermStatus>? _sub;
  bool _started = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    final host = context.host;
    host.permStatus().then((p) {
      if (mounted) setState(() => _perm = p);
    }, onError: (Object _) {});
    _sub = host.permStatusUpdates.listen((p) {
      if (mounted) setState(() => _perm = p);
    }, onError: (Object _) {});
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  void _leave() {
    final nav = Navigator.of(context);
    if (nav.canPop()) {
      nav.pop();
    } else {
      context.novaGo(NovaRoutes.main);
    }
  }

  Future<void> _notNow() async {
    try {
      await context.host.appDismissScreenControlPrompt();
    } catch (_) {}
    if (mounted) _leave();
  }

  @override
  Widget build(BuildContext context) {
    final on = _perm?.screenControl ?? false;
    final supported = _perm?.supported ?? true;
    final pad = MediaQuery.paddingOf(context);
    return LayoutBuilder(
      builder: (context, c) => SingleChildScrollView(
        child: ConstrainedBox(
          constraints: BoxConstraints(minHeight: c.maxHeight),
          child: Center(
            child: ConstrainedBox(
              constraints: BoxConstraints(maxWidth: 520, minHeight: c.maxHeight),
              child: IntrinsicHeight(
                child: Padding(
                  padding: EdgeInsets.only(top: 12 + pad.top, bottom: 32 + pad.bottom),
                  child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                    Align(
                      alignment: Alignment.centerLeft,
                      child: Padding(
                        padding: const EdgeInsets.only(left: 8),
                        child: NovaIconButton(
                          icon: NovaIcons.chevronLeft,
                          semanticLabel: 'Back',
                          iconSize: 22,
                          onPressed: _leave,
                        ),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(28, 24, 28, 0),
                      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                        Container(
                          width: 56,
                          height: 56,
                          decoration: const BoxDecoration(color: NovaColors.indigoTint, shape: BoxShape.circle),
                          alignment: Alignment.center,
                          child: NovaIcon(screenControlIcon, size: 26, color: NovaColors.indigo),
                        ),
                        const SizedBox(height: 16),
                        Semantics(header: true, child: Text('Let NovaAgent use other apps', style: NovaText.headline)),
                        const SizedBox(height: 22),
                        Text(
                          'With screen control, NovaAgent can tap, type and scroll in the app in front when you ask it to.',
                          style: NovaText.label.weight(400).copyWith(color: NovaColors.muted),
                        ),
                      ]),
                    ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(20, 28, 20, 0),
                      child: LiteCard(
                        padding: EdgeInsets.zero,
                        child: Column(children: const [
                          _Promise('It reads the screen only while working', 'and the chat says so'),
                          _Promise('Sending, paying, posting and deleting ask first', 'with a confirm card, even when you asked by voice'),
                          _Promise('It stops at logins, codes and payments', 'and hands the phone back to you', last: true),
                        ]),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(28, 16, 28, 0),
                      child: Text(
                        supported
                            ? 'Android shows this as an accessibility service. You can turn it off any time.'
                            : 'Screen control is only on Android.',
                        style: NovaText.caption.copyWith(color: NovaColors.muted),
                      ),
                    ),
                    const Expanded(child: SizedBox(height: 32)),
                    Padding(
                      padding: const EdgeInsets.symmetric(horizontal: 20),
                      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                        if (on)
                          NovaButton.filled(label: 'Done', expand: true, onPressed: _leave)
                        else
                          NovaButton.filled(
                            label: 'Open accessibility settings',
                            expand: true,
                            onPressed: supported ? () => context.host.permOpenSettings('accessibility') : null,
                          ),
                        const SizedBox(height: 8),
                        if (!on) NovaButton.text(label: 'Not now', expand: true, onPressed: _notNow),
                      ]),
                    ),
                  ]),
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

class _Promise extends StatelessWidget {
  const _Promise(this.title, this.detail, {this.last = false});
  final String title, detail;
  final bool last;

  @override
  Widget build(BuildContext context) => Container(
        constraints: const BoxConstraints(minHeight: 64),
        padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
        decoration: BoxDecoration(
          border: last ? null : const Border(bottom: BorderSide(color: NovaColors.line)),
        ),
        child: Row(children: [
          Expanded(
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, mainAxisSize: MainAxisSize.min, children: [
              Text(title, style: NovaText.rowTitle.copyWith(height: 19 / 15)),
              const SizedBox(height: 2),
              Text(detail, style: NovaText.caption.copyWith(color: NovaColors.muted)),
            ]),
          ),
          const SizedBox(width: 16),
          NovaIcon(NovaIcons.check, size: 18, color: NovaColors.success, strokeWidth: 2.4),
        ]),
      );
}
