import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show Material, MaterialType;

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart' show OuterShadowPainter;
import '../flow1/home_screen.dart';
import 'chat_items.dart' show CompactButton;
import 'host_ext.dart';

/// [showNovaSheet] with the title drawn inside a Material and a
/// DefaultTextStyle (the shared frame has neither, so text fields fail and
/// text shows the debug underline).
Future<void> _sheet(BuildContext context, {String? title, bool alert = false, String? semanticLabel, required WidgetBuilder builder}) =>
    showNovaSheet<void>(
      context,
      alert: alert,
      semanticLabel: semanticLabel ?? title,
      builder: (ctx) => Material(
        type: MaterialType.transparency,
        child: DefaultTextStyle(
          style: NovaText.body.copyWith(color: NovaColors.ink),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              if (title != null)
                Padding(
                  padding: alert ? const EdgeInsets.only(bottom: 16) : const EdgeInsets.fromLTRB(16, 0, 16, 8),
                  child: Semantics(header: true, child: Text(title, style: NovaText.titleLg)),
                ),
              Flexible(child: builder(ctx)),
            ],
          ),
        ),
      ),
    );

// ---------------------------------------------------------------- reply actions

/// Copy, share or read a finished reply aloud (long-press on the reply).
Future<void> showReplyActions(BuildContext context, {required String turnId, required String text}) {
  final host = context.host;
  return _sheet(
    context,
    semanticLabel: 'Reply actions',
    builder: (ctx) => Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        NovaRow(
          title: 'Copy',
          leading: NovaIcon(NovaIcons.copy, size: 20, color: NovaColors.ink2),
          onTap: () async {
            Navigator.pop(ctx);
            await Clipboard.setData(ClipboardData(text: text));
            if (context.mounted) showNovaSnackbar(context, 'Copied');
          },
        ),
        NovaRow(
          title: 'Share',
          leading: NovaIcon(NovaIcons.share, size: 20, color: NovaColors.ink2),
          onTap: () {
            Navigator.pop(ctx);
            host.textShare(text);
          },
        ),
        NovaRow(
          title: 'Read aloud',
          leading: NovaIcon(NovaIcons.speaker, size: 20, color: NovaColors.ink2),
          onTap: () {
            Navigator.pop(ctx);
            host.voiceReadAloud(turnId, text);
          },
        ),
      ],
    ),
  );
}

// ---------------------------------------------------------------- rename and delete

/// "Rename chat": the name field, Cancel and Save (`chat.rename`).
Future<void> showRenameChat(BuildContext context, {required String? chatId, required String title}) {
  final host = context.host;
  return _sheet(
    context,
    alert: true,
    title: 'Rename chat',
    builder: (ctx) => _RenameBody(
      title: title,
      onSave: (t) {
        Navigator.pop(ctx);
        if (t.isNotEmpty && t != title) host.chatRename(chatId, t);
      },
    ),
  );
}

/// Owns its controller, so it lives as long as the dialog (exit animation
/// included).
class _RenameBody extends StatefulWidget {
  const _RenameBody({required this.title, required this.onSave});
  final String title;
  final ValueChanged<String> onSave;

  @override
  State<_RenameBody> createState() => _RenameBodyState();
}

class _RenameBodyState extends State<_RenameBody> {
  late final _c = TextEditingController(text: widget.title);

  @override
  void dispose() {
    _c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Column(
    mainAxisSize: MainAxisSize.min,
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      NovaTextField(label: 'Chat name', controller: _c, autofocus: true, onSubmitted: (_) => widget.onSave(_c.text.trim())),
      const SizedBox(height: 16),
      Row(
        children: [
          Expanded(
            child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: () => Navigator.pop(context)),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: NovaButton.filled(label: 'Save', expand: true, onPressed: () => widget.onSave(_c.text.trim())),
          ),
        ],
      ),
    ],
  );
}

/// "Delete this chat?": Keep it / Delete (danger, no Always allow), then
/// `chat.delete` and back to Home.
Future<void> showDeleteChat(BuildContext context, {required String? chatId, required String title}) {
  final host = context.host;
  final nav = Navigator.of(context);
  return _sheet(
    context,
    alert: true,
    title: 'Delete this chat?',
    builder: (ctx) => Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text('“$title” will be removed. You can’t undo this.', style: NovaText.bubble.copyWith(color: NovaColors.muted)),
        const SizedBox(height: 16),
        Row(
          children: [
            Expanded(
              child: NovaButton.outlined(label: 'Keep it', expand: true, onPressed: () => Navigator.pop(ctx)),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: NovaButton.danger(
                label: 'Delete',
                expand: true,
                onPressed: () async {
                  Navigator.pop(ctx);
                  await host.chatDelete(chatId);
                  nav.pushReplacementNamed(NovaRoutes.main);
                },
              ),
            ),
          ],
        ),
      ],
    ),
  );
}

// ---------------------------------------------------------------- model for this chat

/// "Model for this chat": the phone models (from `models.rows`), the hosted
/// model and Manage models. Picking sets `chat.setBrain` (and `models.use`).
Future<void> showModelForChat(BuildContext context) =>
    _sheet(context, title: 'Model for this chat', builder: (ctx) => const ModelForChatPanel());

class ModelForChatPanel extends StatelessWidget {
  const ModelForChatPanel({super.key});

  String _describe(ModelRow r, ModelSlot slot) {
    switch (r.row.state) {
      case 'Ready':
        final backend = r.active && slot.backend != null ? ' · ${slot.backend}' : '';
        return 'On this device$backend';
      case 'Downloading':
        return 'On this device · downloading ${r.row.percent ?? 0}%';
      case 'Error':
        return r.row.message ?? "On this device · download didn't finish";
      default:
        return 'On this device · not downloaded';
    }
  }

  Future<void> _hosted(BuildContext context) async {
    final host = context.host;
    final nav = Navigator.of(context);
    HostedConnection conn;
    try {
      conn = await host.hostedGet();
    } on PlatformException {
      conn = const HostedConnection();
    }
    nav.pop();
    if (conn.hasKey) {
      await host.chatSetBrain('hosted');
    } else {
      // Not connected yet: the Hosted model page explains what leaves the
      // device and connects it.
      nav.pushNamed('HostedModel');
    }
  }

  @override
  Widget build(BuildContext context) {
    final host = context.host;
    return HostStreamBuilder<ChatState>(
      stream: (h) => h.chatState,
      initial: const ChatState(),
      builder: (context, chat) => HostStreamBuilder<ModelSlot>(
        stream: (h) => h.modelSlot,
        initial: const ModelSlot(),
        builder: (context, slot) => HostStreamBuilder<List<ModelRow>?>(
          stream: (h) => h.modelRows,
          initial: null,
          builder: (context, rows) {
            final phone = chat.chatBrain != 'hosted';
            return SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  if (rows == null)
                    const Padding(
                      padding: EdgeInsets.all(16),
                      child: Center(child: NovaSpinner(size: 20)),
                    )
                  else
                    for (final r in rows)
                      NovaRow(
                        title: r.model.name,
                        description: _describe(r, slot),
                        leading: NovaIcon(NovaIcons.model, size: 20, color: NovaColors.ink2),
                        selected: phone && r.active,
                        trailing: phone && r.active
                            ? NovaIcon(NovaIcons.check, size: 18, color: NovaColors.indigo, strokeWidth: 2.2)
                            : r.row.state == 'NotDownloaded' || r.row.state == 'Error'
                            ? CompactButton(
                                label: 'Get',
                                semanticLabel: 'Get ${r.model.name}',
                                onPressed: () => host.modelsDownload(r.model.id),
                              )
                            : null,
                        onTap: r.row.state == 'Ready'
                            ? () {
                                Navigator.pop(context);
                                host.chatSetBrain('phone');
                                if (!r.active) host.modelsUse(r.model.id);
                              }
                            : r.row.state == 'Downloading'
                            ? null
                            : () => host.modelsDownload(r.model.id),
                      ),
                  NovaRow(
                    title: 'Hosted model',
                    description: 'Typed chat only. This chat goes to your server.',
                    leading: NovaIcon(NovaIcons.cloud, size: 20, color: NovaColors.ink2),
                    selected: !phone,
                    trailing: !phone ? NovaIcon(NovaIcons.check, size: 18, color: NovaColors.indigo, strokeWidth: 2.2) : null,
                    onTap: () => _hosted(context),
                  ),
                  NovaRow(
                    title: 'Manage models',
                    description: 'Settings, downloads, remove',
                    leading: NovaIcon(NovaIcons.settings, size: 20, color: NovaColors.ink2),
                    onTap: () {
                      Navigator.pop(context);
                      context.novaPush(NovaRoutes.modelSettings);
                    },
                  ),
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
                    child: Text(
                      'The voice bubble always uses the model on your device.',
                      style: NovaText.caption.copyWith(color: NovaColors.muted),
                    ),
                  ),
                ],
              ),
            );
          },
        ),
      ),
    );
  }
}

// ---------------------------------------------------------------- the + menu

/// The + menu above the composer: Add files, Phone tools, Skills.
class AddMenuPanel extends StatelessWidget {
  const AddMenuPanel({super.key, required this.onAddFile, required this.onPhoneTools, required this.onSkills});
  final VoidCallback onAddFile, onPhoneTools, onSkills;

  Widget _header(String t) => Padding(
    padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
    child: Semantics(
      header: true,
      child: Text(t, style: NovaText.overline.weight(600).copyWith(color: NovaColors.muted)),
    ),
  );

  Widget _item(NovaIconData icon, String label, VoidCallback onTap) => Pressable(
    onTap: onTap,
    semanticLabel: label,
    radius: BorderRadius.zero,
    builder: (context, s) => Container(
      constraints: const BoxConstraints(minHeight: 48),
      padding: const EdgeInsets.symmetric(horizontal: 16),
      color: s.hovered || s.pressed ? NovaColors.navHover : const Color(0x00FFFFFF),
      child: Row(
        children: [
          NovaIcon(icon, size: 20, color: NovaColors.ink2),
          const SizedBox(width: 14),
          Expanded(child: Text(label, style: NovaText.nav)),
        ],
      ),
    ),
  );

  @override
  Widget build(BuildContext context) => Semantics(
    scopesRoute: true,
    namesRoute: true,
    explicitChildNodes: true,
    label: 'Add to this chat',
    child: CustomPaint(
      painter: OuterShadowPainter(const BorderRadius.all(Radius.circular(24)), const [
        BoxShadow(color: Color.fromRGBO(15, 23, 42, 0.2), offset: Offset(0, 12), blurRadius: 40),
      ]),
      child: Container(
        width: 288,
        padding: const EdgeInsets.symmetric(vertical: 6),
        clipBehavior: Clip.antiAlias,
        decoration: BoxDecoration(
          color: NovaColors.surface,
          borderRadius: BorderRadius.circular(24),
          border: Border.all(color: const Color(0xFFE3E8F4)),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            _header('Add'),
            _item(NovaIcons.file, 'Add files', onAddFile),
            Container(height: 1, margin: const EdgeInsets.symmetric(vertical: 6), color: const Color(0xFFDBE3F8)),
            _header('Tools'),
            _item(NovaIcons.settings, 'Phone tools', onPhoneTools),
            _item(NovaIcons.skills, 'Skills', onSkills),
          ],
        ),
      ),
    ),
  );
}

/// Canvas board PlusMenu: Home with the + menu open above the composer.
/// Home's + pushes this route; tapping outside or Escape closes it.
class PlusMenuScreen extends StatelessWidget {
  const PlusMenuScreen({super.key});

  void _close(BuildContext context) {
    final nav = Navigator.of(context);
    if (nav.canPop()) {
      nav.pop();
    } else {
      nav.pushReplacementNamed(NovaRoutes.main);
    }
  }

  Future<void> _addFile(BuildContext context) async {
    final host = context.host;
    final nav = Navigator.of(context);
    bool picked;
    try {
      picked = await host.attachPick('file');
    } on PlatformException {
      picked = false;
      if (context.mounted) showNovaSnackbar(context, "Couldn't open the file picker. Try again.");
    }
    if (picked) {
      nav.pushReplacementNamed(NovaRoutes.chat);
    } else if (context.mounted) {
      _close(context);
    }
  }

  @override
  Widget build(BuildContext context) {
    final bottom = MediaQuery.viewPaddingOf(context).bottom;
    return Shortcuts(
      shortcuts: const {SingleActivator(LogicalKeyboardKey.escape): DismissIntent()},
      child: Actions(
        actions: {DismissIntent: CallbackAction<DismissIntent>(onInvoke: (_) => _close(context))},
        child: Focus(
          autofocus: true,
          child: LayoutBuilder(
            builder: (context, c) {
              final colLeft = (c.maxWidth - (c.maxWidth < NovaSpace.column ? c.maxWidth : NovaSpace.column)) / 2;
              return Stack(
                children: [
                  const Positioned.fill(child: ExcludeSemantics(child: HomeScreen())),
                  Positioned.fill(
                    child: Semantics(
                      label: 'Close menu',
                      button: true,
                      onTap: () => _close(context),
                      child: GestureDetector(behavior: HitTestBehavior.opaque, onTap: () => _close(context)),
                    ),
                  ),
                  Positioned(
                    left: colLeft + 22,
                    bottom: 102 + bottom,
                    child: AddMenuPanel(
                      onAddFile: () => _addFile(context),
                      onPhoneTools: () => Navigator.of(context).pushReplacementNamed('PhoneControls'),
                      onSkills: () => Navigator.of(context).pushReplacementNamed('Skills'),
                    ),
                  ),
                ],
              );
            },
          ),
        ),
      ),
    );
  }
}
