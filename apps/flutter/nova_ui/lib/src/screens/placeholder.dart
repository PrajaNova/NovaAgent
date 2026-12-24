import 'package:flutter/widgets.dart';

import '../app/shell.dart';
import '../theme/tokens.dart';
import '../widgets/surfaces.dart';

/// A stand-in for a screen not built yet: the board title, its flow, and a
/// note. Replace it in your flow's routes.dart.
class PlaceholderScreen extends StatelessWidget {
  const PlaceholderScreen({super.key, required this.title, required this.flow, this.note, this.shell = true});

  final String title;
  final int flow;
  final String? note;

  /// Inside the shell (gets a top bar with the menu button).
  final bool shell;

  @override
  Widget build(BuildContext context) => Column(children: [
        if (shell) const NovaTopBar() else SizedBox(height: MediaQuery.viewPaddingOf(context).top + 64),
        Expanded(
          child: SingleChildScrollView(
            child: NovaColumn(
              maxWidth: NovaSpace.columnNarrow,
              padding: const EdgeInsets.fromLTRB(20, 24, 20, 32),
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Semantics(header: true, child: Text(title, style: NovaText.headline)),
                const SizedBox(height: 8),
                Text('Flow $flow. This screen is not built yet.', style: NovaText.body.copyWith(color: NovaColors.muted)),
                if (note != null) ...[
                  const SizedBox(height: 16),
                  LiteCard(child: Text(note!, style: NovaText.caption.copyWith(color: NovaColors.muted))),
                ],
              ]),
            ),
          ),
        ),
      ]);
}
