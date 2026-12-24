import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/nova_app.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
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

/// Scheduled rules (canvas board "Scheduled"): every rule from the
/// `rules.list` topic with its switch (`rules.setEnabled`); a tap opens its
/// history. With no rules it offers `rules.suggested`.
class ScheduledScreen extends StatefulWidget {
  const ScheduledScreen({super.key});

  @override
  State<ScheduledScreen> createState() => _ScheduledScreenState();
}

class _ScheduledScreenState extends State<ScheduledScreen> {
  StreamSubscription<List<NovaTask>>? _sub;
  List<NovaTask>? _rules;
  Object? _error;
  List<SuggestedRule> _suggested = const [];
  bool _askedSuggested = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_sub == null) _watch();
  }

  void _watch() {
    _sub?.cancel();
    setState(() => _error = null);
    _sub = context.host.rulesList.listen(
      (list) {
        if (!mounted) return;
        setState(() => _rules = list);
        if (list.isEmpty && !_askedSuggested) _loadSuggested();
      },
      onError: (Object e) {
        if (mounted) setState(() => _error = e);
      },
    );
  }

  Future<void> _loadSuggested() async {
    _askedSuggested = true;
    try {
      final s = await context.host.rulesSuggested();
      if (mounted) setState(() => _suggested = s);
    } catch (_) {}
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<void> _setEnabled(NovaTask t, bool on) async {
    try {
      await context.host.rulesSetEnabled(t.id, on);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't change that rule. Try again.");
    }
  }

  void _open(NovaTask t) => context.novaPush(Flow5Routes.history, arguments: t.id);

  void _newRule([SuggestedRule? s]) => context.novaPush(Flow5Routes.editor, arguments: s);

  @override
  Widget build(BuildContext context) {
    final rules = _rules;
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
    } else if (rules.isEmpty) {
      body = _Empty(suggested: _suggested, onPick: _newRule);
    } else {
      body = Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          for (final r in rules) ...[RuleCard(rule: r, onOpen: () => _open(r), onToggle: (on) => _setEnabled(r, on)), const SizedBox(height: 12)],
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
                        const RulePageTitle('Scheduled rules', subtitle: 'Things NovaAgent does by itself, at a time or when someone messages.'),
                        const SizedBox(height: 32),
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

/// One rule in the list: name, when, last run, and its switch.
class RuleCard extends StatelessWidget {
  const RuleCard({super.key, required this.rule, required this.onOpen, required this.onToggle});
  final NovaTask rule;
  final VoidCallback onOpen;
  final ValueChanged<bool> onToggle;

  @override
  Widget build(BuildContext context) {
    final name = ruleName(rule);
    final when = ruleWhen(rule);
    final last = ruleLast(rule, NovaClock.now());
    return LiteCard(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 8),
      child: Row(
        children: [
          Expanded(
            child: Pressable(
              onTap: onOpen,
              semanticLabel: '$name. $when. $last',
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
                    const SizedBox(height: 2),
                    Text(last, style: NovaText.caption.copyWith(color: NovaColors.muted)),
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

class _Empty extends StatelessWidget {
  const _Empty({required this.suggested, required this.onPick});
  final List<SuggestedRule> suggested;
  final ValueChanged<SuggestedRule?> onPick;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      NovaEmptyState(
        icon: NovaIcons.calendar,
        title: 'No rules yet',
        message: 'Say “every morning at 7, tell me the weather”, or start from one below.',
        actionLabel: 'New rule',
        onAction: () => onPick(null),
      ),
      if (suggested.isNotEmpty) ...[
        const NovaSectionTitle('Start from one of these'),
        NovaRowGroup(
          children: [for (final s in suggested) NovaRow(title: s.title, description: s.description, chevron: true, onTap: () => onPick(s))],
        ),
      ],
    ],
  );
}
