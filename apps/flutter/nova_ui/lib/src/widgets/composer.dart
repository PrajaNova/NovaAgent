import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show TextField, InputDecoration, InputBorder;

import '../host/models.dart' show ChatSkill;
import '../icons/nova_icons.dart';
import '../theme/tokens.dart';
import 'buttons.dart';
import 'controls.dart';
import 'pressable.dart';
import 'surfaces.dart';

/// How the composer looks.
enum ComposerMode {
  /// Home: tall form with +, Tools, dictate and Talk.
  home,

  /// In a chat: one line with dictate and Talk.
  chat,

  /// A turn is running: "Working…" and a dark Stop.
  working,
}

/// The glass composer at the bottom of Home and every chat (signature
/// component). Place it with [ComposerDock] for the standard 12px sides,
/// 20px bottom and 760px column. When there is text, Talk becomes Send.
class Composer extends StatefulWidget {
  const Composer({
    super.key,
    this.mode = ComposerMode.chat,
    this.controller,
    this.placeholder,
    this.onSubmit,
    this.onChanged,
    this.onPlus,
    this.onTools,
    this.onDictate,
    this.onTalk,
    this.onStop,
    this.attachment,
    this.above,
    this.workingLabel = 'Working…',
    this.autofocus = false,
  });

  final ComposerMode mode;
  final TextEditingController? controller;

  /// Default: "Ask NovaAgent" on Home, "Reply to NovaAgent" in a chat.
  final String? placeholder;
  final ValueChanged<String>? onSubmit;
  final ValueChanged<String>? onChanged;
  final VoidCallback? onPlus;
  final VoidCallback? onTools;
  final VoidCallback? onDictate;
  final VoidCallback? onTalk;
  final VoidCallback? onStop;

  /// A chip above the text (an attached file).
  final Widget? attachment;

  /// A chip sitting above the glass panel (the picked skill for this chat).
  final Widget? above;
  final String workingLabel;
  final bool autofocus;

  @override
  State<Composer> createState() => _ComposerState();
}

class _ComposerState extends State<Composer> {
  TextEditingController? _own;
  TextEditingController get _c => widget.controller ?? (_own ??= TextEditingController());

  // Kept here so focus survives rebuilds: the keyboard opening, an
  // attachment chip appearing, Talk turning into Send.
  final _focus = FocusNode(debugLabel: 'Composer');
  final _fieldKey = GlobalKey(debugLabel: 'Composer field');

  @override
  void initState() {
    super.initState();
    _c.addListener(_changed);
  }

  @override
  void didUpdateWidget(Composer old) {
    super.didUpdateWidget(old);
    if (old.controller != widget.controller) {
      (old.controller ?? _own)?.removeListener(_changed);
      _c.addListener(_changed);
    }
  }

  @override
  void dispose() {
    _c.removeListener(_changed);
    _own?.dispose();
    _focus.dispose();
    super.dispose();
  }

  void _changed() => setState(() {});

  void _submit() {
    final t = _c.text.trim();
    if (t.isEmpty) return;
    widget.onSubmit?.call(t);
  }

  Widget _field(String hint) => Shortcuts(
        shortcuts: const {SingleActivator(LogicalKeyboardKey.enter): _SubmitIntent()},
        child: Actions(
          actions: {_SubmitIntent: CallbackAction<_SubmitIntent>(onInvoke: (_) => _submit())},
          child: TextField(
            key: _fieldKey,
            controller: _c,
            focusNode: _focus,
            autofocus: widget.autofocus,
            minLines: 1,
            maxLines: 6,
            onChanged: widget.onChanged,
            textInputAction: TextInputAction.send,
            onSubmitted: (_) => _submit(),
            style: NovaText.bodyLg,
            cursorColor: NovaColors.indigo,
            decoration: InputDecoration(
              isDense: true,
              border: InputBorder.none,
              contentPadding: EdgeInsets.zero,
              hintText: hint,
              hintStyle: NovaText.bodyLg.copyWith(color: NovaColors.placeholder),
            ),
          ),
        ),
      );

  Widget _talkOrSend() {
    if (_c.text.trim().isNotEmpty) {
      return NovaIconButton(icon: NovaIcons.arrowUp, semanticLabel: 'Send', accent: true, onPressed: _submit);
    }
    return NovaIconButton(icon: NovaIcons.talk, semanticLabel: 'Talk', accent: true, onPressed: widget.onTalk);
  }

  @override
  Widget build(BuildContext context) {
    final panel = switch (widget.mode) {
      ComposerMode.working => Glass(
          padding: const EdgeInsets.fromLTRB(18, 6, 6, 6),
          child: Row(children: [
            Expanded(
              child: Semantics(
                liveRegion: true,
                child: Text(widget.workingLabel, style: NovaText.bodyLg.copyWith(color: NovaColors.placeholder)),
              ),
            ),
            NovaIconButton(icon: NovaIcons.stop, semanticLabel: 'Stop', dark: true, onPressed: widget.onStop),
          ]),
        ),
      ComposerMode.chat => Glass(
          padding: const EdgeInsets.fromLTRB(18, 6, 6, 6),
          child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            if (widget.attachment != null)
              Padding(padding: const EdgeInsets.only(top: 6, bottom: 4), child: Align(alignment: Alignment.centerLeft, child: widget.attachment)),
            Row(children: [
              if (widget.onPlus != null)
                Transform.translate(
                  offset: const Offset(-12, 0),
                  child: NovaIconButton(icon: NovaIcons.plus, semanticLabel: 'Add a file', onPressed: widget.onPlus),
                ),
              Expanded(child: _field(widget.placeholder ?? 'Reply to NovaAgent')),
              const SizedBox(width: 4),
              NovaIconButton(icon: NovaIcons.mic, semanticLabel: 'Dictate', onPressed: widget.onDictate),
              const SizedBox(width: 4),
              _talkOrSend(),
            ]),
          ]),
        ),
      ComposerMode.home => Glass(
          padding: const EdgeInsets.fromLTRB(18, 14, 10, 10),
          child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            if (widget.attachment != null)
              Padding(padding: const EdgeInsets.only(bottom: 6), child: Align(alignment: Alignment.centerLeft, child: widget.attachment)),
            _field(widget.placeholder ?? 'Ask NovaAgent'),
            const SizedBox(height: 6),
            Transform.translate(
              offset: const Offset(-8, 0),
              child: Row(children: [
                NovaIconButton(icon: NovaIcons.plus, semanticLabel: 'Add a file', onPressed: widget.onPlus),
                const SizedBox(width: 4),
                _ToolsButton(onPressed: widget.onTools),
                const Spacer(),
                NovaIconButton(icon: NovaIcons.mic, semanticLabel: 'Dictate', onPressed: widget.onDictate),
                const SizedBox(width: 4),
                _talkOrSend(),
              ]),
            ),
          ]),
        ),
    };
    if (widget.above == null) return panel;
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Padding(
          padding: const EdgeInsets.only(left: 6, bottom: 8),
          child: Align(alignment: Alignment.centerLeft, child: widget.above),
        ),
        panel,
      ],
    );
  }
}

class _SubmitIntent extends Intent {
  const _SubmitIntent();
}

/// "Tools" in the Home composer: a transparent 48px pill with the wrench.
class _ToolsButton extends StatelessWidget {
  const _ToolsButton({this.onPressed});
  final VoidCallback? onPressed;

  @override
  Widget build(BuildContext context) => NovaButton(
        label: 'Tools',
        icon: NovaIcons.tools,
        kind: NovaButtonKind.text,
        textColor: NovaColors.ink2,
        onPressed: onPressed ?? () {},
      );
}

/// Places a composer at the bottom: 760px column, 12px sides, 20px bottom
/// (plus the system inset).
class ComposerDock extends StatelessWidget {
  const ComposerDock({super.key, required this.child, this.footnote});

  final Widget child;

  /// A line under the composer ("Runs on this device. Nothing leaves it.").
  final String? footnote;

  @override
  Widget build(BuildContext context) {
    final inset = MediaQuery.viewPaddingOf(context).bottom;
    return NovaColumn(
      padding: EdgeInsets.fromLTRB(12, 0, 12, (footnote == null ? 20 : 14) + inset),
      child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        child,
        if (footnote != null) ...[
          const SizedBox(height: 10),
          Text(footnote!, textAlign: TextAlign.center, style: NovaText.overline.weight(400).copyWith(color: NovaColors.muted)),
        ],
      ]),
    );
  }
}

/// Suggestion chips above the composer; they scroll sideways.
class SuggestionChips extends StatelessWidget {
  const SuggestionChips({super.key, required this.suggestions, required this.onPick});

  final List<String> suggestions;
  final ValueChanged<String> onPick;

  @override
  Widget build(BuildContext context) => NovaColumn(
        child: SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          clipBehavior: Clip.none,
          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
          child: Row(mainAxisSize: MainAxisSize.min, children: [
            for (var i = 0; i < suggestions.length; i++) ...[
              if (i > 0) const SizedBox(width: 8),
              NovaChip(label: suggestions[i], onPressed: () => onPick(suggestions[i])),
            ],
          ]),
        ),
      );
}

/// An attached file shown in the composer: icon, name in Data type, remove.
class AttachmentChip extends StatelessWidget {
  const AttachmentChip({super.key, required this.name, this.detail, this.icon, this.onRemove});

  final String name;
  final String? detail;
  final NovaIconData? icon;
  final VoidCallback? onRemove;

  @override
  Widget build(BuildContext context) => Container(
        padding: const EdgeInsets.only(left: 12),
        decoration: BoxDecoration(
          color: NovaColors.lite,
          borderRadius: NovaRadii.rSm,
          border: Border.all(color: NovaColors.liteEdge),
        ),
        child: Row(mainAxisSize: MainAxisSize.min, children: [
          NovaIcon(icon ?? NovaIcons.file, size: 18),
          const SizedBox(width: 8),
          Flexible(child: Text(name, style: NovaText.data, overflow: TextOverflow.ellipsis)),
          if (detail != null) ...[
            const SizedBox(width: 8),
            Text(detail!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
          ],
          if (onRemove != null)
            NovaIconButton(icon: NovaIcons.close, semanticLabel: 'Remove $name', iconSize: 18, onPressed: onRemove)
          else
            const SizedBox(width: 12, height: 40),
        ]),
      );
}

/// The picked skill chip shown above the composer (canvas SkillChat):
/// icon, skill name, and a ✕ button labelled "Stop using `<skill name>`".
class SkillChip extends StatelessWidget {
  const SkillChip({super.key, required this.skill, required this.onRemove});

  final ChatSkill skill;
  final VoidCallback onRemove;

  static const _ink = Color(0xFF1E3A8A);

  @override
  Widget build(BuildContext context) => Container(
        constraints: const BoxConstraints(minHeight: 40),
        padding: const EdgeInsets.only(left: 14, right: 4),
        decoration: const BoxDecoration(
          color: NovaColors.selected,
          borderRadius: NovaRadii.rPill,
        ),
        child: Row(mainAxisSize: MainAxisSize.min, children: [
          NovaIcon(NovaIcons.forSkill(skill.id), size: 16, color: NovaColors.indigo),
          const SizedBox(width: 8),
          Flexible(
            child: Text(
              skill.name,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: NovaText.label.copyWith(color: _ink),
            ),
          ),
          Pressable(
            onTap: onRemove,
            semanticLabel: 'Stop using ${skill.name}',
            tooltip: 'Stop using ${skill.name}',
            excludeChildSemantics: true,
            minSize: const Size(32, 32),
            builder: (context, s) => AnimatedContainer(
              duration: NovaMotion.of(context),
              width: 32,
              height: 32,
              alignment: Alignment.center,
              decoration: BoxDecoration(
                color: (s.hovered || s.pressed) ? NovaColors.hoverWash : const Color(0x00000000),
                shape: BoxShape.circle,
              ),
              child: NovaIcon(NovaIcons.close, size: 16, color: _ink, strokeWidth: 2),
            ),
          ),
        ]),
      );
}
