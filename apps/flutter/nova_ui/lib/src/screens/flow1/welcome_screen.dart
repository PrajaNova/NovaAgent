import 'package:flutter/widgets.dart';

import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import 'first_run.dart';

/// Welcome (canvas board "Welcome"): what NovaAgent is, three promises and
/// Get started. Shown by the app while `onboardingDone` is false.
class WelcomeScreen extends StatelessWidget {
  const WelcomeScreen({super.key});

  @override
  Widget build(BuildContext context) => FirstRunPage(
        padding: const EdgeInsets.fromLTRB(28, 64, 28, 32),
        children: [
          const Align(alignment: Alignment.centerLeft, child: NovaLogo(size: 48)),
          const SizedBox(height: 28),
          Semantics(
            header: true,
            child: Text('An assistant that lives on your device.', style: novaSans(36, 44, 600, letterSpacing: -1)),
          ),
          const SizedBox(height: 14),
          Text(
            'Talk or type. NovaAgent sets alarms, finds files, drafts messages and runs routines for you.',
            style: NovaText.bodyLg.copyWith(color: NovaColors.muted),
          ),
          Expanded(
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 36),
              child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                _Promise(icon: FirstRunIcons.lock, title: 'Private by default', text: 'The model, listening and voice run offline.'),
                const SizedBox(height: 22),
                _Promise(
                    icon: FirstRunIcons.shieldCheck,
                    title: 'Asks before it acts',
                    text: 'Sending, deleting and switching settings wait for your yes.'),
                const SizedBox(height: 22),
                _Promise(icon: NovaIcons.talk, title: 'Voice everywhere', text: 'A small bubble stays over your other apps.'),
              ]),
            ),
          ),
          TallCta(label: 'Get started', onPressed: () => Navigator.of(context).pushNamed(FirstRunRoutes.chooseModel)),
          const SizedBox(height: 14),
          Text('English only for now.', textAlign: TextAlign.center, style: novaSans(12, 16, 400, color: NovaColors.muted)),
        ],
      );
}

class _Promise extends StatelessWidget {
  const _Promise({required this.icon, required this.title, required this.text});
  final NovaIconData icon;
  final String title, text;

  @override
  Widget build(BuildContext context) => MergeSemantics(
        child: Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
          NovaIcon(icon, size: 22, color: NovaColors.indigo),
          const SizedBox(width: 16),
          Expanded(
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Text(title, style: novaSans(16, 20, 600)),
              const SizedBox(height: 2),
              Text(text, style: novaSans(14, 20, 400, color: NovaColors.muted)),
            ]),
          ),
        ]),
      );
}
