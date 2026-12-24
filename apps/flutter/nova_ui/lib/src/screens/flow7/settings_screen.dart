import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import 'settings_icons.dart';
import 'settings_parts.dart';

/// Settings (canvas board "Settings"). Phone: one list of links. Desktop: a
/// 200px section list and a detail pane, 40px apart.
class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key, this.initialSection = SettingsSectionId.assistant});

  final SettingsSectionId initialSection;

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

enum SettingsSectionId {
  assistant('Assistant'),
  voice('Voice'),
  permissions('Permissions'),
  automation('Automation'),
  about('About');

  const SettingsSectionId(this.label);
  final String label;
}

const _cpuNote = 'Best answers on most phones.';
const _gpuNote = 'Faster to read, but on some phones, such as the Galaxy S22, answers get worse.';

class _SettingsScreenState extends State<SettingsScreen> {
  late SettingsSectionId _section = widget.initialSection;
  NovaHost? _host;
  StreamSubscription<NovaSettings>? _settingsSub;
  StreamSubscription<List<ModelRow>>? _rowsSub;
  StreamSubscription<PermStatus>? _permSub;

  NovaSettings? _settings;
  ModelRow? _active;
  String? _optionsFor;
  ModelOptions? _options;
  HostedConnection? _hosted;
  List<AllowListEntry>? _allow;
  List<Skill>? _skills;
  PermStatus? _perm;
  String? _version;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h == _host) return;
    _host = h;
    _settingsSub?.cancel();
    _rowsSub?.cancel();
    _permSub?.cancel();
    _settingsSub = h.settings.listen((s) => setState(() => _settings = s), onError: (Object _) {});
    _rowsSub = h.modelRows.listen(_onRows, onError: (Object _) {});
    _permSub = h.permStatusUpdates.listen((p) => setState(() => _perm = p), onError: (Object _) {});
    h.settingsGet().then((s) => mounted && _settings == null ? setState(() => _settings = s) : null, onError: (Object _) {});
    _loadHosted();
    _loadAllow();
    h.skillsList().then((s) => mounted ? setState(() => _skills = s) : null, onError: (Object _) {});
    h.appBootstrap().then((b) => mounted ? setState(() => _version = b.appVersion) : null, onError: (Object _) {});
  }

  @override
  void dispose() {
    _settingsSub?.cancel();
    _rowsSub?.cancel();
    _permSub?.cancel();
    super.dispose();
  }

  void _onRows(List<ModelRow> rows) {
    ModelRow? active;
    for (final r in rows) {
      if (r.active) active = r;
    }
    setState(() => _active = active);
    final id = active?.model.id;
    if (id != null && id != _optionsFor) {
      _optionsFor = id;
      _host!.modelsOptionsGet(id).then((o) {
        if (mounted && _optionsFor == id) setState(() => _options = o);
      }, onError: (Object _) {});
    }
  }

  void _loadHosted() => _host!.hostedGet().then((v) => mounted ? setState(() => _hosted = v) : null, onError: (Object _) {});
  void _loadAllow() => _host!.allowListList().then((v) => mounted ? setState(() => _allow = v) : null, onError: (Object _) {});

  Future<void> _open(String route) async {
    await context.novaPush<void>(route);
    if (!mounted) return;
    _loadHosted();
    _loadAllow();
  }

  bool get _bubbleOn => _settings?.raw[Flow7SettingKeys.voiceBubble] as bool? ?? true;

  Future<void> _setBubble(bool on) async {
    final before = _settings;
    if (before != null) setState(() => _settings = NovaSettings.fromMap({...before.toMap(), Flow7SettingKeys.voiceBubble: on}));
    try {
      await _host!.settingsSet(Flow7SettingKeys.voiceBubble, on);
    } catch (_) {
      if (!mounted) return;
      setState(() => _settings = before);
      showNovaSnackbar(context, "Couldn't change the voice bubble. Try again.");
    }
  }

  Future<void> _setCpu(bool cpu) async {
    final id = _active?.model.id;
    final o = _options;
    if (id == null || o == null || o.cpu == cpu) return;
    setState(() => _options = ModelOptions(
        contextTokens: o.contextTokens, cpu: cpu, temperature: o.temperature, thinkingTokens: o.thinkingTokens, min: o.min, max: o.max));
    try {
      await _host!.modelsOptionsSet(id, contextTokens: o.contextTokens, cpu: cpu, temperature: o.temperature, thinkingTokens: o.thinkingTokens);
    } catch (_) {
      if (!mounted) return;
      setState(() => _options = o);
      showNovaSnackbar(context, "Couldn't switch. Try again.");
    }
  }

  String get _modelName => _active?.model.name ?? 'Choose a model';
  String get _modelValue {
    final name = _active?.model.name;
    if (name == null) return 'None yet';
    final o = _options;
    return o == null ? name : '$name · ${o.cpu ? 'CPU' : 'GPU'}';
  }

  @override
  Widget build(BuildContext context) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        const NovaTopBar(),
        Expanded(child: isPhoneWidth(context) ? _phone(context) : _desktop(context)),
      ]);

  // ------------------------------------------------------------ phone

  Widget _phone(BuildContext context) {
    Widget h2(String t, double top) => Padding(
          padding: EdgeInsets.fromLTRB(16, top, 16, 4),
          child: Semantics(header: true, child: Text(t, style: NovaText.caption.weight(500).copyWith(color: NovaColors.muted))),
        );
    return SingleChildScrollView(
      padding: EdgeInsets.fromLTRB(8, 4, 8, 24 + MediaQuery.viewPaddingOf(context).bottom),
      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 16),
          child: Semantics(header: true, child: Text('Settings', style: NovaText.headline)),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 6, 16, 0),
          child: Text('The model, listening and voice all run on this device.',
              style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
        ),
        h2('Assistant', 28),
        _LinkRow(icon: SettingsIcons.model, label: 'Model', value: _modelValue, onTap: () => _open(Flow7Routes.modelSettings)),
        _LinkRow(icon: SettingsIcons.voice, label: 'Voice', value: 'English', onTap: () => _open(Flow7Routes.voiceSettings)),
        _LinkRow(icon: SettingsIcons.memory, label: 'Memory', onTap: () => _open(Flow7Routes.memory)),
        h2('Permissions', 20),
        _LinkRow(icon: SettingsIcons.allowed, label: 'Always allowed', onTap: () => _open(Flow7Routes.alwaysAllowed)),
        _LinkRow(icon: SettingsIcons.phone, label: 'Phone controls', onTap: () => _open(Flow7Routes.phoneControls)),
        _LinkRow(
          icon: SettingsIcons.bubble,
          label: 'Voice bubble',
          trailing: NovaSwitch(value: _bubbleOn, semanticLabel: 'Voice bubble', onChanged: _settings == null ? null : _setBubble),
        ),
        h2('Automation', 20),
        _LinkRow(icon: SettingsIcons.scheduled, label: 'Scheduled rules', onTap: () => _open(Flow7Routes.scheduled)),
        _LinkRow(icon: SettingsIcons.skills, label: 'Skills', onTap: () => _open(Flow7Routes.skills)),
      ]),
    );
  }

  // ------------------------------------------------------------ desktop

  Widget _desktop(BuildContext context) => SingleChildScrollView(
        child: Align(
          alignment: Alignment.topCenter,
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 920),
            child: Padding(
              padding: const EdgeInsets.fromLTRB(40, 8, 40, 40),
              child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                Semantics(
                  header: true,
                  child: Text('Settings', style: NovaText.headline.copyWith(fontSize: 34, height: 42 / 34, letterSpacing: -0.8)),
                ),
                const SizedBox(height: 6),
                Text('The model, listening and voice all run on this device.',
                    style: novaSans(15, 22, 400, color: NovaColors.muted)),
                const SizedBox(height: 32),
                Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  SizedBox(
                    width: 200,
                    child: Semantics(
                      container: true,
                      label: 'Settings sections',
                      child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                        for (final s in SettingsSectionId.values) ...[
                          if (s.index > 0) const SizedBox(height: 2),
                          _SectionButton(label: s.label, current: s == _section, onTap: () => setState(() => _section = s)),
                        ],
                      ]),
                    ),
                  ),
                  const SizedBox(width: 40),
                  Expanded(
                    child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                      for (final (i, w) in _pane(context).indexed) ...[if (i > 0) const SizedBox(height: 28), w],
                    ]),
                  ),
                ]),
              ]),
            ),
          ),
        ),
      );

  List<Widget> _pane(BuildContext context) => switch (_section) {
        SettingsSectionId.assistant => _assistant(),
        SettingsSectionId.voice => _voice(),
        SettingsSectionId.permissions => _permissions(),
        SettingsSectionId.automation => _automation(),
        SettingsSectionId.about => _about(context),
      };

  List<Widget> _assistant() {
    final cpu = _options?.cpu;
    final hosted = _hosted;
    final connected = hosted != null && (hosted.url.isNotEmpty || hosted.hasKey);
    return [
      SettingsSection(top: 0, title: 'Model', children: [
        SettingsItem(
          title: 'Model',
          description: 'Runs on this device',
          trailing: CompactButton(
            label: _modelName,
            semanticLabel: 'Model: $_modelName',
            onPressed: () => _open(Flow7Routes.modelSettings),
          ),
        ),
        SettingsItem(
          title: 'Run on',
          description: cpu == false ? _gpuNote : _cpuNote,
          trailing: CompactSegmented<bool>(
            segments: const [(true, 'CPU'), (false, 'GPU')],
            value: cpu ?? true,
            onChanged: _options == null ? null : _setCpu,
          ),
        ),
      ]),
      SettingsSection(
        top: 0,
        title: 'Hosted model',
        note: 'Off by default. When it is on, the chats you pick go to that server.',
        children: [
          SettingsItem(
            title: 'Hosted model',
            description: connected
                ? 'Connected${hosted.model.isEmpty ? '' : ' to ${hosted.model}'}. Typed chat only, same rules.'
                : 'Not connected. Claude with your own key, or an OpenAI-compatible server. Typed chat only, same rules.',
            trailing: connected
                ? CompactButton(label: 'Manage', semanticLabel: 'Manage hosted model', onPressed: () => _open(Flow7Routes.hostedModel))
                : CompactButton(
                    label: 'Connect',
                    kind: CompactKind.tonal,
                    semanticLabel: 'Connect a hosted model',
                    onPressed: () => _open(Flow7Routes.hostedModel),
                  ),
          ),
        ],
      ),
    ];
  }

  List<Widget> _voice() => [
        SettingsSection(top: 0, title: 'Voice', children: [
          const SettingsItem(title: 'Listening', description: 'English', trailing: SettingsValue('Moonshine')),
          const SettingsItem(
            title: 'Speaking',
            description: 'Short spoken replies; the rest stays on screen',
            trailing: SettingsValue('Supertonic 3'),
          ),
          SettingsItem(
            title: 'Voice settings',
            description: 'Voice pack, speaking and listening',
            trailing: CompactButton(label: 'Open', semanticLabel: 'Open voice settings', onPressed: () => _open(Flow7Routes.voiceSettings)),
          ),
        ]),
        SettingsSection(top: 0, title: 'Voice bubble', children: [
          SettingsItem(
            title: 'Show over other apps',
            description: 'Whenever NovaAgent is not in front. Drag it onto ✕ to hide it.',
            trailing: NovaSwitch(value: _bubbleOn, semanticLabel: 'Voice bubble', onChanged: _settings == null ? null : _setBubble),
          ),
        ]),
      ];

  List<Widget> _permissions() {
    final allow = _allow;
    final first = allow == null || allow.isEmpty ? null : allow.first;
    final screenOn = _perm?.screenControl ?? false;
    return [
      SettingsSection(
        top: 0,
        title: 'Always allowed',
        note: 'Actions you allow with ✓✓ show here.',
        children: [
          SettingsItem(
            title: first?.label ?? (allow == null ? 'Always allowed' : 'Nothing yet'),
            description: first != null
                ? 'Allowed with ✓✓ · still asks after reading outside text'
                : 'Tap Always allow on a confirm card to skip the question next time',
            trailing: CompactButton(
              label: 'Manage',
              semanticLabel: 'Manage always allowed',
              onPressed: () => _open(Flow7Routes.alwaysAllowed),
            ),
          ),
        ],
      ),
      SettingsSection(top: 0, title: 'Phone controls', children: [
        SettingsItem(
          title: 'System toggles',
          description: 'Some need Shizuku',
          trailing: CompactButton(label: 'Set up', semanticLabel: 'Set up phone controls', onPressed: () => _open(Flow7Routes.phoneControls)),
        ),
        SettingsItem(
          title: 'Screen control',
          description: 'Lets NovaAgent tap and type in other apps when you ask',
          trailing: screenOn
              ? const SettingsValue('On')
              : CompactButton(
                  label: 'Turn on',
                  semanticLabel: 'Turn on screen control',
                  onPressed: () => _open(Flow7Routes.screenControlOn),
                ),
        ),
      ]),
    ];
  }

  List<Widget> _automation() {
    final skills = _skills;
    final skillsNote = skills == null
        ? 'Routines NovaAgent knows'
        : skills.isEmpty
            ? 'No routines yet'
            : skills.length == 1
                ? '1 built-in routine: ${skills.first.name}'
                : '${skills.length} built-in routines, such as ${skills[0].name} and ${skills[1].name}';
    return [
      SettingsSection(top: 0, title: 'Automation', children: [
        SettingsItem(
          title: 'Scheduled rules',
          description: 'Things NovaAgent does at a time or when someone messages',
          trailing: CompactButton(label: 'Open', semanticLabel: 'Open scheduled rules', onPressed: () => _open(Flow7Routes.scheduled)),
        ),
        SettingsItem(
          title: 'Skills',
          description: skillsNote,
          trailing: CompactButton(label: 'View', semanticLabel: 'View skills', onPressed: () => _open(Flow7Routes.skills)),
        ),
      ]),
      SettingsSection(top: 0, title: 'Memory', children: [
        SettingsItem(
          title: 'Remembered facts',
          description: 'Kept on this device',
          trailing: CompactButton(label: 'Open', semanticLabel: 'Open memory', onPressed: () => _open(Flow7Routes.memory)),
        ),
      ]),
    ];
  }

  List<Widget> _about(BuildContext context) => [
        SettingsSection(top: 0, title: 'About', children: [
          SettingsItem(title: 'Version', trailing: SettingsValue(_version ?? '…')),
          SettingsItem(
            title: 'Open-source licences',
            trailing: CompactButton(label: 'View', semanticLabel: 'View open-source licences', onPressed: () => showLicences(context)),
          ),
        ]),
      ];
}

/// The licences sheet (app.licenses).
Future<void> showLicences(BuildContext context) {
  final host = context.host;
  return showNovaSheet<void>(
    context,
    title: 'Open-source licences',
    builder: (ctx) => NovaHostScope(host: host, child: const _LicencesList()),
  );
}

class _LicencesList extends StatefulWidget {
  const _LicencesList();
  @override
  State<_LicencesList> createState() => _LicencesListState();
}

class _LicencesListState extends State<_LicencesList> {
  Future<List<License>>? _future;
  String? _open;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _future ??= context.host.appLicenses();
  }

  @override
  Widget build(BuildContext context) => FutureBuilder<List<License>>(
        future: _future,
        builder: (context, snap) {
          if (snap.hasError) {
            return SettingsError(
              message: "Couldn't load the licences.",
              onRetry: () => setState(() => _future = context.host.appLicenses()),
            );
          }
          final list = snap.data;
          if (list == null) return const SettingsLoading();
          return ConstrainedBox(
            constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height * 0.6),
            child: SingleChildScrollView(
              child: SettingsCard(children: [
                for (final l in list)
                  Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                    SettingsItem(
                      title: l.name,
                      description: l.license,
                      semanticLabel: '${l.name}, ${l.license}',
                      onTap: () => setState(() => _open = _open == l.name ? null : l.name),
                      trailing: NovaIcon(_open == l.name ? NovaIcons.chevronDown : NovaIcons.chevronRight,
                          size: 18, color: NovaColors.muted),
                    ),
                    if (_open == l.name)
                      Padding(
                        padding: const EdgeInsets.fromLTRB(18, 0, 18, 14),
                        child: Text(l.text, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                      ),
                  ]),
              ]),
            ),
          );
        },
      );
}

/// A phone Settings row: 56px, 20px icon, 16px label, a muted value or a
/// control at the end.
class _LinkRow extends StatelessWidget {
  const _LinkRow({required this.icon, required this.label, this.value, this.onTap, this.trailing});

  final NovaIconData icon;
  final String label;
  final String? value;
  final VoidCallback? onTap;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    Widget body(PressState s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 56),
          padding: const EdgeInsets.symmetric(horizontal: 16),
          decoration: BoxDecoration(
            color: (s.hovered || s.pressed) ? NovaColors.navHover : const Color(0x00FFFFFF),
            borderRadius: NovaRadii.rMd,
          ),
          child: Row(children: [
            NovaIcon(icon, size: 20),
            const SizedBox(width: 16),
            Expanded(child: Text(label, style: NovaText.bodyLg)),
            if (value != null) Text(value!, style: NovaText.label.weight(400).copyWith(color: NovaColors.muted)),
            ?trailing,
          ]),
        );
    if (onTap == null) return body(const PressState(enabled: false));
    return Pressable(
      onTap: onTap,
      radius: NovaRadii.rMd,
      semanticLabel: value == null ? label : '$label, $value',
      excludeChildSemantics: true,
      builder: (context, s) => body(s),
    );
  }
}

/// A desktop section button (200px list).
class _SectionButton extends StatelessWidget {
  const _SectionButton({required this.label, required this.current, required this.onTap});
  final String label;
  final bool current;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) => Pressable(
        onTap: onTap,
        selected: current,
        semanticLabel: label,
        excludeChildSemantics: true,
        radius: NovaRadii.rPill,
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          constraints: const BoxConstraints(minHeight: 48),
          padding: const EdgeInsets.symmetric(horizontal: 14),
          alignment: Alignment.centerLeft,
          decoration: BoxDecoration(
            color: current
                ? const Color.fromRGBO(255, 255, 255, 0.75)
                : (s.hovered || s.pressed)
                    ? NovaColors.navHover
                    : const Color(0x00FFFFFF),
            borderRadius: NovaRadii.rPill,
          ),
          child: Text(label, style: novaSans(15, 22, current ? 600 : 500)),
        ),
      );
}
