import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import '../../widgets/surfaces.dart';

/// Add a memory (canvas board "AddMemory"): one fact or preference, with
/// idea chips that fill the field. Save memory calls `memory.add` and goes
/// back to Memory; Cancel and Back go back without saving.
class AddMemoryScreen extends StatefulWidget {
  const AddMemoryScreen({super.key});

  static const ideas = ['I prefer short replies', 'Call my mom Ma', 'I work 9 to 6, Monday to Friday'];

  @override
  State<AddMemoryScreen> createState() => _AddMemoryScreenState();
}

class _AddMemoryScreenState extends State<AddMemoryScreen> {
  final _text = TextEditingController();
  bool _saving = false;

  @override
  void initState() {
    super.initState();
    _text.addListener(() => setState(() {}));
  }

  @override
  void dispose() {
    _text.dispose();
    super.dispose();
  }

  void _back() {
    final nav = Navigator.of(context);
    if (nav.canPop()) {
      nav.pop();
    } else {
      context.novaGo(NovaRoutes.memory);
    }
  }

  Future<void> _save() async {
    final t = _text.text.trim();
    if (t.isEmpty || _saving) return;
    setState(() => _saving = true);
    try {
      await context.host.memoryAdd(t);
      if (mounted) _back();
    } catch (_) {
      if (!mounted) return;
      setState(() => _saving = false);
      showNovaSnackbar(context, "Couldn't save the memory. Try again.");
    }
  }

  @override
  Widget build(BuildContext context) {
    final empty = _text.text.trim().isEmpty;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        NovaTopBar(
          leading: NovaIconButton(icon: NovaIcons.chevronLeft, semanticLabel: 'Back', iconSize: 22, onPressed: _back),
        ),
        Expanded(
          child: SingleChildScrollView(
            child: NovaColumn(
              maxWidth: NovaSpace.columnNarrow,
              padding: EdgeInsets.fromLTRB(20, 4, 20, 32 + MediaQuery.viewPaddingOf(context).bottom),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Semantics(header: true, child: Text('Add a memory', style: NovaText.headline)),
                  const SizedBox(height: 12 + 6),
                  Text(
                    'Something NovaAgent should know in every chat. Kept on this device.',
                    style: NovaText.label.weight(400).copyWith(color: NovaColors.muted),
                  ),
                  const SizedBox(height: 12 + 16),
                  NovaTextField(
                    label: 'Memory',
                    controller: _text,
                    placeholder: 'I prefer short replies',
                    hint: 'One fact or preference. You can forget it later from Memory.',
                    minLines: 4,
                    maxLines: 8,
                    keyboardType: TextInputType.multiline,
                  ),
                  const SizedBox(height: 12 + 12),
                  Text('Ideas', style: NovaText.label),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      for (final idea in AddMemoryScreen.ideas)
                        NovaChip(
                          label: idea,
                          onPressed: () => _text.value = TextEditingValue(
                            text: idea,
                            selection: TextSelection.collapsed(offset: idea.length),
                          ),
                        ),
                    ],
                  ),
                  const SizedBox(height: 12 + 20),
                  Row(
                    children: [
                      Expanded(
                        child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: _back),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: NovaButton.filled(
                          label: 'Save memory',
                          expand: true,
                          loading: _saving,
                          loadingLabel: 'Saving…',
                          onPressed: empty ? null : _save,
                        ),
                      ),
                    ],
                  ),
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }
}
