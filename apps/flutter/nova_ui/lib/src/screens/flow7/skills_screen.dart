import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import 'settings_parts.dart';

/// Friendly labels for the tool names shown on a picked skill sheet.
const _toolLabels = {
  'calendar': 'Calendar',
  'notes': 'Notes',
  'get_time': 'Time',
  'clock': 'Reminders',
  'web': 'Web',
  'files': 'Files',
  'notifications': 'Notifications',
  'whatsapp': 'WhatsApp',
  'message': 'Messages',
  'send_email': 'Email',
};

String _toolLabel(String id) => _toolLabels[id] ?? id;

/// The filter chips of Skills. A skill is in a group when one of its tools
/// is (skills.list has no group of its own).
enum SkillGroup {
  time('Time', ['alarm', 'timer', 'clock', 'time', 'calendar', 'reminder']),
  messages('Messages', ['sms', 'whatsapp', 'message', 'email', 'contacts', 'call']),
  files('Files', ['files', 'file', 'notes', 'note', 'pdf', 'document']),
  device('Device', ['torch', 'flashlight', 'brightness', 'volume', 'dnd', 'wifi', 'bluetooth', 'app', 'screen', 'media', 'settings']);

  const SkillGroup(this.label, this.prefixes);
  final String label;
  final List<String> prefixes;

  bool has(Skill s) => s.tools.any((t) {
        final head = t.toLowerCase().split(RegExp(r'[._]')).first;
        return prefixes.contains(head);
      });
}

/// Skills (canvas board "Skills"): the routines from `skills.list`, with
/// filter chips; a row opens what the routine does and the tools it uses.
class SkillsScreen extends StatefulWidget {
  const SkillsScreen({super.key});

  @override
  State<SkillsScreen> createState() => _SkillsScreenState();
}

class _SkillsScreenState extends State<SkillsScreen> {
  Future<List<Skill>>? _future;
  SkillGroup? _group;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _future ??= context.host.skillsList();
  }

  void _showPicked(Skill s) {
    final host = context.host;
    final nav = Navigator.of(context);
    showNovaSheet<void>(
      context,
      alert: true,
      semanticLabel: s.name,
      builder: (ctx) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          Row(children: [
            Container(
              width: 48,
              height: 48,
              alignment: Alignment.center,
              decoration: const BoxDecoration(color: NovaColors.selected, shape: BoxShape.circle),
              child: NovaIcon(NovaIcons.forSkill(s.id), size: 22, color: NovaColors.indigo),
            ),
            const SizedBox(width: 14),
            Expanded(child: Semantics(header: true, child: Text(s.name, style: NovaText.titleLg))),
          ]),
          if (s.description.isNotEmpty) ...[
            const SizedBox(height: 16),
            Text(s.description, style: NovaText.body.copyWith(color: NovaColors.ink2)),
          ],
          if (s.tools.isNotEmpty) ...[
            const SizedBox(height: 16),
            Text('Uses', style: NovaText.caption.weight(600).copyWith(color: NovaColors.muted)),
            const SizedBox(height: 8),
            Wrap(spacing: 6, runSpacing: 6, children: [
              for (final t in s.tools)
                Container(
                  constraints: const BoxConstraints(minHeight: 32),
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
                  decoration: const BoxDecoration(color: NovaColors.navHover, borderRadius: NovaRadii.rMd),
                  child: Text(_toolLabel(t), style: NovaText.caption.weight(500).copyWith(color: NovaColors.ink2)),
                ),
            ]),
          ],
          const SizedBox(height: 16),
          Text('Stays on for this chat until you tap ✕ on it.', style: NovaText.caption.copyWith(color: NovaColors.muted)),
          const SizedBox(height: 16),
          Row(children: [
            Expanded(child: NovaButton.outlined(label: 'Close', expand: true, onPressed: () => Navigator.pop(ctx))),
            const SizedBox(width: 8),
            Expanded(
              child: NovaButton.filled(
                label: 'Use in this chat',
                expand: true,
                onPressed: () async {
                  Navigator.pop(ctx);
                  await host.chatSetSkill(s.id);
                  if (mounted) nav.pushReplacementNamed(NovaRoutes.chat);
                },
              ),
            ),
          ]),
        ],
      ),
    );
  }

  void _showFound(Skill s) => showNovaSheet<void>(
        context,
        title: s.name,
        builder: (ctx) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
          if (s.description.isNotEmpty) Text(s.description, style: NovaText.body.copyWith(color: NovaColors.ink2)),
          const SizedBox(height: 16),
          Text('Tools it can use', style: NovaText.label),
          const SizedBox(height: 8),
          if (s.tools.isEmpty)
            Text('None', style: NovaText.caption.copyWith(color: NovaColors.muted))
          else
            Wrap(spacing: 8, runSpacing: 8, children: [
              for (final t in s.tools)
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                  decoration: const BoxDecoration(color: NovaColors.segTrack, borderRadius: NovaRadii.rSm),
                  child: Text(t, style: NovaText.data),
                ),
            ]),
          const SizedBox(height: 16),
          Text('NovaAgent picks this routine itself when you ask. Each tool still asks first when the rules say so.',
              style: NovaText.caption.copyWith(color: NovaColors.muted)),
        ]),
      );

  @override
  Widget build(BuildContext context) => FutureBuilder<List<Skill>>(
        future: _future,
        builder: (context, snap) {
          final List<Widget> children;
          if (snap.hasError) {
            children = [
              SettingsError(
                message: "Couldn't load the skills.",
                onRetry: () => setState(() => _future = context.host.skillsList()),
              ),
            ];
          } else if (!snap.hasData) {
            children = [const SettingsLoading()];
          } else if (snap.data!.isEmpty) {
            children = [
              Padding(
                padding: const EdgeInsets.only(top: 24),
                child: NovaEmptyState(
                  icon: NovaIcons.skills,
                  title: 'No skills yet',
                  message: 'Routines NovaAgent knows will show here.',
                ),
              ),
            ];
          } else {
            final all = snap.data!;
            final pickable = all.where((s) => s.pickable).toList();
            final found = all.where((s) => !s.pickable).toList();
            final groups = [for (final g in SkillGroup.values) if (found.any(g.has)) g];
            final activeGroup = groups.contains(_group) ? _group : null;
            final shown = activeGroup == null ? found : found.where(activeGroup.has).toList();
            children = [
              if (pickable.isNotEmpty) ...[
                Padding(
                  padding: const EdgeInsets.only(top: 16),
                  child: Semantics(header: true, child: Text('Use in a chat', style: novaSans(17, 24, 600))),
                ),
                Text('Pick one and it stays on for that chat.', style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
                SettingsCard(children: [
                  for (final s in pickable)
                    SettingsItem(
                      leading: Container(
                        width: 40,
                        height: 40,
                        alignment: Alignment.center,
                        decoration: const BoxDecoration(color: NovaColors.selected, shape: BoxShape.circle),
                        child: NovaIcon(NovaIcons.forSkill(s.id), size: 20, color: NovaColors.indigo),
                      ),
                      title: s.name,
                      description: s.description.isEmpty ? null : s.description,
                      semanticLabel: '${s.name}. ${s.description}',
                      onTap: () => _showPicked(s),
                      trailing: NovaIcon(NovaIcons.chevronRight, size: 18, color: NovaColors.muted),
                    ),
                ]),
              ],
              if (found.isNotEmpty) ...[
                Padding(
                  padding: const EdgeInsets.only(top: 16),
                  child: Semantics(header: true, child: Text('Found by NovaAgent', style: novaSans(17, 24, 600))),
                ),
                // 4px more than the column's 12px gap, as on the canvas.
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: SingleChildScrollView(
                    scrollDirection: Axis.horizontal,
                    child: Row(children: [
                      NovaChip(label: 'All ${found.length}', selected: activeGroup == null, onPressed: () => setState(() => _group = null)),
                      for (final g in groups) ...[
                        const SizedBox(width: 8),
                        NovaChip(label: g.label, selected: activeGroup == g, onPressed: () => setState(() => _group = g)),
                      ],
                    ]),
                  ),
                ),
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: SettingsCard(children: [
                    for (final s in shown)
                      SettingsItem(
                        title: s.name,
                        description: s.description.isEmpty ? null : s.description,
                        semanticLabel: '${s.name}. ${s.description}',
                        onTap: () => _showFound(s),
                        trailing: NovaIcon(NovaIcons.chevronRight, size: 18, color: NovaColors.muted),
                      ),
                  ]),
                ),
              ],
            ];
          }
          return SettingsPage(
            title: 'Skills',
            subtitle: 'Pick a skill for a chat, or let NovaAgent find the right routine itself.',
            children: children,
          );
        },
      );
}
