import 'package:flutter/widgets.dart';

import '../../app/nova_app.dart';
import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/scope.dart';
import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/composer.dart';
import '../../widgets/surfaces.dart';

/// "Good morning." / "Good afternoon." / "Good evening."
String greetingFor(DateTime t) => t.hour < 12
    ? 'Good morning.'
    : t.hour < 18
        ? 'Good afternoon.'
        : 'Good evening.';

/// Home (canvas board "Main"): the greeting, suggestion chips and the tall
/// composer. Sending starts a new chat and opens it.
class HomeScreen extends StatelessWidget {
  const HomeScreen({super.key});

  static const suggestions = ['Set a 10 minute timer', 'What did I miss?', 'Find the rent PDF'];

  Future<void> _send(BuildContext context, String text) async {
    final host = context.host;
    await host.chatNew();
    await host.chatSubmit(text);
    if (context.mounted) context.novaGo(NovaRoutes.chat);
  }

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      NovaTopBar(actions: [
        NovaIconButton(
          icon: NovaIcons.edit,
          semanticLabel: 'New chat',
          iconSize: 22,
          onPressed: () => host.chatNew(),
        ),
      ]),
      Expanded(
        child: LayoutBuilder(
          builder: (context, c) => SingleChildScrollView(
            child: ConstrainedBox(
              constraints: BoxConstraints(minHeight: c.maxHeight),
              child: Center(
                child: NovaColumn(
                  padding: const EdgeInsets.fromLTRB(28, 0, 28, 32),
                  child: SizedBox(
                    width: double.infinity,
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const NovaLogo(size: 36),
                        const SizedBox(height: 20),
                        Semantics(header: true, child: Text(greetingFor(NovaClock.now()), style: NovaText.display)),
                        const SizedBox(height: 2),
                        Text('How can I help?', style: NovaText.display.copyWith(color: NovaColors.faint)),
                      ],
                    ),
                  ),
                ),
              ),
            ),
          ),
        ),
      ),
      SuggestionChips(suggestions: suggestions, onPick: (s) => _send(context, s)),
      ComposerDock(
        footnote: 'Runs on this device. Nothing leaves it.',
        child: Composer(
          mode: ComposerMode.home,
          onSubmit: (t) => _send(context, t),
          onPlus: () => context.novaPush('PlusMenu'),
          onTools: () => context.novaPush('Skills'),
          onDictate: () => host.voiceTapMic(),
          onTalk: () => context.novaPush(NovaRoutes.talk),
        ),
      ),
    ]);
  }
}
