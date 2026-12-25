import 'dart:async';

import 'package:flutter/services.dart';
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
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'rule_text.dart';
import 'rule_widgets.dart';

/// Route names of flow 5.
abstract final class Flow5Routes {
  static const scheduled = 'Scheduled';
  static const editor = 'RuleEditor';
  static const history = 'RuleHistory';
}

/// Scheduled rules (canvas board "Scheduled"): exact-alarm banner, waiting
/// ask-me cards, Coming up (sorted by next run), Paused, Ask in chat, and
/// Ready-made rules from `rules.suggested`.
class ScheduledScreen extends StatefulWidget {
  const ScheduledScreen({super.key});

  @override
  State<ScheduledScreen> createState() => _ScheduledScreenState();
}

class _ScheduledScreenState extends State<ScheduledScreen> {
  StreamSubscription<List<NovaTask>>? _sub;
  StreamSubscription<AppLifecycle>? _lifecycleSub;
  final Map<int, StreamSubscription<List<RuleRun>>> _runSubs = {};
  final Map<int, RuleRun> _waitingRuns = {};
  final Set<(int, int)> _dismissedWaiting = {};
  final Set<int> _sendingWaiting = {};

  List<NovaTask>? _rules;
  Object? _error;
  bool _exactAlarmsAllowed = true;
  List<SuggestedRule> _suggested = const [];
  final Set<String> _addedSuggested = {};
  final Set<String> _addingSuggested = {};

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_sub == null) {
      _watch();
      _checkExactAlarms();
      _loadSuggested();
      _lifecycleSub = context.host.appLifecycle.listen((lc) {
        if (lc.resumed) _checkExactAlarms();
      }, onError: (Object _) {});
    }
  }

  void _watch() {
    _sub?.cancel();
    setState(() => _error = null);
    _sub = context.host.rulesList.listen(
      (list) {
        if (!mounted) return;
        setState(() => _rules = list);
        _syncWaitingWatches(list);
      },
      onError: (Object e) {
        if (mounted) setState(() => _error = e);
      },
    );
  }

  void _syncWaitingWatches(List<NovaTask> rules) {
    final ids = {
      for (final r in rules)
        if (r.isTimed && r.mode == 'ask_me') r.id,
    };
    for (final stale in _runSubs.keys.where((id) => !ids.contains(id)).toList()) {
      _runSubs.remove(stale)?.cancel();
      _waitingRuns.remove(stale);
      _dismissedWaiting.removeWhere((k) => k.$1 == stale);
    }
    final host = context.host;
    for (final id in ids) {
      if (_runSubs.containsKey(id)) continue;
      _runSubs[id] = host.ruleRuns(id).listen((runs) {
        if (!mounted) return;
        RuleRun? newest;
        for (final r in runs) {
          if (newest == null || r.atMs >= newest.atMs) newest = r;
        }
        setState(() {
          if (newest != null && newest.canSend) {
            _waitingRuns[id] = newest;
          } else {
            _waitingRuns.remove(id);
          }
        });
      }, onError: (Object _) {});
    }
  }

  Future<void> _checkExactAlarms() async {
    try {
      final allowed = await context.host.rulesExactAlarms();
      if (mounted) setState(() => _exactAlarmsAllowed = allowed);
    } on NovaUnsupported {
      if (mounted) setState(() => _exactAlarmsAllowed = true);
    } catch (_) {}
  }

  Future<void> _openExactAlarms() async {
    try {
      await context.host.rulesOpenExactAlarms();
    } on NovaUnsupported {
      // Nothing to open on this platform.
    } catch (_) {}
  }

  Future<void> _loadSuggested() async {
    try {
      final s = await context.host.rulesSuggested();
      if (mounted) setState(() => _suggested = s);
    } catch (_) {}
  }

  @override
  void dispose() {
    _sub?.cancel();
    _lifecycleSub?.cancel();
    for (final s in _runSubs.values) {
      s.cancel();
    }
    super.dispose();
  }

  Future<void> _setEnabled(NovaTask t, bool on) async {
    try {
      await context.host.rulesSetEnabled(t.id, on);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't change that rule. Try again.");
    }
  }

  Future<void> _sendWaiting(NovaTask rule, RuleRun run) async {
    setState(() => _sendingWaiting.add(rule.id));
    try {
      final result = await context.host.rulesSendWaiting(rule.id, atMs: run.atMs, text: run.text);
      if (!mounted) return;
      final failed = result.startsWith('failed');
      final i = result.indexOf(':');
      final detail = i < 0 ? '' : result.substring(i + 1).trim();
      showNovaSnackbar(context, failed ? "Couldn't send it. $detail".trim() : 'Sent');
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't send it.");
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't send it. Try again.");
    } finally {
      if (mounted) setState(() => _sendingWaiting.remove(rule.id));
    }
  }

  Future<void> _addSuggested(SuggestedRule s) async {
    setState(() => _addingSuggested.add(s.title));
    try {
      await context.host.rulesAdd(
        NovaTask(
          name: s.title,
          request: s.request ?? s.title,
          time: s.time,
          days: s.days,
          enabled: true,
          trigger: 'time',
          action: 'agent',
          deliver: 'notify',
          mode: 'auto',
        ),
      );
      if (mounted) setState(() => _addedSuggested.add(s.title));
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? "Couldn't add that rule.");
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't add that rule. Try again.");
    } finally {
      if (mounted) setState(() => _addingSuggested.remove(s.title));
    }
  }

  void _open(NovaTask t) => context.novaPush(Flow5Routes.history, arguments: t.id);

  void _newRule() => context.novaPush(Flow5Routes.editor);

  void _askInChat() {
    context.host.chatNew();
    context.novaGo(NovaRoutes.main);
  }

  @override
  Widget build(BuildContext context) {
    final now = NovaClock.now();
    final rules = _rules;
    final visibleSuggested = [
      for (final s in _suggested)
        if (!_addedSuggested.contains(s.title) &&
            !(rules ?? const <NovaTask>[]).any((r) => r.name.trim().toLowerCase() == s.title.trim().toLowerCase()))
          s,
    ];
    final Widget body;
    if (_error != null && rules == null) {
      body = Padding(
        padding: const EdgeInsets.only(top: 24),
        child: NovaEmptyState(
          icon: NovaIcons.warning,
          title: "Couldn't load your rules",
          message: 'Something went wrong on this device. Try again in a moment.',
          actionLabel: 'Try again',
          onAction: _watch,
        ),
      );
    } else if (rules == null) {
      body = const Padding(
        padding: EdgeInsets.only(top: 40),
        child: Center(child: NovaSpinner(size: 24)),
      );
    } else {
      final upcoming = [for (final r in rules) if (r.enabled) r]..sort(compareNextRun);
      final paused = [for (final r in rules) if (!r.enabled) r];
      final waiting = [
        for (final r in rules)
          if (r.isTimed && r.mode == 'ask_me')
            if (_waitingRuns[r.id] case final w? when w.canSend && !_dismissedWaiting.contains((r.id, w.atMs))) (r, w),
      ];
      body = Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (!_exactAlarmsAllowed) ...[
            _ExactAlarmBanner(onAllow: _openExactAlarms),
            const SizedBox(height: 12),
          ],
          for (final (r, w) in waiting) ...[
            _WaitingCard(
              rule: r,
              run: w,
              now: now,
              sending: _sendingWaiting.contains(r.id),
              onNotNow: () => setState(() => _dismissedWaiting.add((r.id, w.atMs))),
              onSend: () => _sendWaiting(r, w),
            ),
            const SizedBox(height: 12),
          ],
          if (rules.isEmpty) ...[
            const SizedBox(height: 12),
            NovaEmptyState(
              icon: NovaIcons.calendar,
              title: 'No rules yet',
              message: 'Say “every morning at 7, tell me the weather”, or start from one below.',
              actionLabel: 'New rule',
              onAction: _newRule,
            ),
            const SizedBox(height: 12),
          ],
          if (upcoming.isNotEmpty) ...[
            const NovaSectionTitle('Coming up', top: 16),
            for (final r in upcoming) ...[
              RuleCard(rule: r, meta: ruleMeta(r, now), onOpen: () => _open(r), onToggle: (on) => _setEnabled(r, on)),
              const SizedBox(height: 12),
            ],
          ],
          if (paused.isNotEmpty) ...[
            const NovaSectionTitle('Paused', top: 16),
            for (final r in paused) ...[
              RuleCard(rule: r, meta: ruleMeta(r, now), onOpen: () => _open(r), onToggle: (on) => _setEnabled(r, on)),
              const SizedBox(height: 12),
            ],
          ],
          const SizedBox(height: 4),
          _AskInChatRow(onTap: _askInChat),
          if (visibleSuggested.isNotEmpty) ...[
            const SizedBox(height: 12),
            const NovaSectionTitle('Ready-made rules', top: 16),
            _SuggestedCard(
              suggested: visibleSuggested,
              adding: _addingSuggested,
              onAdd: _addSuggested,
            ),
          ],
        ],
      );
    }
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const NovaTopBar(),
        Expanded(
          child: Stack(
            children: [
              Positioned.fill(
                child: SingleChildScrollView(
                  child: NovaColumn(
                    maxWidth: NovaSpace.columnNarrow,
                    // Room for the New rule button and the system bar.
                    padding: EdgeInsets.fromLTRB(20, 4, 20, 112 + MediaQuery.viewPaddingOf(context).bottom),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        const RulePageTitle(
                          'Scheduled rules',
                          subtitle: 'Things NovaAgent does by itself: at a time, or when someone messages.',
                        ),
                        const SizedBox(height: 12),
                        body,
                      ],
                    ),
                  ),
                ),
              ),
              Positioned(
                right: 20,
                bottom: 24 + MediaQuery.viewPaddingOf(context).bottom,
                child: NewRuleButton(onPressed: _newRule),
              ),
            ],
          ),
        ),
      ],
    );
  }
}

class _ExactAlarmBanner extends StatelessWidget {
  const _ExactAlarmBanner({required this.onAllow});
  final VoidCallback onAllow;

  @override
  Widget build(BuildContext context) => Semantics(
    liveRegion: true,
    child: DecoratedBox(
      decoration: const BoxDecoration(color: NovaColors.warningTint, borderRadius: NovaRadii.rLg),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 12, 12, 12),
        child: Row(
          children: [
            NovaIcon(NovaIcons.clock, size: 20, color: NovaColors.warning),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text('Rules may run a few minutes late', style: NovaText.label),
                  const SizedBox(height: 2),
                  Text('Exact alarms are off for NovaAgent.', style: NovaText.caption.copyWith(color: NovaColors.ink2)),
                ],
              ),
            ),
            const SizedBox(width: 12),
            NovaButton.outlined(label: 'Allow', onPressed: onAllow),
          ],
        ),
      ),
    ),
  );
}

class _WaitingCard extends StatelessWidget {
  const _WaitingCard({
    required this.rule,
    required this.run,
    required this.now,
    required this.sending,
    required this.onNotNow,
    required this.onSend,
  });
  final NovaTask rule;
  final RuleRun run;
  final DateTime now;
  final bool sending;
  final VoidCallback onNotNow;
  final VoidCallback onSend;

  @override
  Widget build(BuildContext context) {
    final target = rule.action == 'agent' ? rule.deliver : rule.contact;
    final ask = target.isNotEmpty ? 'Send $target this on WhatsApp?' : 'Send this on WhatsApp?';
    return Semantics(
      label: 'Waiting for you',
      container: true,
      child: LiteCard(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Wrap(
              spacing: 10,
              runSpacing: 4,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                const NovaTag.waiting(label: 'Waiting for you'),
                Text('${ruleName(rule)} · ${runTime(run, now)}', style: NovaText.caption.copyWith(color: NovaColors.muted)),
              ],
            ),
            const SizedBox(height: 12),
            Text(ask, style: NovaText.body),
            const SizedBox(height: 12),
            DecoratedBox(
              decoration: const BoxDecoration(color: NovaColors.surface, borderRadius: NovaRadii.rSm),
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                child: Text(run.text, style: NovaText.bodyLg),
              ),
            ),
            const SizedBox(height: 12),
            Row(
              children: [
                Expanded(
                  child: NovaButton.outlined(label: 'Not now', expand: true, onPressed: sending ? null : onNotNow),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: NovaButton.filled(
                    label: 'Send once',
                    expand: true,
                    loading: sending,
                    loadingLabel: 'Sending…',
                    onPressed: onSend,
                  ),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

/// One rule in the list: name, when, next/status line, and its switch.
class RuleCard extends StatelessWidget {
  const RuleCard({super.key, required this.rule, required this.meta, required this.onOpen, required this.onToggle});
  final NovaTask rule;
  final String meta;
  final VoidCallback onOpen;
  final ValueChanged<bool> onToggle;

  @override
  Widget build(BuildContext context) {
    final name = ruleName(rule);
    final when = ruleWhen(rule);
    return LiteCard(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
      child: Row(
        children: [
          Expanded(
            child: Pressable(
              onTap: onOpen,
              semanticLabel: meta.isEmpty ? '$name. $when' : '$name. $when. $meta',
              excludeChildSemantics: true,
              radius: NovaRadii.rMd,
              builder: (context, s) => Padding(
                padding: const EdgeInsets.symmetric(vertical: 8),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(name, style: NovaText.title, maxLines: 2, overflow: TextOverflow.ellipsis),
                    const SizedBox(height: 4),
                    Text(when, style: novaSans(14, 20, 400, color: NovaColors.ink2)),
                    if (meta.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(meta, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                    ],
                  ],
                ),
              ),
            ),
          ),
          const SizedBox(width: 14),
          NovaSwitch(value: rule.enabled, onChanged: onToggle, semanticLabel: name),
        ],
      ),
    );
  }
}

class _AskInChatRow extends StatelessWidget {
  const _AskInChatRow({required this.onTap});
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onTap,
    radius: NovaRadii.rLg,
    semanticLabel: 'Or just ask in chat. Every weekday at 7, tell me if I need an umbrella.',
    excludeChildSemantics: true,
    builder: (context, s) => AnimatedContainer(
      duration: NovaMotion.of(context),
      constraints: const BoxConstraints(minHeight: 64),
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      decoration: BoxDecoration(
        color: s.hovered || s.pressed ? NovaColors.indigoTintHover : NovaColors.indigoTint,
        borderRadius: NovaRadii.rLg,
      ),
      child: Row(
        children: [
          NovaIcon(NovaIcons.message, size: 22, color: NovaColors.indigoText),
          const SizedBox(width: 14),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text('Or just ask in chat', style: NovaText.label.copyWith(color: NovaColors.indigoText)),
                const SizedBox(height: 2),
                Text('“Every weekday at 7, tell me if I need an umbrella.”', style: NovaText.caption.copyWith(color: NovaColors.ink2)),
              ],
            ),
          ),
        ],
      ),
    ),
  );
}

class _SuggestedCard extends StatelessWidget {
  const _SuggestedCard({required this.suggested, required this.adding, required this.onAdd});
  final List<SuggestedRule> suggested;
  final Set<String> adding;
  final ValueChanged<SuggestedRule> onAdd;

  @override
  Widget build(BuildContext context) => LiteCard(
    padding: EdgeInsets.zero,
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        for (final s in suggested)
          DecoratedBox(
            decoration: const BoxDecoration(border: Border(bottom: BorderSide(color: NovaColors.line))),
            child: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 64),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 8, 8, 8),
                child: Row(
                  children: [
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          Text(s.title, style: NovaText.rowTitle),
                          if (s.description.isNotEmpty) ...[
                            const SizedBox(height: 2),
                            Text(s.description, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                          ],
                        ],
                      ),
                    ),
                    const SizedBox(width: 12),
                    NovaButton.tonal(
                      label: 'Add',
                      semanticLabel: 'Add ${s.title}',
                      loading: adding.contains(s.title),
                      loadingLabel: 'Adding…',
                      onPressed: () => onAdd(s),
                    ),
                  ],
                ),
              ),
            ),
          ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
          child: Text('These only read and tell you. None of them sends anything.', style: NovaText.caption.copyWith(color: NovaColors.muted)),
        ),
      ],
    ),
  );
}
