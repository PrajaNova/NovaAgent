// Canvas board ModelDetail: how one model runs (CPU or GPU, context,
// temperature, thinking, reply stats), and download, use, load or remove it.
import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show Material, MaterialType;

import '../../../host/models.dart';
import '../../../host/nova_host.dart';
import '../../../host/scope.dart';
import '../../../theme/tokens.dart';
import '../../../widgets/buttons.dart';
import '../../../widgets/controls.dart';
import '../../../widgets/overlays.dart';
import '../../../widgets/pressable.dart';
import 'model_format.dart';
import 'model_prompts.dart';
import 'model_settings_screen.dart' show ModelRoutes;
import 'model_widgets.dart';

class ModelDetailScreen extends StatefulWidget {
  /// [modelId] null: the model in use.
  const ModelDetailScreen({super.key, this.modelId});
  final String? modelId;

  @override
  State<ModelDetailScreen> createState() => _ModelDetailScreenState();
}

class _ModelDetailScreenState extends State<ModelDetailScreen> {
  NovaHost? _host;
  final List<StreamSubscription<Object?>> _subs = [];
  List<ModelRow>? _rows;
  Object? _error;
  ModelSlot _slot = const ModelSlot();
  List<String> _loadingIds = const [];
  NovaSettings? _settings;
  String? _id;
  ModelOptions? _options;
  Object? _optionsError;
  MemoryCheck? _memory;
  int _memorySeq = 0;
  bool _seen = false;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h == _host) return;
    _host = h;
    _id = widget.modelId ?? (ModalRoute.of(context)?.settings.arguments as String?);
    _watch();
  }

  void _watch() {
    for (final s in _subs) {
      s.cancel();
    }
    _subs.clear();
    final h = _host!;
    _subs
      ..add(h.modelRows.listen(_onRows, onError: (Object e) => setState(() => _error = e)))
      ..add(h.modelSlot.listen((s) => setState(() => _slot = s), onError: (Object _) {}))
      ..add(h.modelLoadingIds.listen((s) => setState(() => _loadingIds = s), onError: (Object _) {}))
      ..add(h.settings.listen((s) => setState(() => _settings = s), onError: (Object _) {}));
  }

  void _onRows(List<ModelRow> rows) {
    _id ??= rows.where((r) => r.active).map((r) => r.model.id).firstOrNull ?? rows.firstOrNull?.model.id;
    final row = _rowIn(rows);
    setState(() {
      _rows = rows;
      _error = null;
    });
    if (row != null) {
      _seen = true;
      if (_options == null && _optionsError == null) _loadOptions();
    } else if (_seen && mounted) {
      // Removed: go back to the list.
      Navigator.of(context).maybePop();
    }
  }

  ModelRow? _rowIn(List<ModelRow>? rows) {
    for (final r in rows ?? const <ModelRow>[]) {
      if (r.model.id == _id) return r;
    }
    return null;
  }

  ModelRow? get _row => _rowIn(_rows);

  Future<void> _loadOptions() async {
    try {
      final o = await _host!.modelsOptionsGet(_id!);
      if (!mounted) return;
      setState(() {
        _options = o;
        _optionsError = null;
      });
      _checkMemory(o.contextTokens);
    } catch (e) {
      if (mounted) setState(() => _optionsError = e);
    }
  }

  Future<void> _checkMemory(int contextTokens) async {
    final seq = ++_memorySeq;
    try {
      final m = await _host!.modelsMemoryCheck(_id!, contextTokens: contextTokens, sizeBytes: _row == null ? null : modelSize(_row!));
      if (mounted && seq == _memorySeq) setState(() => _memory = m);
    } catch (_) {
      if (mounted && seq == _memorySeq) setState(() => _memory = null);
    }
  }

  Future<void> _setOptions({int? contextTokens, bool? cpu, double? temperature, int? thinkingTokens}) async {
    final o = _options;
    if (o == null) return;
    final next = ModelOptions(
      contextTokens: contextTokens ?? o.contextTokens,
      cpu: cpu ?? o.cpu,
      temperature: temperature ?? o.temperature,
      thinkingTokens: thinkingTokens ?? o.thinkingTokens,
      min: o.min,
      max: o.max,
    );
    setState(() => _options = next);
    if (contextTokens != null) _checkMemory(contextTokens);
    try {
      await _host!.modelsOptionsSet(
        _id!,
        contextTokens: next.contextTokens,
        cpu: next.cpu,
        temperature: next.temperature,
        thinkingTokens: next.thinkingTokens,
      );
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _options = o);
      showNovaSnackbar(context, e.message ?? "Couldn't save that change.");
    }
  }

  Future<void> _call(Future<void> Function() f, String failure) async {
    try {
      await f();
    } on PlatformException catch (e) {
      if (mounted) showNovaSnackbar(context, e.message ?? failure);
    }
  }

  Future<void> _setReplyStats(bool on) async {
    try {
      await _host!.settingsSet(kReplyStatsKey, on);
    } catch (_) {
      if (mounted) showNovaSnackbar(context, "Couldn't save this setting yet.");
    }
  }

  // ------------------------------------------------------------ choices

  Future<void> _pickContext() async {
    final o = _options!;
    final values = <int>{
      for (final v in const [2048, 4096, 8192, 16384, 32768, 65536, 131072])
        if (v >= o.min && v <= o.max) v,
      o.contextTokens,
    }.toList()..sort();
    final v = await showChoiceSheet<int>(
      context,
      title: 'Context size',
      current: o.contextTokens,
      choices: [for (final v in values) (v, '${formatTokens(v)} tokens', v == 4096 ? 'Good for most chats' : null)],
    );
    if (v != null && v != o.contextTokens) _setOptions(contextTokens: v);
  }

  Future<void> _pickTemperature() async {
    final o = _options!;
    final values = <double>{0.2, 0.5, 0.7, 1.0, o.temperature}.toList()..sort();
    final v = await showChoiceSheet<double>(
      context,
      title: 'Temperature',
      current: o.temperature,
      choices: [
        for (final v in values)
          (
            v,
            v.toStringAsFixed(1),
            switch (v) {
              <= 0.3 => 'Steady, the same answer each time',
              >= 0.95 => 'More varied, sometimes wrong',
              _ => null,
            },
          ),
      ],
    );
    if (v != null && v != o.temperature) _setOptions(temperature: v);
  }

  Future<void> _pickThinking() async {
    final o = _options!;
    final values = <int>{0, 512, 1024, 2048, o.thinkingTokens}.toList()..sort();
    final v = await showChoiceSheet<int>(
      context,
      title: 'Thinking',
      current: o.thinkingTokens,
      choices: [for (final v in values) (v, _thinkingLabel(v), v == 0 ? 'Answers straight away' : null)],
    );
    if (v != null && v != o.thinkingTokens) _setOptions(thinkingTokens: v);
  }

  String _thinkingLabel(int v) => v == 0 ? 'Off' : '${formatTokens(v)} tokens';

  // ------------------------------------------------------------ remove and edit

  Future<void> _askDelete(ModelRow r) async {
    final size = formatBytes(modelSize(r));
    final ok = await showModelDialog(
      context,
      title: 'Remove ${r.model.name}?',
      message: 'It is deleted from this phone and frees $size. Chats use another downloaded model until you download it again.',
      confirmLabel: 'Remove',
      danger: true,
    );
    if (ok == true) await _call(() => _host!.modelsDelete(r.model.id), "Couldn't remove it.");
  }

  Future<void> _edit(ModelRow r) async {
    final res = await showNovaSheet<(String, TokenEdit)>(
      context,
      title: 'Edit model',
      builder: (ctx) => _EditModelSheet(row: r),
    );
    if (res == null || !mounted) return;
    final (name, token) = res;
    await _call(() => _host!.modelsEdit(r.model.id, name: name, token: token), "Couldn't save the changes.");
  }

  // ------------------------------------------------------------ build

  @override
  void dispose() {
    for (final s in _subs) {
      s.cancel();
    }
    super.dispose();
  }

  String _subtitle(ModelRow r) {
    final size = formatBytes(modelSize(r));
    final parts = <String>[
      if (r.active) 'In use',
      if (isDefaultModel(r.model)) 'default',
      if (r.row.state == 'Ready') '$size on this device' else '$size · not downloaded',
    ];
    final s = parts.join(' · ');
    return s.isEmpty ? s : s[0].toUpperCase() + s.substring(1);
  }

  @override
  Widget build(BuildContext context) {
    final r = _row;
    if (r == null) {
      return ModelsPage(
        title: 'Model',
        subtitle: _error != null
            ? "Couldn't load this model. $_error"
            : _rows == null
            ? 'Loading…'
            : 'This model is not on the list any more.',
        backTo: ModelRoutes.list,
        children: [
          if (_error != null)
            Align(
              alignment: Alignment.centerLeft,
              child: NovaButton.tonal(label: 'Try again', onPressed: _watch),
            ),
        ],
      );
    }
    return ModelPromptHost(
      child: ModelsPage(
        title: r.model.name,
        subtitle: _subtitle(r),
        backTo: ModelRoutes.list,
        children: [
          ..._status(r),
          ModelSection(title: 'How it runs', children: _howItRuns()),
          ModelSection(title: 'On this phone', children: _onThisPhone(r)),
        ],
      ),
    );
  }

  List<Widget> _status(ModelRow r) {
    final loading = _loadingIds.contains(r.model.id) || (r.active && _slot.state == 'Loading');
    if (loading) {
      return const [_LoadingLine(text: 'Loading it into memory…')];
    }
    if (r.active && _slot.state == 'Failed') {
      return [
        ModelNote(
          warning: false,
          text: "Couldn't load it. ${_slot.error ?? ''}".trim(),
          action: NovaButton.text(label: 'Try again', onPressed: () => _call(() => _host!.modelsLoad(r.model.id), "Couldn't load it.")),
        ),
      ];
    }
    return const [];
  }

  List<Widget> _howItRuns() {
    final o = _options;
    if (o == null) {
      return [
        ModelRowTile(
          title: _optionsError == null ? 'Loading…' : "Couldn't read the settings",
          description: _optionsError == null ? null : '$_optionsError',
          trailing: _optionsError == null
              ? const NovaSpinner(size: 18)
              : RowPillButton(
                  label: 'Try again',
                  onPressed: () {
                    setState(() => _optionsError = null);
                    _loadOptions();
                  },
                ),
        ),
      ];
    }
    final m = _memory;
    final tooBig = m != null && (!m.fits || m.likelyTooBig);
    final stats = _settings == null ? true : boolean(_settings!.raw, kReplyStatsKey, true);
    return [
      ModelRowTile(
        title: 'Run on',
        description: o.cpu
            ? 'Best answers on most phones.'
            : 'Faster to read, but on some phones, such as the Galaxy S22, answers get worse.',
        trailing: Semantics(
          container: true,
          label: 'Run on',
          child: NovaSegmented<bool>(
            segments: const [(true, 'CPU'), (false, 'GPU')],
            value: o.cpu,
            onChanged: (cpu) {
              if (cpu != o.cpu) _setOptions(cpu: cpu);
            },
          ),
        ),
      ),
      ModelRowTile(
        title: 'Context size',
        description: 'How much of the chat it can hold. Bigger uses more memory.',
        descriptionWidget: tooBig
            ? Text(
                'Needs about ${formatBytes(m.needBytes)} of memory, so it may not fit on this phone.',
                style: NovaText.caption.copyWith(color: NovaColors.warning),
              )
            : null,
        trailing: RowValueButton(value: formatTokens(o.contextTokens), semanticLabel: 'Context size', onPressed: _pickContext),
      ),
      ModelRowTile(
        title: 'Temperature',
        description: 'Lower gives steadier answers, higher more varied ones.',
        trailing: RowValueButton(value: o.temperature.toStringAsFixed(1), semanticLabel: 'Temperature', onPressed: _pickTemperature),
      ),
      ModelRowTile(
        title: 'Thinking',
        description: 'Lets it think before it answers. Slower, sometimes better.',
        trailing: RowValueButton(value: _thinkingLabel(o.thinkingTokens), semanticLabel: 'Thinking', onPressed: _pickThinking),
      ),
      ModelRowTile(
        title: 'Reply stats',
        description: 'Tokens, speed and time under each reply',
        trailing: NovaSwitch(value: stats, semanticLabel: 'Reply stats', onChanged: _setReplyStats),
      ),
    ];
  }

  List<Widget> _onThisPhone(ModelRow r) {
    final id = r.model.id;
    final size = formatBytes(modelSize(r));
    final h = _host!;
    final rows = <Widget>[];
    switch (r.row.state) {
      case 'Ready':
        if (!r.active) {
          rows.add(
            ModelRowTile(
              title: 'Use this model',
              description: 'New messages use it. Only one model is loaded at a time.',
              trailing: RowPillButton(label: 'Use', onPressed: () => _call(() => h.modelsUse(id), "Couldn't switch to it.")),
            ),
          );
        } else if (_slot.state == 'Unloaded') {
          rows.add(
            ModelRowTile(
              title: 'Load now',
              description: 'So the first reply comes sooner.',
              trailing: RowPillButton(
                label: 'Load',
                loading: _loadingIds.contains(id),
                onPressed: () => _call(() => h.modelsLoad(id), "Couldn't load it."),
              ),
            ),
          );
        }
        if (r.model.builtIn) {
          rows.add(
            ModelRowTile(
              title: 'Remove from this phone',
              description: 'Frees $size. You can download it again.',
              trailing: RowPillButton(label: 'Remove', danger: true, onPressed: () => _askDelete(r)),
            ),
          );
        }
      case 'Downloading':
        final total = r.totalBytes > 0 ? r.totalBytes : (modelSize(r) ?? 0);
        final value = total > 0 ? r.downloadedBytes / total : (r.row.percent ?? 0) / 100;
        rows.add(
          ModelRowTile(
            title: 'Downloading',
            description: '${formatBytes(r.downloadedBytes)} of $size',
            trailing: RowPillButton(label: 'Cancel', onPressed: () => _call(() => h.modelsCancel(id), "Couldn't stop the download.")),
            below: NovaProgress(value: value, semanticLabel: 'Download progress'),
          ),
        );
      default:
        rows.add(
          ModelRowTile(
            title: r.row.state == 'Error' ? 'Download failed' : 'Download to this phone',
            description: r.row.state == 'Error'
                ? (r.row.message ?? 'Check the connection and try again.')
                : '$size.${r.maybeTooBig ? ' It may need more memory than this phone has.' : ''}',
            trailing: RowPillButton(
              label: r.row.state == 'Error' ? 'Try again' : 'Download',
              onPressed: () => _call(() => h.modelsDownload(id), "Couldn't start the download."),
            ),
          ),
        );
    }
    if (!r.model.builtIn) {
      rows
        ..add(
          ModelRowTile(
            title: 'Name and token',
            description: r.hasToken ? 'A download token is saved on this device' : 'Added by link',
            trailing: RowPillButton(label: 'Edit', onPressed: () => _edit(r)),
          ),
        )
        ..add(
          ModelRowTile(
            title: 'Remove from this phone',
            description: 'Deletes it from this phone and from the model list.',
            trailing: RowPillButton(label: 'Remove', danger: true, onPressed: () => _call(() => h.modelsRemove(id), "Couldn't remove it.")),
          ),
        );
    }
    return rows;
  }
}

/// Name and download token of a model added by link. The token field
/// never shows the saved token. Pops with (name, token edit).
class _EditModelSheet extends StatefulWidget {
  const _EditModelSheet({required this.row});
  final ModelRow row;
  @override
  State<_EditModelSheet> createState() => _EditModelSheetState();
}

class _EditModelSheetState extends State<_EditModelSheet> {
  late final _name = TextEditingController(text: widget.row.model.name);
  final _token = TextEditingController();
  bool _clear = false;

  @override
  void dispose() {
    _name.dispose();
    _token.dispose();
    super.dispose();
  }

  void _save() {
    final name = _name.text.trim();
    final token = _token.text.trim();
    final TokenEdit edit = token.isNotEmpty
        ? TokenSet(token)
        : _clear
        ? const TokenClear()
        : const TokenKeep();
    Navigator.of(context).pop((name.isEmpty ? widget.row.model.name : name, edit));
  }

  @override
  Widget build(BuildContext context) {
    final has = widget.row.hasToken;
    return Material(
      type: MaterialType.transparency,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            NovaTextField(label: 'Name', controller: _name, hint: 'Shown in the model list.'),
            const SizedBox(height: 16),
            NovaTextField(
              label: 'Download token',
              controller: _token,
              obscure: true,
              placeholder: has && !_clear ? 'A token is saved' : 'hf_…',
              hint: has
                  ? (_clear ? 'The saved token will be deleted.' : 'Paste a new token to replace the saved one.')
                  : 'Only if the link needs you to sign in. Kept on this device only.',
            ),
            if (has) ...[
              const SizedBox(height: 4),
              Align(
                alignment: Alignment.centerLeft,
                child: NovaButton.text(
                  label: _clear ? 'Keep the saved token' : 'Delete the saved token',
                  onPressed: () => setState(() => _clear = !_clear),
                ),
              ),
            ],
            const SizedBox(height: 16),
            Row(
              children: [
                Expanded(
                  child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: () => Navigator.of(context).pop()),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: NovaButton.filled(label: 'Save', expand: true, onPressed: _save),
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class _LoadingLine extends StatelessWidget {
  const _LoadingLine({required this.text});
  final String text;

  @override
  Widget build(BuildContext context) => Semantics(
    liveRegion: true,
    child: Padding(
      padding: const EdgeInsets.fromLTRB(4, 4, 4, 0),
      child: Row(
        children: [
          const NovaSpinner(size: 16),
          const SizedBox(width: 10),
          Text(text, style: NovaText.caption.copyWith(color: NovaColors.muted)),
        ],
      ),
    ),
  );
}
