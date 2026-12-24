// Small pieces the flow 5 screens share: the New rule button, radio cards,
// day chips, time fields, the switch card and the contact field.
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show showTimePicker, TimeOfDay;

import '../../host/models.dart' show NovaUnsupported;
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'rule_text.dart';

/// The 56px floating "New rule" pill at the bottom right.
class NewRuleButton extends StatelessWidget {
  const NewRuleButton({super.key, required this.onPressed, this.label = 'New rule'});
  final VoidCallback onPressed;
  final String label;

  static const _radius = BorderRadius.all(Radius.circular(28));
  static const _shadow = [BoxShadow(color: Color.fromRGBO(30, 58, 138, 0.3), offset: Offset(0, 12), blurRadius: 32)];

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onPressed,
    semanticLabel: label,
    excludeChildSemantics: true,
    builder: (context, s) => CustomPaint(
      painter: const OuterShadowPainter(_radius, _shadow),
      child: AnimatedContainer(
        duration: NovaMotion.of(context),
        height: 56,
        padding: const EdgeInsets.symmetric(horizontal: 22),
        decoration: BoxDecoration(color: s.hovered || s.pressed ? NovaColors.indigoDeep : NovaColors.indigo, borderRadius: _radius),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            NovaIcon(NovaIcons.plus, size: 20, color: NovaColors.surface, strokeWidth: 2),
            const SizedBox(width: 8),
            Text(label, style: novaSans(15, 22, 600, color: NovaColors.surface)),
          ],
        ),
      ),
    ),
  );
}

/// The page title (Headline) and its 14px line under it.
class RulePageTitle extends StatelessWidget {
  const RulePageTitle(this.title, {super.key, this.subtitle, this.trailing});
  final String title;
  final String? subtitle;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) => Row(
    crossAxisAlignment: CrossAxisAlignment.start,
    children: [
      Expanded(
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          mainAxisSize: MainAxisSize.min,
          children: [
            Semantics(header: true, child: Text(title, style: NovaText.headline)),
            if (subtitle != null) ...[const SizedBox(height: 6), Text(subtitle!, style: novaSans(14, 20, 400, color: NovaColors.muted))],
          ],
        ),
      ),
      if (trailing != null) ...[const SizedBox(width: 12), trailing!],
    ],
  );
}

/// A section heading in the editor ("When", "What").
class RuleSectionTitle extends StatelessWidget {
  const RuleSectionTitle(this.text, {super.key});
  final String text;
  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.symmetric(horizontal: 4),
    child: Semantics(header: true, child: Text(text, style: NovaText.label)),
  );
}

/// One choice in a radio group: a card with a dot, a title and a line.
class RadioCard extends StatelessWidget {
  const RadioCard({super.key, required this.title, required this.description, required this.selected, required this.onTap});
  final String title, description;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Semantics(
    inMutuallyExclusiveGroup: true,
    checked: selected,
    child: Pressable(
      onTap: onTap,
      semanticLabel: '$title. $description',
      excludeChildSemantics: true,
      radius: const BorderRadius.all(Radius.circular(18)),
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        padding: EdgeInsets.symmetric(horizontal: selected ? 15 : 16, vertical: selected ? 13 : 14),
        decoration: BoxDecoration(
          color: selected || s.hovered ? NovaColors.outlinedFill : const Color.fromRGBO(255, 255, 255, 0.5),
          borderRadius: const BorderRadius.all(Radius.circular(18)),
          border: selected ? Border.all(color: NovaColors.indigo, width: 2) : Border.all(color: NovaColors.liteEdge),
        ),
        child: Row(
          children: [
            Container(
              width: 22,
              height: 22,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                border: Border.all(color: selected ? NovaColors.indigo : NovaColors.switchOff, width: selected ? 7 : 2),
              ),
            ),
            const SizedBox(width: 14),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(title, style: novaSans(15, 22, 600)),
                  Text(description, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                ],
              ),
            ),
          ],
        ),
      ),
    ),
  );
}

/// A 48px day toggle. [strong] uses indigo for "on" (the Edit schedule
/// dialog); otherwise on is the Selected fill (the editor).
class DayChip extends StatelessWidget {
  const DayChip({super.key, required this.label, required this.on, required this.onTap, this.strong = false});
  final String label;
  final bool on, strong;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final Color bg, fg;
    if (strong) {
      bg = on ? NovaColors.indigo : NovaColors.selected;
      fg = on ? NovaColors.surface : NovaColors.ink;
    } else {
      bg = on ? NovaColors.selected : const Color.fromRGBO(255, 255, 255, 0.5);
      fg = on ? NovaColors.ink : NovaColors.muted;
    }
    return Pressable(
      onTap: onTap,
      semanticLabel: label,
      toggled: on,
      excludeChildSemantics: true,
      builder: (context, s) => AnimatedContainer(
        duration: NovaMotion.of(context),
        constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
        padding: const EdgeInsets.symmetric(horizontal: 8),

        decoration: BoxDecoration(
          color: bg,
          borderRadius: NovaRadii.rPill,
          border: !on && !strong ? Border.all(color: NovaColors.liteEdge) : null,
        ),
        child: Center(
          widthFactor: 1,
          heightFactor: 1,
          child: Text(label, style: novaSans(13, 18, 600, color: fg)),
        ),
      ),
    );
  }
}

/// Seven day chips, Monday first.
class DayPicker extends StatelessWidget {
  const DayPicker({super.key, required this.days, required this.onChanged, this.strong = false, this.trailing, this.gap = 8});
  final String days;
  final ValueChanged<String> onChanged;
  final bool strong;
  final Widget? trailing;
  final double gap;

  @override
  Widget build(BuildContext context) {
    final set = parseDays(days);
    return Wrap(
      spacing: gap,
      runSpacing: gap,
      children: [
        for (var i = 0; i < 7; i++)
          DayChip(
            label: kDayShort[i],
            on: set.contains(i),
            strong: strong,
            onTap: () {
              final next = {...set};
              if (!next.remove(i)) next.add(i);
              // Never leave no day: tapping the last one keeps it.
              if (next.isNotEmpty) onChanged(formatDays(next));
            },
          ),
        ?trailing,
      ],
    );
  }
}

Future<String?> pickTime(BuildContext context, String current) async {
  final parts = current.split(':');
  final initial = parts.length == 2 ? TimeOfDay(hour: int.tryParse(parts[0]) ?? 7, minute: int.tryParse(parts[1]) ?? 0) : const TimeOfDay(hour: 7, minute: 0);
  final t = await showTimePicker(
    context: context,
    initialTime: initial,
    builder: (ctx, child) => MediaQuery(data: MediaQuery.of(ctx).copyWith(alwaysUse24HourFormat: true), child: child!),
  );
  if (t == null) return null;
  return '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}';
}

/// The time as a mono pill ("22:00"); tap to change it.
class TimePill extends StatelessWidget {
  const TimePill({super.key, required this.time, required this.onChanged, this.semanticLabel = 'Time'});
  final String time;
  final ValueChanged<String> onChanged;
  final String semanticLabel;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: () async {
      final t = await pickTime(context, time);
      if (t != null) onChanged(t);
    },
    semanticLabel: '$semanticLabel, $time',
    excludeChildSemantics: true,
    builder: (context, s) => Container(
      constraints: const BoxConstraints(minHeight: 48),
      padding: const EdgeInsets.symmetric(horizontal: 16),

      decoration: BoxDecoration(color: s.hovered || s.pressed ? NovaColors.surface : NovaColors.outlinedFill, borderRadius: NovaRadii.rPill),
      child: Center(
        widthFactor: 1,
        heightFactor: 1,
        child: Text(time, style: NovaText.data.copyWith(fontSize: 15, height: 22 / 15)),
      ),
    ),
  );
}

/// A 48px time box like an input (the Edit schedule dialog). Empty shows
/// [placeholder]. [label] goes above it when set.
class TimeBox extends StatelessWidget {
  const TimeBox({super.key, required this.time, required this.onChanged, required this.semanticLabel, this.label, this.placeholder = '--:--'});
  final String time;
  final ValueChanged<String> onChanged;
  final String semanticLabel;
  final String? label;
  final String placeholder;

  @override
  Widget build(BuildContext context) {
    final box = Pressable(
      onTap: () async {
        final t = await pickTime(context, time.isEmpty ? '22:00' : time);
        if (t != null) onChanged(t);
      },
      semanticLabel: '$semanticLabel, ${time.isEmpty ? 'not set' : time}',
      excludeChildSemantics: true,
      radius: NovaRadii.rMd,
      builder: (context, s) => Container(
        height: 48,
        padding: const EdgeInsets.symmetric(horizontal: 16),
        alignment: Alignment.centerLeft,
        decoration: BoxDecoration(
          color: NovaColors.surface,
          borderRadius: NovaRadii.rMd,
          border: Border.all(color: NovaColors.switchOff),
        ),
        child: Row(
          children: [
            Expanded(
              child: Text(time.isEmpty ? placeholder : time, style: NovaText.bodyLg.copyWith(color: time.isEmpty ? NovaColors.placeholder : NovaColors.ink)),
            ),
            NovaIcon(NovaIcons.clock, size: 18, color: NovaColors.muted),
          ],
        ),
      ),
    );
    if (label == null) return box;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(label!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
        box,
      ],
    );
  }
}

/// A lite card with one switch row ("Ask me before it sends").
class SwitchCard extends StatelessWidget {
  const SwitchCard({super.key, required this.title, required this.description, required this.value, required this.onChanged});
  final String title, description;
  final bool value;
  final ValueChanged<bool> onChanged;

  @override
  Widget build(BuildContext context) => LiteCard(
    padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 8),
    child: ConstrainedBox(
      constraints: const BoxConstraints(minHeight: 48),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisSize: MainAxisSize.min,
              children: [
                Text(title, style: NovaText.rowTitle),
                const SizedBox(height: 2),
                Text(description, style: NovaText.caption.copyWith(color: NovaColors.muted)),
              ],
            ),
          ),
          const SizedBox(width: 16),
          NovaSwitch(value: value, onChanged: onChanged, semanticLabel: title),
        ],
      ),
    ),
  );
}

/// A contact name field with names from `contacts.names` to pick from.
/// Without contacts access it offers `perm.request contacts`; typing a name
/// still works.
class ContactField extends StatefulWidget {
  const ContactField({super.key, required this.label, required this.value, required this.onChanged, this.hint, this.placeholder = 'Pick a contact'});
  final String label;
  final String value;
  final ValueChanged<String> onChanged;
  final String? hint;
  final String placeholder;

  @override
  State<ContactField> createState() => _ContactFieldState();
}

class _ContactFieldState extends State<ContactField> {
  late final _c = TextEditingController(text: widget.value);
  List<String> _names = const [];
  bool _needsPermission = false;
  bool _canRequestPermission = true;
  bool _started = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (!_started) {
      _started = true;
      _load();
    }
  }

  @override
  void didUpdateWidget(ContactField old) {
    super.didUpdateWidget(old);
    if (widget.value != _c.text) _c.text = widget.value;
  }

  Future<void> _load() async {
    try {
      final names = await context.host.contactsNames();
      if (!mounted) return;
      setState(() {
        _names = names;
        _needsPermission = false;
      });
    } on PlatformException catch (e) {
      if (mounted && e.code == 'needsPermission') {
        var canRequest = true;
        try {
          final status = await context.host.permStatus();
          canRequest = status.supported && status.has('contacts');
        } on NovaUnsupported {
          canRequest = false;
        } catch (_) {}
        if (mounted) {
          setState(() {
            _needsPermission = true;
            _canRequestPermission = canRequest;
          });
        }
      }
    } catch (_) {
      // Typing a name still works.
    }
  }

  Future<void> _allow() async {
    try {
      final r = await context.host.permRequest('contacts');
      if (r.granted) await _load();
    } catch (_) {}
  }

  void _pick(String name) {
    _c.text = name;
    widget.onChanged(name);
    setState(() {});
  }

  @override
  void dispose() {
    _c.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final q = _c.text.trim().toLowerCase();
    final exact = _names.any((n) => n.toLowerCase() == q);
    final matches = exact
        ? const <String>[]
        : [
            for (final n in _names)
              if (n.toLowerCase().contains(q)) n,
          ].take(5).toList();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      mainAxisSize: MainAxisSize.min,
      children: [
        NovaTextField(
          label: widget.label,
          controller: _c,
          placeholder: widget.placeholder,
          hint: widget.hint,
          onChanged: (v) {
            widget.onChanged(v);
            setState(() {});
          },
        ),
        if (matches.isNotEmpty) ...[
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [for (final n in matches) NovaChip(label: n, icon: NovaIcons.person, onPressed: () => _pick(n))],
          ),
        ],
        if (_needsPermission) ...[
          const SizedBox(height: 4),
          Row(
            children: [
              Expanded(
                child: Text(
                  _canRequestPermission ? 'Allow contacts to pick from your list.' : 'Allow contacts in Settings to pick from your list.',
                  style: NovaText.caption.copyWith(color: NovaColors.muted),
                ),
              ),
              if (_canRequestPermission) NovaButton.text(label: 'Allow contacts', onPressed: _allow),
            ],
          ),
        ],
      ],
    );
  }
}
