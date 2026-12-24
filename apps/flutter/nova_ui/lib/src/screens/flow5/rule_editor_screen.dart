import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import '../../app/shell.dart';
import '../../host/fake_host.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import '../../widgets/surfaces.dart';
import 'rule_text.dart';
import 'rule_widgets.dart';
import 'scheduled_screen.dart' show Flow5Routes;

/// New rule / Edit rule (canvas board "RuleEditor"). The route argument is
/// a [NovaTask] (an id above 0 edits that rule; 0 starts a new one from its
/// fields), a [SuggestedRule], or nothing. Save goes through `rules.check`
/// (its `ask` question shows above the buttons), then `rules.add` or
/// `rules.update`. Editing also offers `rules.delete`.
class RuleEditorScreen extends StatefulWidget {
  const RuleEditorScreen({super.key, this.initial});

  /// Null: read from the route arguments.
  final Object? initial;

  @override
  State<RuleEditorScreen> createState() => _RuleEditorScreenState();
}

class _RuleEditorScreenState extends State<RuleEditorScreen> {
  bool _started = false;
  NovaTask? _editing;
  late RuleFormData _f;
  late final TextEditingController _name, _words, _note, _request;
  String? _ask;
  bool _saving = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_started) return;
    _started = true;
    var arg = widget.initial ?? ModalRoute.of(context)?.settings.arguments;
    final h = NovaHostScope.maybeOf(context);
    if (arg == null && h is FakeHost) arg = h.previewArguments;
    if (arg is NovaTask) {
      _f = RuleFormData.fromTask(arg);
      if (arg.id > 0) _editing = arg;
    } else if (arg is SuggestedRule) {
      _f = _fromSuggested(arg);
    } else {
      _f = RuleFormData();
    }
    _name = TextEditingController(text: _f.name);
    _words = TextEditingController(text: _f.text);
    _note = TextEditingController(text: _f.note);
    _request = TextEditingController(text: _f.request);
  }

  static RuleFormData _fromSuggested(SuggestedRule s) {
    if (s.request != null) {
      return RuleFormData(what: RuleWhat.brief, request: s.request!, time: s.time.isEmpty ? '07:00' : s.time, days: s.days.isEmpty ? 'daily' : s.days);
    }
    final reply = '${s.title} ${s.description}'.toLowerCase().contains('reply');
    return reply ? RuleFormData(trigger: 'message', what: RuleWhat.writeReply, windowFrom: '22:00', windowTo: '08:00') : RuleFormData(time: '22:00');
  }

  @override
  void dispose() {
    _name.dispose();
    _words.dispose();
    _note.dispose();
    _request.dispose();
    super.dispose();
  }

  void _update(void Function() change) => setState(() {
    change();
    _ask = null;
  });

  Future<void> _leave() async {
    final nav = Navigator.of(context);
    if (!await nav.maybePop()) {
      if (mounted) context.novaGo(Flow5Routes.scheduled);
    }
  }

  Future<void> _save() async {
    _f
      ..name = _name.text
      ..text = _words.text
      ..note = _note.text
      ..request = _request.text;
    setState(() {
      _saving = true;
      _ask = null;
    });
    final host = context.host;
    try {
      final check = await host.rulesCheck(_f.toArgs());
      if (check.ask != null || check.task == null) {
        if (mounted) setState(() => _ask = check.ask ?? 'Something is missing. Check the rule and try again.');
        return;
      }
      final e = _editing;
      // The name is the person's own words: keep it as typed (or empty).
      final name = _f.name.trim();
      if (e != null) {
        await host.rulesUpdate(taskWith(check.task!, {'id': e.id, 'name': name, 'enabled': e.enabled, 'lastRunMs': e.lastRunMs, 'lastResult': e.lastResult}));
      } else {
        await host.rulesAdd(taskWith(check.task!, {'id': 0, 'name': name, 'enabled': true}));
      }
      if (mounted) await _leave();
    } on PlatformException catch (e) {
      if (mounted) setState(() => _ask = e.message ?? "Couldn't save the rule. Try again.");
    } catch (_) {
      if (mounted) setState(() => _ask = "Couldn't save the rule. Try again.");
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _delete() async {
    final yes = await showNovaSheet<bool>(
      context,
      alert: true,
      title: 'Delete this rule?',
      builder: (ctx) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          Text('It stops running, and its history goes too.', style: NovaText.body.copyWith(color: NovaColors.ink2)),
          const SizedBox(height: 20),
          Row(
            children: [
              Expanded(
                child: NovaButton.outlined(label: 'Keep it', expand: true, onPressed: () => Navigator.pop(ctx, false)),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: NovaButton.danger(label: 'Delete', expand: true, onPressed: () => Navigator.pop(ctx, true)),
              ),
            ],
          ),
        ],
      ),
    );
    if (yes != true || !mounted) return;
    try {
      await context.host.rulesDelete(_editing!.id);
      if (!mounted) return;
      final nav = Navigator.of(context);
      var atList = false;
      nav.popUntil((r) {
        if (r.settings.name == Flow5Routes.scheduled) atList = true;
        return atList || r.isFirst;
      });
      if (!atList && mounted) context.novaGo(Flow5Routes.scheduled);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't delete the rule. Try again.");
    }
  }

  @override
  Widget build(BuildContext context) {
    final f = _f;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        NovaTopBar(leading: NovaBackButton(onPressed: _leave)),
        Expanded(
          child: SingleChildScrollView(
            child: NovaColumn(
              maxWidth: NovaSpace.columnNarrow,
              padding: EdgeInsets.fromLTRB(20, 4, 20, 32 + MediaQuery.viewPaddingOf(context).bottom),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Semantics(header: true, child: Text(_editing == null ? 'New rule' : 'Edit rule', style: NovaText.headline)),
                  const SizedBox(height: 24),
                  NovaTextField(
                    label: 'Name',
                    controller: _name,
                    placeholder: 'Goodnight to Mom',
                    hint: 'Optional. Shown in your rules list.',
                  ),
                  const SizedBox(height: 24),
                  const RuleSectionTitle('When'),
                  const SizedBox(height: 8),
                  RadioCard(
                    title: 'At a time',
                    description: '${daysText(f.days)} at ${f.time}',
                    selected: f.isTimed,
                    onTap: () => _update(() => f.setTrigger('time')),
                  ),
                  const SizedBox(height: 8),
                  RadioCard(
                    title: 'When someone messages',
                    description: 'On WhatsApp, from a contact you pick',
                    selected: !f.isTimed,
                    onTap: () => _update(() => f.setTrigger('message')),
                  ),
                  const SizedBox(height: 8),
                  if (f.isTimed)
                    DayPicker(
                      days: f.days,
                      onChanged: (d) => _update(() => f.days = d),
                      trailing: TimePill(time: f.time, onChanged: (t) => _update(() => f.time = t)),
                    )
                  else ...[
                    ContactField(key: const ValueKey('from'), label: 'From', value: f.contact, onChanged: (v) => _update(() => f.contact = v)),
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        Expanded(
                          child: TimeBox(
                            label: 'Only from',
                            time: f.windowFrom,
                            semanticLabel: 'Only from',
                            placeholder: 'Any time',
                            onChanged: (t) => _update(() => f.windowFrom = t),
                          ),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: TimeBox(
                            label: 'To',
                            time: f.windowTo,
                            semanticLabel: 'To',
                            placeholder: 'Any time',
                            onChanged: (t) => _update(() => f.windowTo = t),
                          ),
                        ),
                      ],
                    ),
                    if (f.windowFrom.isNotEmpty || f.windowTo.isNotEmpty)
                      Align(
                        alignment: Alignment.centerLeft,
                        child: NovaButton.text(
                          label: 'Any time',
                          onPressed: () => _update(
                            () => f
                              ..windowFrom = ''
                              ..windowTo = '',
                          ),
                        ),
                      ),
                  ],
                  const SizedBox(height: 24),
                  const RuleSectionTitle('What'),
                  const SizedBox(height: 8),
                  for (final (w, title, desc) in const [
                    (RuleWhat.sendText, 'Send the same words', 'To a contact you pick'),
                    (RuleWhat.writeReply, 'Write a reply', 'NovaAgent reads the last 10 messages and replies'),
                    (RuleWhat.task, 'Do a task', 'NovaAgent finds and runs the tools itself'),
                    (RuleWhat.brief, 'Send me a brief', 'As a notification'),
                  ]) ...[
                    RadioCard(title: title, description: desc, selected: f.what == w, onTap: () => _update(() => f.setWhat(w))),
                    const SizedBox(height: 8),
                  ],
                  const SizedBox(height: 4),
                  ..._whatFields(f),
                  if (f.sends) ...[
                    const SizedBox(height: 16),
                    SwitchCard(
                      title: 'Ask me before it sends',
                      description: 'A notification with one Send button',
                      value: f.askMe,
                      onChanged: (v) => _update(() => f.askMe = v),
                    ),
                  ],
                  if (_ask != null) ...[
                    const SizedBox(height: 16),
                    Semantics(
                      liveRegion: true,
                      child: LiteCard(
                        color: NovaColors.warningTint,
                        radius: NovaRadii.rMd,
                        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
                        child: Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            NovaIcon(NovaIcons.info, size: 18, color: NovaColors.warning),
                            const SizedBox(width: 10),
                            Expanded(child: Text(_ask!, style: NovaText.label.weight(500))),
                          ],
                        ),
                      ),
                    ),
                  ],
                  const SizedBox(height: 20),
                  Row(
                    children: [
                      Expanded(
                        child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: _saving ? null : _leave),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: NovaButton.filled(label: 'Save rule', expand: true, loading: _saving, loadingLabel: 'Saving…', onPressed: _save),
                      ),
                    ],
                  ),
                  if (_editing != null) ...[
                    const SizedBox(height: 12),
                    Align(
                      alignment: Alignment.centerLeft,
                      child: NovaButton.text(label: 'Delete rule', icon: NovaIcons.trash, textColor: NovaColors.danger, onPressed: _saving ? null : _delete),
                    ),
                  ],
                ],
              ),
            ),
          ),
        ),
      ],
    );
  }

  List<Widget> _whatFields(RuleFormData f) {
    const gap = SizedBox(height: 12);
    switch (f.what) {
      case RuleWhat.sendText:
        return [
          if (f.isTimed) ...[ContactField(key: const ValueKey('to'), label: 'To', value: f.contact, onChanged: (v) => _update(() => f.contact = v)), gap],
          NovaTextField(label: 'Words', controller: _words, onChanged: (_) => _update(() {})),
        ];
      case RuleWhat.writeReply:
        return [
          NovaTextField(
            label: 'What the reply should say',
            controller: _note,
            placeholder: "I'm asleep, I'll call in the morning",
            hint: 'NovaAgent writes it in its own words from the chat.',
            maxLines: 3,
            minLines: 1,
            onChanged: (_) => _update(() {}),
          ),
        ];
      case RuleWhat.task:
        return [
          NovaTextField(
            label: 'Task',
            controller: _request,
            placeholder: 'Search the web for the top world news',
            maxLines: 3,
            minLines: 1,
            onChanged: (_) => _update(() {}),
          ),
          gap,
          ContactField(
            key: const ValueKey('deliver'),
            label: 'Send the result to',
            value: f.deliverTo,
            hint: 'Leave it empty to get a notification.',
            onChanged: (v) => _update(() => f.deliverTo = v),
          ),
        ];
      case RuleWhat.brief:
        return [
          NovaTextField(
            label: 'Brief about',
            controller: _request,
            placeholder: 'The weather and my first meeting',
            maxLines: 3,
            minLines: 1,
            onChanged: (_) => _update(() {}),
          ),
        ];
    }
  }
}
