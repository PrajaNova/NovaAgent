import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import 'settings_parts.dart';

/// Always allowed (canvas board "AlwaysAllowed"): the saved ✓✓ actions from
/// `allowList.list`, grouped into Messages and Screen taps, each with Remove
/// (`allowList.remove`), and Remove all.
class AlwaysAllowedScreen extends StatefulWidget {
  const AlwaysAllowedScreen({super.key});

  @override
  State<AlwaysAllowedScreen> createState() => _AlwaysAllowedScreenState();
}

/// The group an entry is listed in, by its tool.
String allowGroup(AllowListEntry e) {
  final t = e.tool.toLowerCase();
  if (t.startsWith('screen.') || t.startsWith('tap')) return 'Screen taps';
  if (t.startsWith('sms') || t.startsWith('whatsapp') || t.startsWith('message') || t.startsWith('email') || t.startsWith('call')) {
    return 'Messages';
  }
  return 'Other actions';
}

/// The line under an entry: how it goes and to whom.
String allowDetail(AllowListEntry e) {
  final t = e.tool.toLowerCase();
  if (t.startsWith('sms')) return 'SMS';
  if (t.startsWith('screen.') || t.startsWith('tap')) return e.target.isEmpty ? 'Screen tap' : 'In ${e.target}';
  if (t.startsWith('whatsapp') || t.startsWith('message') || t.startsWith('email')) return e.target.isEmpty ? e.tool : 'To ${e.target}';
  return e.target.isEmpty ? e.tool : e.target;
}

class _AlwaysAllowedScreenState extends State<AlwaysAllowedScreen> {
  List<AllowListEntry>? _list;
  Object? _error;
  final Set<String> _removing = {};
  bool _started = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    _load();
  }

  Future<void> _load() async {
    setState(() => _error = null);
    try {
      final l = await context.host.allowListList();
      if (mounted) setState(() => _list = l);
    } catch (e) {
      if (mounted) setState(() => _error = e);
    }
  }

  Future<void> _remove(AllowListEntry e) async {
    setState(() => _removing.add(e.key));
    try {
      await context.host.allowListRemove(e.key);
      if (!mounted) return;
      setState(() => _list = [for (final x in _list ?? const <AllowListEntry>[]) if (x.key != e.key) x]);
      showNovaSnackbar(context, '${e.label} will ask first again.');
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't remove it. Try again.");
    } finally {
      if (mounted) setState(() => _removing.remove(e.key));
    }
  }

  Future<void> _removeAll() async {
    final ok = await showNovaSheet<bool>(
      context,
      alert: true,
      title: 'Remove all?',
      builder: (ctx) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
        Text('Every action here will ask first again.', style: NovaText.body.copyWith(color: NovaColors.muted)),
        const SizedBox(height: 20),
        Wrap(alignment: WrapAlignment.end, spacing: 8, runSpacing: 8, children: [
          NovaButton.outlined(label: 'Cancel', onPressed: () => Navigator.of(ctx).pop(false)),
          NovaButton.danger(label: 'Remove all', onPressed: () => Navigator.of(ctx).pop(true)),
        ]),
      ]),
    );
    if (ok != true || !mounted) return;
    final host = context.host;
    try {
      for (final e in List.of(_list ?? const <AllowListEntry>[])) {
        await host.allowListRemove(e.key);
      }
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't remove them all. Try again.");
    }
    await _load();
  }

  @override
  Widget build(BuildContext context) {
    final list = _list;
    final children = <Widget>[];
    if (_error != null && list == null) {
      children.add(SettingsError(message: "Couldn't load the list.", onRetry: _load));
    } else if (list == null) {
      children.add(const SettingsLoading());
    } else if (list.isEmpty) {
      children.add(Padding(
        padding: const EdgeInsets.only(top: 24),
        child: NovaEmptyState(
          icon: NovaIcons.shield,
          title: 'Nothing is always allowed',
          message: 'When a confirm card asks, tap Always allow and that action runs without asking next time. It shows here.',
        ),
      ));
    } else {
      final groups = <String, List<AllowListEntry>>{};
      for (final e in list) {
        groups.putIfAbsent(allowGroup(e), () => []).add(e);
      }
      for (final g in ['Messages', 'Screen taps', 'Other actions']) {
        final items = groups[g];
        if (items == null) continue;
        children.add(SettingsSection(title: g, children: [
          for (final e in items)
            SettingsItem(
              title: e.label,
              description: allowDetail(e),
              trailing: CompactButton(
                label: 'Remove',
                kind: CompactKind.text,
                semanticLabel: 'Remove ${e.label}',
                onPressed: _removing.contains(e.key) ? null : () => _remove(e),
              ),
            ),
        ]));
      }
      children.add(Padding(
        padding: const EdgeInsets.only(top: 12),
        child: Align(
          alignment: Alignment.centerLeft,
          child: NovaButton.outlined(label: 'Remove all', onPressed: _removeAll),
        ),
      ));
    }
    return SettingsPage(
      title: 'Always allowed',
      subtitle: 'Actions you allowed with Always allow. They run without asking, unless the turn has read outside text.',
      children: children,
    );
  }
}
