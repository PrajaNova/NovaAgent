import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import 'settings_parts.dart';

/// Voice settings (canvas board "VoiceSettings"): the voice pack (`voice.pack`,
/// `voice.model`) with download and delete, how replies are spoken, how it
/// listens (hands-free, "Hey Nova" through `voice.setWakeWord`), and the voice
/// bubble. Every switch and choice is `settings.set`.
class VoiceSettingsScreen extends StatefulWidget {
  const VoiceSettingsScreen({super.key});

  @override
  State<VoiceSettingsScreen> createState() => _VoiceSettingsScreenState();
}

const _speeds = [(0.9, 'Slower'), (1.0, 'Normal'), (1.15, 'Faster')];
const _pacings = [('TIGHT', 'Tight'), ('NATURAL', 'Natural'), ('RELAXED', 'Relaxed')];
const _sensitivities = [('QUICK', 'Quick'), ('NORMAL', 'Normal'), ('PATIENT', 'Patient')];

/// What the wake-word switch still needs, as said under the Listening card.
enum _WakeNeed { mic, screenControl, download }

class _VoiceSettingsScreenState extends State<VoiceSettingsScreen> {
  NovaHost? _host;
  final List<StreamSubscription<Object?>> _subs = [];
  NovaSettings? _settings;
  DownloadState? _pack;
  final Map<String, VoiceModelState> _models = {};
  int? _voices;
  bool _wakeBusy = false;
  _WakeNeed? _wakeNeed;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h == _host) return;
    _host = h;
    for (final s in _subs) {
      s.cancel();
    }
    _subs
      ..clear()
      ..add(h.settings.listen((s) => setState(() => _settings = s), onError: (Object _) {}))
      ..add(h.voicePack.listen((p) => setState(() => _pack = p), onError: (Object _) {}));
    for (final id in [VoiceModelIds.asr, VoiceModelIds.tts, VoiceModelIds.kws]) {
      _subs.add(h.voiceModel(id).listen((m) => setState(() => _models[id] = m), onError: (Object _) {}));
    }
    h.settingsGet().then((s) => mounted && _settings == null ? setState(() => _settings = s) : null, onError: (Object _) {});
    h.voiceVoices().then((n) => mounted ? setState(() => _voices = n) : null, onError: (Object _) {});
  }

  @override
  void dispose() {
    for (final s in _subs) {
      s.cancel();
    }
    super.dispose();
  }

  Object? _raw(String key) => _settings?.raw[key];

  Future<void> _set(String key, Object value) async {
    final before = _settings;
    if (before != null) setState(() => _settings = NovaSettings.fromMap({...before.toMap(), key: value}));
    try {
      await _host!.settingsSet(key, value);
    } catch (_) {
      if (!mounted) return;
      setState(() => _settings = before);
      showNovaSnackbar(context, "Couldn't save that. Try again.");
    }
  }

  Future<void> _call(Future<void> Function() f, String failed) async {
    try {
      await f();
    } catch (_) {
      if (mounted) showNovaSnackbar(context, failed);
    }
  }

  Future<void> _setWake(bool on) async {
    setState(() {
      _wakeBusy = true;
      _wakeNeed = null;
    });
    try {
      var r = await _host!.voiceSetWakeWord(on);
      if (r.needs == 'mic') {
        final p = await _host!.permRequest('microphone');
        if (p.granted) r = await _host!.voiceSetWakeWord(on);
      }
      if (!mounted) return;
      setState(() => _wakeNeed = switch (r.needs) {
            'mic' => _WakeNeed.mic,
            'screenControl' => _WakeNeed.screenControl,
            'download' => _WakeNeed.download,
            _ => null,
          });
      final s = _settings;
      if (r.ok && s != null) setState(() => _settings = NovaSettings.fromMap({...s.toMap(), 'wakeWord': on}));
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't change Hey Nova. Try again.");
    } finally {
      if (mounted) setState(() => _wakeBusy = false);
    }
  }

  Future<void> _deletePack() async {
    final ok = await showNovaSheet<bool>(
      context,
      alert: true,
      title: 'Delete the voice pack?',
      builder: (ctx) => Column(crossAxisAlignment: CrossAxisAlignment.stretch, mainAxisSize: MainAxisSize.min, children: [
        Text('NovaAgent stops listening and speaking until you download it again.',
            style: NovaText.body.copyWith(color: NovaColors.muted)),
        const SizedBox(height: 20),
        Wrap(alignment: WrapAlignment.end, spacing: 8, runSpacing: 8, children: [
          NovaButton.outlined(label: 'Keep it', onPressed: () => Navigator.of(ctx).pop(false)),
          NovaButton.danger(label: 'Delete', onPressed: () => Navigator.of(ctx).pop(true)),
        ]),
      ]),
    );
    if (ok == true) await _call(_host!.voicePackDelete, "Couldn't delete the voice pack. Try again.");
  }

  // ------------------------------------------------------------ voice pack

  Widget _modelStatus(String id, String name) {
    final m = _models[id];
    if (m == null) return const SettingsValue('…');
    final pct = (m.bytes != null && m.total != null && m.total! > 0) ? '${(m.bytes! * 100 / m.total!).floor()}%' : null;
    return switch (m.state) {
      'Ready' => id == VoiceModelIds.kws && !(_settings?.wakeWord ?? false)
          ? Row(mainAxisSize: MainAxisSize.min, children: [
              const SettingsValue('Ready'),
              CompactButton(
                label: 'Delete',
                kind: CompactKind.text,
                semanticLabel: 'Delete $name',
                onPressed: () => _call(() => _host!.voiceModelDelete(id), "Couldn't delete it. Try again."),
              ),
            ])
          : const SettingsValue('Ready'),
      'Downloading' => SettingsValue(pct ?? 'Downloading…', mono: pct != null),
      'Extracting' => const SettingsValue('Unpacking…'),
      'Failed' => CompactButton(
          label: 'Try again',
          kind: CompactKind.outlined,
          semanticLabel: 'Download $name again',
          onPressed: () => _call(() => _host!.voiceModelDownload(id), "Couldn't start the download. Try again."),
        ),
      'UpdateAvailable' => CompactButton(
          label: 'Update',
          kind: CompactKind.tonal,
          semanticLabel: 'Update $name',
          onPressed: () => _call(() => _host!.voiceModelDownload(id), "Couldn't start the download. Try again."),
        ),
      _ => CompactButton(
          label: 'Download',
          kind: CompactKind.tonal,
          semanticLabel: 'Download $name',
          onPressed: () => _call(() => _host!.voiceModelDownload(id), "Couldn't start the download. Try again."),
        ),
    };
  }

  String _modelLine(String id, String name) {
    final m = _models[id];
    if (m?.state == 'Failed' && m?.reason != null) return '$name · ${m!.reason}';
    return name;
  }

  Widget _packSection() {
    final pack = _pack;
    final showKws = (_settings?.wakeWord ?? false) || _wakeNeed == _WakeNeed.download || (_models[VoiceModelIds.kws]?.state ?? 'Missing') != 'Missing';
    final children = [
      SettingsItem(title: 'Listening', description: _modelLine(VoiceModelIds.asr, 'Moonshine'), trailing: _modelStatus(VoiceModelIds.asr, 'Moonshine')),
      SettingsItem(
          title: 'Speaking', description: _modelLine(VoiceModelIds.tts, 'Supertonic 3'), trailing: _modelStatus(VoiceModelIds.tts, 'Supertonic 3')),
      if (showKws)
        SettingsItem(
            title: 'Wake word',
            description: _modelLine(VoiceModelIds.kws, 'Hey Nova · Optional'),
            trailing: _modelStatus(VoiceModelIds.kws, 'the wake word model')),
    ];
    Widget? below;
    switch (pack?.state) {
      case 'Missing':
        below = Row(children: [
          Expanded(
            child: Text('Download the voice pack to talk to NovaAgent.', style: NovaText.caption.copyWith(color: NovaColors.muted)),
          ),
          const SizedBox(width: 12),
          NovaButton.filled(
            label: 'Download',
            icon: NovaIcons.download,
            semanticLabel: 'Download the voice pack',
            onPressed: () => _call(_host!.voicePackDownload, "Couldn't start the download. Try again."),
          ),
        ]);
      case 'UpdateAvailable':
        below = Row(children: [
          Expanded(child: Text('A newer voice pack is ready.', style: NovaText.caption.copyWith(color: NovaColors.muted))),
          const SizedBox(width: 12),
          NovaButton.tonal(
            label: 'Update',
            semanticLabel: 'Update the voice pack',
            onPressed: () => _call(_host!.voicePackDownload, "Couldn't start the download. Try again."),
          ),
        ]);
      case 'Downloading':
        below = NovaProgress(
          value: pack!.fraction,
          title: 'Downloading the voice pack',
          numbers: pack.bytes != null && pack.total != null ? '${_mb(pack.bytes!)} of ${_mb(pack.total!)}' : null,
          semanticLabel: 'Voice pack download',
        );
      case 'Failed':
        below = Row(children: [
          Expanded(
            child: Text(pack!.message ?? "The download didn't finish.", style: NovaText.caption.copyWith(color: NovaColors.danger)),
          ),
          const SizedBox(width: 12),
          NovaButton.outlined(
            label: 'Try again',
            semanticLabel: 'Download the voice pack again',
            onPressed: () => _call(_host!.voicePackDownload, "Couldn't start the download. Try again."),
          ),
        ]);
      case 'Ready':
        below = Align(
          alignment: Alignment.centerLeft,
          child: CompactButton(label: 'Delete voice pack', kind: CompactKind.text, onPressed: _deletePack),
        );
    }
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      SettingsSection(title: 'Voice pack', children: children),
      if (below != null) Padding(padding: const EdgeInsets.fromLTRB(4, 10, 4, 0), child: below),
    ]);
  }

  // ------------------------------------------------------------ build

  @override
  Widget build(BuildContext context) {
    final s = _settings;
    if (s == null) {
      return const SettingsPage(
        title: 'Voice',
        subtitle: 'Listening and speaking run on this device, in English.',
        children: [SettingsLoading()],
      );
    }
    final voices = _voices;
    final speed = _speeds.reduce((a, b) => (a.$1 - s.voiceSpeed).abs() <= (b.$1 - s.voiceSpeed).abs() ? a : b).$1;
    final bubble = _raw(Flow7SettingKeys.voiceBubble) as bool? ?? true;
    final keepLoaded = _raw(Flow7SettingKeys.keepModelLoaded) as bool? ?? true;
    final count = voices ?? 0;
    return SettingsPage(
      title: 'Voice',
      subtitle: 'Listening and speaking run on this device, in English.',
      children: [
        _packSection(),
        SettingsSection(title: 'Speaking', children: [
          SettingsItem(
            title: 'Speak replies',
            description: 'Short spoken replies; the rest stays on screen',
            trailing: NovaSwitch(value: s.voiceReply, semanticLabel: 'Speak replies', onChanged: (v) => _set(SettingKeys.voiceReply, v)),
          ),
          SettingsItem(
            title: 'Voice',
            description: count > 1 ? 'Voice ${s.voiceSpeakerId + 1} of $count' : null,
            trailing: Row(mainAxisSize: MainAxisSize.min, children: [
              if (count > 1) ...[
                NovaIconButton(
                  icon: NovaIcons.chevronLeft,
                  semanticLabel: 'Previous voice',
                  onPressed: s.voiceSpeakerId > 0 ? () => _set(SettingKeys.voiceSpeakerId, s.voiceSpeakerId - 1) : null,
                ),
                NovaIconButton(
                  icon: NovaIcons.chevronRight,
                  semanticLabel: 'Next voice',
                  onPressed: s.voiceSpeakerId < count - 1 ? () => _set(SettingKeys.voiceSpeakerId, s.voiceSpeakerId + 1) : null,
                ),
                const SizedBox(width: 4),
              ],
              CompactButton(
                label: 'Preview',
                kind: CompactKind.outlined,
                semanticLabel: 'Preview this voice',
                onPressed: () => _call(_host!.voicePreviewVoice, "Couldn't play the preview."),
              ),
            ]),
          ),
          _ChoiceRow<double>(
            title: 'Speed',
            segments: _speeds,
            value: speed,
            onChanged: (v) => _set(SettingKeys.voiceSpeed, v),
          ),
          _ChoiceRow<String>(
            title: 'Pacing',
            description: 'The pause between spoken sentences',
            segments: _pacings,
            value: s.voicePacing,
            onChanged: (v) => _set(SettingKeys.voicePacing, v),
          ),
        ]),
        _listening(s),
        SettingsSection(title: 'Voice bubble', children: [
          SettingsItem(
            title: 'Show over other apps',
            description: 'Whenever NovaAgent is not in front',
            trailing: NovaSwitch(value: bubble, semanticLabel: 'Show the voice bubble over other apps', onChanged: (v) => _set(Flow7SettingKeys.voiceBubble, v)),
          ),
          SettingsItem(
            title: 'Keep the model loaded',
            description: 'Faster answers from the bubble; uses more memory',
            trailing: NovaSwitch(value: keepLoaded, semanticLabel: 'Keep the model loaded', onChanged: (v) => _set(Flow7SettingKeys.keepModelLoaded, v)),
          ),
        ]),
      ],
    );
  }

  Widget _listening(NovaSettings s) {
    final need = _wakeNeed;
    final String? needText = switch (need) {
      _WakeNeed.mic => 'Allow the microphone so NovaAgent can listen for “Hey Nova”.',
      _WakeNeed.screenControl => '“Hey Nova” needs screen control, so NovaAgent can listen over other apps.',
      _WakeNeed.download => 'Getting the wake word model ready. Turn Hey Nova on again when it says Ready.',
      null => null,
    };
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      SettingsSection(title: 'Listening', children: [
        SettingsItem(
          title: 'Hands-free',
          description: 'In Talk, listen again after each reply',
          trailing: NovaSwitch(value: s.voiceHandsFree, semanticLabel: 'Hands-free', onChanged: (v) => _set(SettingKeys.voiceHandsFree, v)),
        ),
        SettingsItem(
          title: 'Hey Nova',
          description: 'Say “Hey Nova” to start talking, even from other apps',
          trailing: NovaSwitch(value: s.wakeWord, semanticLabel: 'Hey Nova wake word', onChanged: _wakeBusy ? null : _setWake),
        ),
        if (s.wakeWord)
          SettingsItem(
            title: 'Also with the screen off',
            description: 'Listens for “Hey Nova” while the screen is off; uses more battery',
            trailing: NovaSwitch(
              value: s.wakeScreenOff,
              semanticLabel: 'Listen for Hey Nova with the screen off',
              onChanged: (v) => _set(SettingKeys.wakeScreenOff, v),
            ),
          ),
        _ChoiceRow<String>(
          title: 'Listen sensitivity',
          description: 'How long a pause ends what you say',
          segments: _sensitivities,
          value: s.voiceListenSensitivity,
          onChanged: (v) => _set(SettingKeys.voiceListenSensitivity, v),
        ),
        SettingsItem(
          title: 'Noise reduction',
          description: 'Cleans up the microphone while listening',
          trailing: NovaSwitch(
            value: s.voiceNoiseReduction,
            semanticLabel: 'Noise reduction',
            onChanged: (v) => _set(SettingKeys.voiceNoiseReduction, v),
          ),
        ),
      ]),
      if (needText != null)
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 10, 4, 0),
          child: Row(children: [
            Expanded(child: Text(needText, style: NovaText.caption.copyWith(color: NovaColors.warning))),
            if (need == _WakeNeed.screenControl) ...[
              const SizedBox(width: 12),
              CompactButton(
                label: 'Phone controls',
                kind: CompactKind.outlined,
                onPressed: () => context.novaPush<void>(Flow7Routes.phoneControls),
              ),
            ],
          ]),
        ),
    ]);
  }
}

String _mb(int bytes) {
  final mb = bytes / (1024 * 1024);
  return mb >= 1024 ? '${(mb / 1024).toStringAsFixed(1)} GB' : '${mb.round()} MB';
}

/// A row whose choice sits under the title (three segments don't fit beside
/// it on a phone).
class _ChoiceRow<T> extends StatelessWidget {
  const _ChoiceRow({required this.title, this.description, required this.segments, required this.value, required this.onChanged});

  final String title;
  final String? description;
  final List<(T, String)> segments;
  final T value;
  final ValueChanged<T> onChanged;

  @override
  Widget build(BuildContext context) => Semantics(
        container: true,
        child: Padding(
          padding: const EdgeInsets.fromLTRB(18, 12, 18, 8),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Text(title, style: NovaText.rowTitle),
            if (description != null) ...[
              const SizedBox(height: 2),
              Text(description!, style: NovaText.caption.copyWith(color: NovaColors.muted)),
            ],
            const SizedBox(height: 4),
            // Scrolls sideways rather than overflow at large text sizes.
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: CompactSegmented<T>(segments: segments, value: value, onChanged: onChanged),
            ),
          ]),
        ),
      );
}
