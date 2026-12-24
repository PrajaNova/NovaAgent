import 'package:flutter/widgets.dart';

import '../../icons/logo.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/chat.dart';
import '../../widgets/composer.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/nav_panel.dart';
import '../../widgets/overlays.dart';
import '../../markdown/markdown_view.dart';

/// Every component, for review and screenshots.
class GalleryScreen extends StatefulWidget {
  const GalleryScreen({super.key});

  @override
  State<GalleryScreen> createState() => _GalleryScreenState();
}

class _GalleryScreenState extends State<GalleryScreen> {
  bool _switch = true;
  String _seg = 'cpu';
  bool _chip = true;

  Widget _section(String title, List<Widget> children, {double gap = 12}) => Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          NovaSectionTitle(title),
          Wrap(spacing: gap, runSpacing: gap, crossAxisAlignment: WrapCrossAlignment.center, children: children),
        ],
      );

  @override
  Widget build(BuildContext context) {
    final phone = isPhoneWidth(context);
    return SingleChildScrollView(
      padding: EdgeInsets.fromLTRB(20, 24 + MediaQuery.viewPaddingOf(context).top, 20, 40),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Row(children: [
          const NovaLogo(size: 36),
          const SizedBox(width: 12),
          Expanded(child: Text('Components', style: NovaText.headline)),
        ]),
        _section('Type', [
          SizedBox(
            width: 560,
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Text('Display 40', style: NovaText.display),
              Text('Headline 30', style: NovaText.headline),
              Text('Title large 20', style: NovaText.titleLg),
              Text('Title 16', style: NovaText.title),
              Text('Body large 16', style: NovaText.bodyLg),
              Text('Body 15: chat messages and descriptions.', style: NovaText.body),
              Text('Label 14', style: NovaText.label),
              Text('Caption 13: row descriptions, step lines.', style: NovaText.caption.copyWith(color: NovaColors.muted)),
              Text('Overline 12: footnotes only.', style: NovaText.overline.copyWith(color: NovaColors.muted)),
              Text('10:00 · 1.0 GB · rent-december.pdf', style: NovaText.data),
            ]),
          ),
        ]),
        _section('Buttons', [
          NovaButton.filled(label: 'Send once', onPressed: () {}),
          NovaButton.tonal(label: 'Always allow', onPressed: () {}),
          NovaButton.outlined(label: 'No', onPressed: () {}),
          NovaButton.text(label: 'Change', onPressed: () {}),
          NovaButton.danger(label: 'Delete', onPressed: () {}),
          NovaButton.dark(label: 'End', onPressed: () {}),
          const NovaButton.filled(label: 'Disabled', onPressed: null),
          NovaButton.filled(label: 'Connect', loading: true, loadingLabel: 'Connecting…', onPressed: () {}),
          NovaButton.filled(label: 'Download 1.0 GB', icon: NovaIcons.download, onPressed: () {}),
        ]),
        _section('Icon buttons', [
          NovaIconButton(icon: NovaIcons.menu, semanticLabel: 'Menu', onPressed: () {}),
          NovaIconButton(icon: NovaIcons.mic, semanticLabel: 'Dictate', onPressed: () {}),
          NovaIconButton(icon: NovaIcons.talk, semanticLabel: 'Talk', accent: true, onPressed: () {}),
          NovaIconButton(icon: NovaIcons.stop, semanticLabel: 'Stop', dark: true, onPressed: () {}),
          NovaIconButton(icon: NovaIcons.trash, semanticLabel: 'Delete', color: NovaColors.danger, onPressed: () {}),
          NovaIconButton(icon: NovaIcons.settings, semanticLabel: 'Disabled', onPressed: null),
        ], gap: 8),
        _section('Chips, switch, segmented', [
          NovaChip(label: 'Set a 10 minute timer', onPressed: () {}),
          NovaChip(label: 'Downloaded', selected: _chip, onPressed: () => setState(() => _chip = !_chip)),
          NovaChip(label: 'Recommended', selected: false, onPressed: () {}),
          NovaSwitch(value: _switch, semanticLabel: 'Example switch', onChanged: (v) => setState(() => _switch = v)),
          NovaSwitch(value: false, semanticLabel: 'Off', onChanged: (_) {}),
          NovaSegmented<String>(
            segments: const [('cpu', 'CPU'), ('gpu', 'GPU')],
            value: _seg,
            onChanged: (v) => setState(() => _seg = v),
          ),
        ], gap: 8),
        _section('Text input', [
          const SizedBox(width: 340, child: NovaTextField(label: 'Server address', placeholder: 'https://', hint: 'The chat goes to this server.')),
          const SizedBox(width: 340, child: NovaTextField(label: 'API key', error: "That key didn't work. Check it and try again.", obscure: true)),
        ], gap: 24),
        _section('Tags and progress', [
          const NovaTag.done(),
          const NovaTag.waiting(),
          const NovaTag.stopped(),
          const SizedBox(
            width: 360,
            child: NovaProgress(
              value: 0.39,
              title: 'LFM3 1.7B',
              numbers: '412 MB of 1.0 GB',
              note: 'You can leave this screen. It keeps downloading.',
            ),
          ),
        ], gap: 8),
        _section('Rows', [
          SizedBox(
            width: 440,
            child: NovaRowGroup(children: [
              NovaRow(title: 'Voice reply', description: 'Read answers out loud', trailing: NovaSwitch(value: true, semanticLabel: 'Voice reply', onChanged: (_) {})),
              NovaRow(title: 'Models', description: 'LFM3 1.7B on the CPU', leading: NovaIcon(NovaIcons.model), chevron: true, onTap: () {}),
              NovaRow(title: 'Always allowed', leading: NovaIcon(NovaIcons.shield), chevron: true, onTap: () {}),
              NovaRow(title: 'Delete all chats', danger: true, onTap: () {}),
            ]),
          ),
        ]),
        _section('Composer', [
          SizedBox(width: 560, child: Composer(mode: ComposerMode.home, onTalk: () {}, onPlus: () {}, onTools: () {})),
          SizedBox(width: 560, child: Composer(mode: ComposerMode.chat, onTalk: () {})),
          SizedBox(width: 560, child: Composer(mode: ComposerMode.working, onStop: () {})),
        ]),
        _section('Messages', [
          SizedBox(
            width: 560,
            child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
              const UserMessage('Set a timer for 10 minutes'),
              const SizedBox(height: 18),
              const AssistantReply(
                toolLines: ['Set a timer · 10:00'],
                text: 'Done. Your 10 minute timer is running.',
                stats: '48 tokens · 21 tok/s · 2.3 s',
              ),
              const SizedBox(height: 18),
              AssistantReply(children: [
                const StepList(
                  steps: [
                    ('Searched your files', NovaStepState.done),
                    ('Finding Sam in your contacts', NovaStepState.running),
                    ('Ask you before sending', NovaStepState.todo),
                  ],
                  waitLine: 'Running on your device, so this can take a few seconds.',
                ),
              ]),
            ]),
          ),
        ]),
        _section('Confirm cards', [
          SizedBox(
            width: 340,
            child: ConfirmCard(
              title: 'Send text to',
              target: 'Mom',
              lines: const ["I'm on my way, see you soon."],
              verb: 'Send',
              alwaysLabel: 'Always allow texts to Mom',
              armDelay: Duration.zero,
              onNo: () {},
              onOnce: () {},
              onAlways: () {},
            ),
          ),
          SizedBox(
            width: 340,
            child: ConfirmCard(
              title: 'Delete note',
              lines: const ['“Grocery list”'],
              note: "This can't be undone.",
              verb: 'Delete',
              danger: true,
              armDelay: Duration.zero,
              onNo: () {},
              onOnce: () {},
            ),
          ),
        ]),
        _section('Markdown', [
          SizedBox(
            width: 560,
            child: NovaMarkdown(
              '## Example reply\n\nHere is **bold**, *italic*, `code` and a [link](https://example.com).\n\n'
              '- First item\n- Second item\n\n1. One\n2. Two\n\n> A quoted line.\n\n'
              '| Day | Time |\n|---|---|\n| Mon | 07:30 |\n| Fri | 08:00 |\n\n```dart\nprint("hi");\n```',
              onLink: (_) {},
            ),
          ),
        ]),
        _section('Feedback', [
          NovaSnackbar(message: 'Note deleted', actionLabel: 'Undo', onAction: () {}),
          NovaEmptyState(
            icon: NovaIcons.memory,
            title: 'Nothing remembered yet',
            message: 'Say “remember that I prefer short replies” in any chat and it shows up here.',
            actionLabel: 'Start a chat',
            onAction: () {},
          ),
          const FileCard(name: 'rent-december.pdf', detail: 'PDF · 212 KB'),
        ], gap: 24),
        _section('Sheet and dialog', [
          SizedBox(
            width: phone ? 350 : 440,
            child: NovaSheetSurface(
              phone: false,
              title: 'Model for this chat',
              child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                NovaRow(title: 'LFM3 1.7B', description: 'On this device', selected: true, trailing: NovaIcon(NovaIcons.check, size: 18, color: NovaColors.indigo, strokeWidth: 2.4), onTap: () {}),
                NovaRow(title: 'Hosted model', description: 'Typed chat only · sends this chat to your server', onTap: () {}),
              ]),
            ),
          ),
        ]),
        _section('Navigation', [
          SizedBox(
            height: 560,
            child: NavPanel(
              current: NovaDestination.memory,
              recent: const [NavChat('c1', 'Timer and a message'), NavChat('c2', 'Rent PDF for Sam')],
              onSelect: (_) {},
              onOpenChat: (_) {},
            ),
          ),
        ]),
        _section('Icons', [
          for (final i in NovaIcons.all)
            SizedBox(
              width: 72,
              child: Column(children: [
                NovaIcon(i, size: 22),
                const SizedBox(height: 4),
                Text(i.name, style: NovaText.overline.copyWith(color: NovaColors.muted), overflow: TextOverflow.ellipsis),
              ]),
            ),
          const NovaLogo(size: 48),
        ], gap: 8),
      ]),
    );
  }
}
