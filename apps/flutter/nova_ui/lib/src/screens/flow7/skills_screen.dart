import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import 'settings_parts.dart';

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

  void _show(Skill s) => showNovaSheet<void>(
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
            final groups = [for (final g in SkillGroup.values) if (all.any(g.has)) g];
            final shown = _group == null ? all : all.where(_group!.has).toList();
            children = [
              // 4px more than the column's 12px gap, as on the canvas.
              Padding(
                padding: const EdgeInsets.only(top: 4),
                child: SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Row(children: [
                    NovaChip(label: 'All ${all.length}', selected: _group == null, onPressed: () => setState(() => _group = null)),
                    for (final g in groups) ...[
                      const SizedBox(width: 8),
                      NovaChip(label: g.label, selected: _group == g, onPressed: () => setState(() => _group = g)),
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
                      onTap: () => _show(s),
                      trailing: NovaIcon(NovaIcons.chevronRight, size: 18, color: NovaColors.muted),
                    ),
                ]),
              ),
            ];
          }
          return SettingsPage(
            title: 'Skills',
            subtitle: 'Routines NovaAgent knows. It finds the right one itself when you ask.',
            children: children,
          );
        },
      );
}
