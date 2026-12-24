import 'package:flutter/widgets.dart';

import '../../app/nova_app.dart';
import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/pressable.dart';

/// Route name of a scheduled rule's run history (flow 5); its argument is
/// the rule id (int).
const ruleHistoryRoute = 'RuleHistory';

const _months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/// "Today, 18:40", "Yesterday, 22:00", "21 Dec, 09:15" or "21 Dec 2025, 09:15".
String activityWhen(int atMs, DateTime now) {
  final t = DateTime.fromMillisecondsSinceEpoch(atMs);
  final hm = '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}';
  final day = DateTime(t.year, t.month, t.day);
  final today = DateTime(now.year, now.month, now.day);
  final diff = today.difference(day).inDays;
  if (diff == 0) return 'Today, $hm';
  if (diff == 1) return 'Yesterday, $hm';
  final year = t.year == now.year ? '' : ' ${t.year}';
  return '${t.day} ${_months[t.month - 1]}$year, $hm';
}

/// Where a run started: "Scheduled rule", "Voice bubble" or "Chat".
String activitySource(ActivityEntry e) => switch (e.source ?? (e.kind == 'rule' ? 'rule' : 'chat')) {
      'rule' => 'Scheduled rule',
      'bubble' => 'Voice bubble',
      _ => 'Chat',
    };

NovaTagKind _tagKind(String result) => switch (result.toLowerCase()) {
      'done' => NovaTagKind.done,
      'waiting' => NovaTagKind.waiting,
      'stopped' || 'failed' || 'refused' => NovaTagKind.stopped,
      _ => NovaTagKind.info,
    };

/// Activity: everything NovaAgent did, newest first, one card per run with
/// its steps. Pages through `activity.list` (50 at a time, `before` the
/// oldest shown) as you scroll. A chat turn opens its chat; a scheduled rule
/// opens its history.
class ActivityScreen extends StatefulWidget {
  const ActivityScreen({super.key, this.pageSize = 50});

  final int pageSize;

  @override
  State<ActivityScreen> createState() => _ActivityScreenState();
}

class _ActivityScreenState extends State<ActivityScreen> {
  final _scroll = ScrollController();
  final List<ActivityEntry> _items = [];
  bool _loading = false, _done = false, _started = false;
  Object? _error;

  @override
  void initState() {
    super.initState();
    _scroll.addListener(_maybeMore);
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    _load();
  }

  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  void _maybeMore() {
    if (!_scroll.hasClients) return;
    if (_scroll.position.extentAfter < 400) _load();
  }

  Future<void> _load() async {
    if (_loading || _done) return;
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final page = await context.host.activityList(
        limit: widget.pageSize,
        before: _items.isEmpty ? null : _items.last.atMs,
      );
      if (!mounted) return;
      setState(() {
        _items.addAll(page);
        _done = page.length < widget.pageSize;
        _loading = false;
      });
      // A short first page may not fill the screen: keep going.
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _maybeMore();
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _error = e;
        _loading = false;
      });
    }
  }

  void _open(ActivityEntry e) {
    final host = context.host;
    if (e.chatId != null) {
      host.chatOpen(e.chatId!);
      context.novaGo(NovaRoutes.chat);
    } else if (e.ruleId != null) {
      context.novaPush<void>(ruleHistoryRoute, arguments: e.ruleId);
    }
  }

  @override
  Widget build(BuildContext context) {
    final now = NovaClock.now();
    final children = <Widget>[
      Semantics(header: true, child: Text('Activity', style: NovaText.headline)),
      Padding(
        padding: const EdgeInsets.only(bottom: 12),
        child: Text('Everything NovaAgent did, step by step.', style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
      ),
      for (final e in _items) ActivityCard(entry: e, when: activityWhen(e.atMs, now), onTap: e.chatId != null || e.ruleId != null ? () => _open(e) : null),
      if (_items.isEmpty && _done && _error == null)
        Padding(
          padding: const EdgeInsets.only(top: 24),
          child: NovaEmptyState(
            icon: NovaIcons.activity,
            title: 'Nothing yet',
            message: 'When NovaAgent does something for you, each step shows here.',
          ),
        ),
      if (_error != null)
        Padding(
          padding: const EdgeInsets.only(top: 8),
          child: Row(children: [
            Expanded(
              child: Text(
                _items.isEmpty ? 'Activity could not load.' : 'More activity could not load.',
                style: NovaText.label.weight(400).copyWith(color: NovaColors.danger),
              ),
            ),
            NovaButton.text(label: 'Try again', onPressed: _load),
          ]),
        ),
      if (_loading)
        const Padding(
          padding: EdgeInsets.symmetric(vertical: 16),
          child: Center(child: NovaSpinner(size: 20)),
        ),
    ];
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      const NovaTopBar(),
      Expanded(
        child: ListView.separated(
          controller: _scroll,
          padding: EdgeInsets.symmetric(
            horizontal: _hPad(context),
          ).copyWith(top: 4, bottom: 24 + MediaQuery.paddingOf(context).bottom),
          itemCount: children.length,
          separatorBuilder: (_, _) => const SizedBox(height: 12),
          itemBuilder: (_, i) => children[i],
        ),
      ),
    ]);
  }

  /// The 640px column with 20px gutters, centred.
  double _hPad(BuildContext context) {
    final w = MediaQuery.sizeOf(context).width - (ShellScope.maybeOf(context)?.hasSidebar == true ? NovaSpace.sidebar : 0);
    final extra = (w - NovaSpace.columnNarrow) / 2;
    return NovaSpace.gutter + (extra > 0 ? extra : 0);
  }
}

/// One run: title, when and where it started, the outcome, and its steps.
class ActivityCard extends StatelessWidget {
  const ActivityCard({super.key, required this.entry, required this.when, this.onTap});

  final ActivityEntry entry;
  final String when;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final steps = entry.steps.isNotEmpty ? entry.steps : [if (entry.text != null && entry.text!.isNotEmpty) entry.text!];
    final meta = '$when · ${activitySource(entry)}';
    final semantic = [
      entry.title,
      meta,
      if (entry.result.isNotEmpty) entry.result,
      for (var i = 0; i < steps.length; i++) 'Step ${i + 1}: ${steps[i]}',
    ].join('. ');
    return Pressable(
      onTap: onTap,
      isButton: onTap != null,
      semanticLabel: semantic,
      excludeChildSemantics: true,
      radius: NovaRadii.rLg,
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        padding: const EdgeInsets.all(16),
        decoration: BoxDecoration(
          color: s.hovered || s.pressed ? NovaColors.outlinedFill : NovaColors.lite,
          borderRadius: NovaRadii.rLg,
          border: Border.all(color: NovaColors.liteEdge),
        ),
        child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text(entry.title, style: novaSans(16, 20, 600)),
                const SizedBox(height: 2),
                Text(meta, style: NovaText.caption.copyWith(height: 16 / 13, color: NovaColors.muted)),
              ]),
            ),
            if (entry.result.isNotEmpty) ...[
              const SizedBox(width: 12),
              NovaTag(entry.result, kind: _tagKind(entry.result)),
            ],
          ]),
          if (steps.isNotEmpty) ...[
            const SizedBox(height: 10),
            for (var i = 0; i < steps.length; i++)
              Padding(
                padding: EdgeInsets.only(top: i == 0 ? 0 : 4),
                child: Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  SizedBox(
                    width: 20,
                    child: Padding(
                      padding: const EdgeInsets.only(right: 4),
                      child: Text('${i + 1}.', textAlign: TextAlign.right, style: NovaText.label.weight(400).copyWith(color: NovaColors.ink2)),
                    ),
                  ),
                  Expanded(child: Text(steps[i], style: NovaText.label.weight(400).copyWith(color: NovaColors.ink2))),
                ]),
              ),
          ],
        ]),
      ),
    );
  }
}
