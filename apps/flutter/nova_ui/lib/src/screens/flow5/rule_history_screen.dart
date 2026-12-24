import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../app/nova_app.dart';
import '../../app/shell.dart';
import '../../host/fake_host.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/lists.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'rule_text.dart';
import 'rule_widgets.dart';
import 'scheduled_screen.dart' show Flow5Routes;

/// The rule id a route was opened with (an int argument); in previews,
/// [FakeHost.previewArguments].
int? ruleIdArgument(BuildContext context) {
  final a = ModalRoute.of(context)?.settings.arguments;
  if (a is int) return a;
  if (a is num) return a.toInt();
  if (a is String) return int.tryParse(a);
  if (a is NovaTask) return a.id;
  final h = NovaHostScope.maybeOf(context);
  if (h is FakeHost && h.previewArguments is int) return h.previewArguments as int;
  return null;
}

enum _RunTab { today, yesterday, all }

/// One rule's history (canvas board "RuleHistory"): its switch, Edit
/// schedule, Run now, run counts and the `rules.runs` list with Today /
/// Yesterday / All. A waiting run can be sent from here (`rules.sendWaiting`).
class RuleHistoryScreen extends StatefulWidget {
  const RuleHistoryScreen({super.key, this.ruleId});

  /// Null: read from the route arguments.
  final int? ruleId;

  @override
  State<RuleHistoryScreen> createState() => _RuleHistoryScreenState();
}

class _RuleHistoryScreenState extends State<RuleHistoryScreen> {
  int? _id;
  StreamSubscription<List<NovaTask>>? _rulesSub;
  StreamSubscription<List<RuleRun>>? _runsSub;
  NovaTask? _rule;
  bool _rulesLoaded = false;
  List<RuleRun>? _runs;
  Object? _error;
  _RunTab _tab = _RunTab.all;
  bool _running = false;
  final Set<int> _sending = {};

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_id == null) {
      _id = widget.ruleId ?? ruleIdArgument(context);
      _watch();
    }
  }

  void _watch() {
    final id = _id;
    _rulesSub?.cancel();
    _runsSub?.cancel();
    setState(() => _error = null);
    if (id == null) return;
    final host = context.host;
    _rulesSub = host.rulesList.listen(
      (list) {
        if (!mounted) return;
        setState(() {
          _rulesLoaded = true;
          _rule = list.where((r) => r.id == id).firstOrNull;
        });
      },
      onError: (Object e) {
        if (mounted) setState(() => _error = e);
      },
    );
    _runsSub = host
        .ruleRuns(id)
        .listen(
          (runs) {
            if (mounted) setState(() => _runs = runs);
          },
          onError: (Object e) {
            if (mounted) setState(() => _error = e);
          },
        );
  }

  @override
  void dispose() {
    _rulesSub?.cancel();
    _runsSub?.cancel();
    super.dispose();
  }

  Future<void> _toggle(bool on) async {
    try {
      await context.host.rulesSetEnabled(_rule!.id, on);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't change that rule. Try again.");
    }
  }

  Future<void> _runNow() async {
    setState(() => _running = true);
    try {
      await context.host.rulesRunNow(_rule!.id);
      if (mounted) showNovaSnackbar(context, 'Running it now. The result shows here.');
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't run it. Try again.");
    } finally {
      if (mounted) setState(() => _running = false);
    }
  }

  Future<void> _send(RuleRun r) async {
    setState(() => _sending.add(r.atMs));
    try {
      final result = await context.host.rulesSendWaiting(_rule!.id, atMs: r.atMs, text: r.text);
      if (!mounted) return;
      showNovaSnackbar(context, result.startsWith('failed') ? "Couldn't send it. ${_after(result)}".trim() : 'Sent');
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't send it.");
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't send it. Try again.");
    } finally {
      if (mounted) setState(() => _sending.remove(r.atMs));
    }
  }

  static String _after(String result) {
    final i = result.indexOf(':');
    return i < 0 ? '' : result.substring(i + 1).trim();
  }

  void _copy(RuleRun r) {
    Clipboard.setData(ClipboardData(text: r.text));
    showNovaSnackbar(context, 'Copied');
  }

  Future<void> _editSchedule() async {
    final rule = _rule!;
    final changes = await showNovaSheet<JsonMap>(
      context,
      alert: true,
      title: 'Edit schedule',
      builder: (ctx) => _EditSchedule(rule: rule),
    );
    if (changes == null || !mounted) return;
    try {
      await context.host.rulesUpdate(taskWith(rule, changes));
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't save the schedule.");
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't save the schedule. Try again.");
    }
  }

  void _editRule() => context.novaPush(Flow5Routes.editor, arguments: _rule);

  @override
  Widget build(BuildContext context) {
    final rule = _rule;
    final Widget body;
    if (_error != null) {
      body = NovaEmptyState(
        icon: NovaIcons.warning,
        title: "Couldn't load this rule",
        message: 'Something went wrong on this device. Try again in a moment.',
        actionLabel: 'Try again',
        onAction: _watch,
      );
    } else if (_id == null) {
      // Opened without a rule id (e.g. a preview with no arguments).
      body = NovaEmptyState(
        icon: NovaIcons.calendar,
        title: 'Pick a rule',
        message: 'Open a rule from Scheduled rules to see its runs.',
        actionLabel: 'All rules',
        onAction: () => context.novaGo(Flow5Routes.scheduled),
      );
    } else if (_rulesLoaded && rule == null) {
      body = NovaEmptyState(
        icon: NovaIcons.calendar,
        title: 'This rule is gone',
        message: 'It may have been deleted. Your other rules are still in Scheduled rules.',
        actionLabel: 'All rules',
        onAction: () => context.novaGo(Flow5Routes.scheduled),
      );
    } else if (rule == null) {
      body = const Padding(
        padding: EdgeInsets.only(top: 40),
        child: Center(child: NovaSpinner(size: 24)),
      );
    } else {
      body = _details(rule);
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        NovaTopBar(
          leading: const NovaBackButton(),
          actions: [if (rule != null) NovaIconButton(icon: NovaIcons.edit, semanticLabel: 'Edit rule', iconSize: 22, onPressed: _editRule)],
        ),
        Expanded(
          child: SingleChildScrollView(
            child: NovaColumn(maxWidth: NovaSpace.columnNarrow, padding: EdgeInsets.fromLTRB(20, 4, 20, 32 + MediaQuery.viewPaddingOf(context).bottom), child: body),
          ),
        ),
      ],
    );
  }

  Widget _details(NovaTask rule) {
    final now = NovaClock.now();
    final all = [...?_runs]..sort((a, b) => b.atMs.compareTo(a.atMs));
    final shown = [
      for (final r in all)
        if (switch (_tab) {
          _RunTab.today => daysAgo(DateTime.fromMillisecondsSinceEpoch(r.atMs), now) == 0,
          _RunTab.yesterday => daysAgo(DateTime.fromMillisecondsSinceEpoch(r.atMs), now) == 1,
          _RunTab.all => true,
        })
          r,
    ];
    final good = all.where((r) => r.status == 'Done').length;
    final bad = all.where((r) => r.status == 'Failed').length;
    final name = ruleName(rule);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        RulePageTitle(
          name,
          subtitle: ruleWhen(rule),
          trailing: NovaSwitch(value: rule.enabled, onChanged: _toggle, semanticLabel: name),
        ),
        const SizedBox(height: 12),
        Wrap(
          spacing: 8,
          runSpacing: 8,
          children: [
            NovaButton.filled(label: 'Edit schedule', icon: NovaIcons.edit, onPressed: _editSchedule),
            NovaButton.outlined(label: 'Run now', loading: _running, loadingLabel: 'Running…', onPressed: _runNow),
          ],
        ),
        const SizedBox(height: 20),
        Row(
          children: [
            Expanded(
              child: _Stat(value: _runs == null ? '–' : '${all.length}', label: 'Total runs'),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: _Stat(value: _runs == null ? '–' : '$good', label: 'Succeeded'),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: _Stat(value: _runs == null ? '–' : '$bad', label: 'Failed'),
            ),
          ],
        ),
        const SizedBox(height: 20),
        Semantics(
          label: 'Show runs',
          container: true,
          child: Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              for (final (t, label) in const [(_RunTab.today, 'Today'), (_RunTab.yesterday, 'Yesterday'), (_RunTab.all, 'All')])
                _TabChip(label: label, on: _tab == t, onTap: () => setState(() => _tab = t)),
            ],
          ),
        ),
        const SizedBox(height: 12),
        if (_runs == null)
          const Padding(
            padding: EdgeInsets.all(24),
            child: Center(child: NovaSpinner(size: 20)),
          )
        else if (shown.isEmpty)
          LiteCard(
            padding: const EdgeInsets.all(18),
            child: Text(switch (_tab) {
              _RunTab.today => 'No runs today.',
              _RunTab.yesterday => 'No runs yesterday.',
              _RunTab.all => 'No runs yet.',
            }, style: novaSans(14, 20, 400, color: NovaColors.muted)),
          )
        else
          LiteCard(
            padding: EdgeInsets.zero,
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                for (var i = 0; i < shown.length; i++)
                  _RunRow(
                    run: shown[i],
                    time: runTime(shown[i], now),
                    sends: ruleSends(rule.action, rule.deliver),
                    last: i == shown.length - 1,
                    sending: _sending.contains(shown[i].atMs),
                    onCopy: () => _copy(shown[i]),
                    onSend: () => _send(shown[i]),
                  ),
              ],
            ),
          ),
      ],
    );
  }
}

class _Stat extends StatelessWidget {
  const _Stat({required this.value, required this.label});
  final String value, label;

  @override
  Widget build(BuildContext context) => MergeSemantics(
    child: LiteCard(
      radius: NovaRadii.rMd,
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(value, style: novaSans(22, 28, 600)),
          Text(label, style: novaSans(12, 16, 400, color: NovaColors.muted)),
        ],
      ),
    ),
  );
}

class _TabChip extends StatelessWidget {
  const _TabChip({required this.label, required this.on, required this.onTap});
  final String label;
  final bool on;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onTap,
    semanticLabel: label,
    toggled: on,
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      height: 44,
      padding: const EdgeInsets.symmetric(horizontal: 18),
      decoration: BoxDecoration(color: on ? const Color(0xFFDBE4FF) : const Color.fromRGBO(255, 255, 255, 0.6), borderRadius: NovaRadii.rPill),
      child: Center(widthFactor: 1, child: Text(label, style: novaSans(13, 18, 600))),
    ),
  );
}

class _RunRow extends StatelessWidget {
  const _RunRow({
    required this.run,
    required this.time,
    required this.sends,
    required this.last,
    required this.sending,
    required this.onCopy,
    required this.onSend,
  });
  final RuleRun run;
  final String time;
  final bool sends, last, sending;
  final VoidCallback onCopy, onSend;

  @override
  Widget build(BuildContext context) {
    final tag = switch (run.status) {
      'Waiting' => const NovaTag.waiting(),
      'Failed' => NovaTag(sends || run.canSend || run.label == 'Not sent' ? 'Not sent' : 'Failed', kind: NovaTagKind.stopped),
      _ => NovaTag.done(label: run.label == 'Sent' ? 'Sent' : 'Done'),
    };
    return Container(
      padding: const EdgeInsets.fromLTRB(18, 10, 4, 10),
      decoration: BoxDecoration(
        border: last ? null : const Border(bottom: BorderSide(color: NovaColors.line)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(
                child: Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: MergeSemantics(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(time, style: NovaText.rowTitle),
                        if (run.text.isNotEmpty) ...[const SizedBox(height: 2), Text(run.text, style: NovaText.caption.copyWith(color: NovaColors.muted))],
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(width: 12),
              Padding(padding: const EdgeInsets.only(top: 4), child: tag),
              if (run.text.isNotEmpty)
                NovaIconButton(icon: NovaIcons.copy, semanticLabel: 'Copy', iconSize: 18, color: NovaColors.muted, onPressed: onCopy)
              else
                const SizedBox(width: 12),
            ],
          ),
          if (run.canSend) ...[
            const SizedBox(height: 10),
            Align(
              alignment: Alignment.centerLeft,
              child: NovaButton.filled(label: 'Send', icon: NovaIcons.send, loading: sending, loadingLabel: 'Sending…', onPressed: onSend),
            ),
          ],
        ],
      ),
    );
  }
}

/// The Edit schedule dialog: days and time for a timed rule, From / To for
/// a message rule. Pops with the changed task fields.
class _EditSchedule extends StatefulWidget {
  const _EditSchedule({required this.rule});
  final NovaTask rule;

  @override
  State<_EditSchedule> createState() => _EditScheduleState();
}

class _EditScheduleState extends State<_EditSchedule> {
  late String _days = widget.rule.days.isEmpty ? 'daily' : widget.rule.days;
  late String _time = widget.rule.time.isEmpty ? '07:00' : widget.rule.time;
  late String _from = widget.rule.windowFrom;
  late String _to = widget.rule.windowTo;

  bool get _timed => widget.rule.isTimed;

  bool get _valid => _timed ? _time.isNotEmpty && parseDays(_days).isNotEmpty : (_from.isEmpty == _to.isEmpty);

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    mainAxisSize: MainAxisSize.min,
    children: [
      if (_timed) ...[
        DayPicker(days: _days, strong: true, gap: 6, onChanged: (d) => setState(() => _days = d)),
        const SizedBox(height: 14),
        TimeBox(time: _time, semanticLabel: 'Time', onChanged: (t) => setState(() => _time = t)),
      ] else
        Row(
          children: [
            Expanded(
              child: TimeBox(label: 'From', time: _from, semanticLabel: 'From', onChanged: (t) => setState(() => _from = t)),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: TimeBox(label: 'To', time: _to, semanticLabel: 'To', onChanged: (t) => setState(() => _to = t)),
            ),
          ],
        ),
      const SizedBox(height: 14),
      Row(
        children: [
          Expanded(
            child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: () => Navigator.pop(context)),
          ),
          const SizedBox(width: 8),
          Expanded(
            child: NovaButton.filled(
              label: 'Save',
              expand: true,
              onPressed: _valid
                  ? () => Navigator.pop<JsonMap>(context, _timed ? {'days': _days, 'time': _time} : {'windowFrom': _from, 'windowTo': _to})
                  : null,
            ),
          ),
        ],
      ),
    ],
  );
}
