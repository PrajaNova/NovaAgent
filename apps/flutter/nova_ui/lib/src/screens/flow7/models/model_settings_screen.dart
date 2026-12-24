// Canvas board ModelSettings ("Models"): every model, grouped, with search
// over the list and over Hugging Face, and the Hugging Face token.
import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:material_ui/material_ui.dart' show Material, MaterialType, TextField, InputDecoration, InputBorder;

import '../../../app/shell.dart';
import '../../../host/models.dart';
import '../../../host/nova_host.dart';
import '../../../host/scope.dart';
import '../../../icons/nova_icons.dart';
import '../../../theme/tokens.dart';
import '../../../widgets/buttons.dart';
import '../../../widgets/controls.dart';
import '../../../widgets/overlays.dart';
import '../../../widgets/pressable.dart';
import '../../../widgets/surfaces.dart';
import 'model_format.dart';
import 'model_prompts.dart';
import 'model_widgets.dart';

/// Route names of the model screens.
abstract final class ModelRoutes {
  static const list = 'ModelSettings';
  static const detail = 'ModelDetail';
  static const addLink = 'AddModelLink';
  static const hosted = 'HostedModel';
  static const settings = 'Settings';
}

class ModelSettingsScreen extends StatefulWidget {
  const ModelSettingsScreen({super.key, this.initialQuery = ''});

  /// Starts with this search (previews).
  final String initialQuery;

  @override
  State<ModelSettingsScreen> createState() => _ModelSettingsScreenState();
}

class _ModelSettingsScreenState extends State<ModelSettingsScreen> {
  late final _query = TextEditingController(text: widget.initialQuery);
  NovaHost? _host;
  final List<StreamSubscription<Object?>> _subs = [];

  List<ModelRow>? _rows;
  Object? _rowsError;
  ModelSlot _slot = const ModelSlot();
  List<String> _loadingIds = const [];
  String? _notice;
  HfState _hf = const HfState();
  bool _hfTokenSet = false;
  HostedConnection? _hosted;
  final Map<String, bool> _cpu = {};
  final Set<String> _prefetched = {};
  Timer? _debounce;
  String _searched = '';

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h == _host) return;
    _host = h;
    _watch();
    _loadHosted();
    if (widget.initialQuery.trim().isNotEmpty) _search(widget.initialQuery);
  }

  void _watch() {
    for (final s in _subs) {
      s.cancel();
    }
    _subs.clear();
    final h = _host!;
    _subs
      ..add(
        h.modelRows.listen((r) {
          setState(() {
            _rows = r;
            _rowsError = null;
          });
          _loadOptions(r);
        }, onError: (Object e) => setState(() => _rowsError = e)),
      )
      ..add(h.modelSlot.listen((s) => setState(() => _slot = s), onError: (Object _) {}))
      ..add(h.modelLoadingIds.listen((s) => setState(() => _loadingIds = s), onError: (Object _) {}))
      ..add(h.modelNotice.listen((s) => setState(() => _notice = s), onError: (Object _) {}))
      ..add(
        h.hfState.listen((s) {
          setState(() => _hf = s);
          _prefetch(s);
        }, onError: (Object e) => setState(() => _hf = HfState(error: '$e'))),
      )
      ..add(h.hfTokenIsSet.listen((s) => setState(() => _hfTokenSet = s), onError: (Object _) {}));
  }

  Future<void> _loadHosted() async {
    try {
      final c = await _host!.hostedGet();
      if (mounted) setState(() => _hosted = c);
    } catch (_) {
      if (mounted) setState(() => _hosted = const HostedConnection());
    }
  }

  Future<void> _loadOptions(List<ModelRow> rows) async {
    for (final r in rows) {
      if (r.row.state != 'Ready' || _cpu.containsKey(r.model.id)) continue;
      _cpu[r.model.id] = true;
      try {
        final o = await _host!.modelsOptionsGet(r.model.id);
        if (mounted) setState(() => _cpu[r.model.id] = o.cpu);
      } catch (_) {
        _cpu.remove(r.model.id);
      }
    }
  }

  void _prefetch(HfState s) {
    final ids = [
      for (final e in s.entries.take(12))
        if (e.raw['sizeBytes'] == null && !_prefetched.contains(e.id)) e.id,
    ];
    if (ids.isEmpty) return;
    _prefetched.addAll(ids);
    _host!.hfPrefetchFileInfo(ids).catchError((Object _) {});
  }

  void _onQuery(String q) {
    setState(() {});
    _debounce?.cancel();
    _debounce = Timer(const Duration(milliseconds: 400), () => _search(q));
  }

  void _search(String q) {
    final text = q.trim();
    if (text.length < 2 || text == _searched) return;
    _searched = text;
    _host!.hfSearch(text: text, sort: 'Trending').catchError((Object e) {
      if (mounted) setState(() => _hf = HfState(error: '$e'));
    });
  }

  @override
  void dispose() {
    _debounce?.cancel();
    for (final s in _subs) {
      s.cancel();
    }
    _query.dispose();
    super.dispose();
  }

  Future<void> _openDetail(String id) async {
    await context.novaPush<void>(ModelRoutes.detail, arguments: id);
    if (!mounted) return;
    _cpu.remove(id);
    if (_rows != null) _loadOptions(_rows!);
  }

  Future<void> _openHosted() async {
    await context.novaPush<void>(ModelRoutes.hosted);
    if (mounted) _loadHosted();
  }

  // ------------------------------------------------------------ Hugging Face

  Future<void> _pickHfFile(HfEntry e) async {
    final files = [for (final f in asList(e.raw['files'])) '$f'];
    final current = strOrNull(e.raw, 'fileName');
    final sizes = asMap(e.raw['fileSizes']);
    final recommended = strOrNull(e.raw, 'recommendedFileName') ?? strOrNull(e.raw, 'defaultFileName');
    final String? file;
    if (files.length <= 1) {
      file = current ?? (files.isEmpty ? null : files.first);
    } else {
      file = await showChoiceSheet<String>(
        context,
        title: 'Pick a file',
        current: current ?? '',
        choices: [
          for (final f in files)
            (
              f,
              f,
              [
                if (f == recommended) 'Recommended',
                intOrNull(sizes, f) == null ? 'Size not known yet' : formatBytes(intOrNull(sizes, f)),
              ].join(' · '),
            ),
        ],
      );
    }
    if (file == null || !mounted) return;
    final host = _host!;
    try {
      if (file != current) await host.hfChooseFile(e.id, file);
      final url = file == current && strOrNull(e.raw, 'downloadUrl') != null
          ? str(e.raw, 'downloadUrl')
          : 'https://huggingface.co/${e.id}/resolve/main/$file';
      final res = await host.modelsAdd(
        url: url,
        name: strOrNull(e.raw, 'name') ?? e.id.split('/').last,
        sizeBytes: intOrNull(sizes, file) ?? (file == current ? intOrNull(e.raw, 'sizeBytes') : null),
        sha256: file == current ? strOrNull(e.raw, 'sha256') : null,
        maxContextTokens: intOrNull(e.raw, 'contextWindow'),
      );
      if (!mounted) return;
      if (res.invalid != null) {
        showNovaSnackbar(context, res.invalid!);
      } else if (res.added != null) {
        _openDetail(res.added!.id);
      }
    } on PlatformException catch (err) {
      if (mounted) showNovaSnackbar(context, err.message ?? "Couldn't add this model.");
    }
  }

  Future<void> _editToken() async {
    final result = await showNovaSheet<String?>(context, title: 'Hugging Face token', builder: (ctx) => const _TokenSheet());
    if (result == null || result.isEmpty || !mounted) return;
    await _host!.hfTokenSet(result);
  }

  Future<void> _removeToken() async {
    final ok = await showModelDialog(
      context,
      title: 'Remove the token?',
      message: 'Models that need you to sign in to Hugging Face will not download until you add one again.',
      confirmLabel: 'Remove',
      danger: true,
    );
    if (ok == true) await _host!.hfTokenSet(null);
  }

  // ------------------------------------------------------------ build

  bool _hit(String name, String meta) {
    final q = _query.text.trim().toLowerCase();
    return q.isEmpty || '$name $meta'.toLowerCase().contains(q);
  }

  ModelRowTile _modelTile(ModelRow r) {
    final meta = modelMeta(r, cpu: _cpu[r.model.id], loading: _loadingIds.contains(r.model.id), slot: _slot);
    return ModelRowTile(
      key: ValueKey('model-${r.model.id}'),
      title: r.model.name,
      description: meta,
      strong: true,
      chevron: true,
      tag: r.active ? const InUseTag() : null,
      semanticLabel: '${r.model.name}${r.active ? ', in use' : ''}. $meta',
      onTap: () => _openDetail(r.model.id),
    );
  }

  @override
  Widget build(BuildContext context) => ModelPromptHost(
    child: ModelsPage(
      title: 'Models',
      subtitle: 'Pick one to change how it runs, or to remove it.',
      backTo: ModelRoutes.settings,
      floating: _AddModelButton(onPressed: () => context.novaPush<void>(ModelRoutes.addLink)),
      children: _content(),
    ),
  );

  List<Widget> _content() {
    final searching = _query.text.trim().isNotEmpty;
    final out = <Widget>[
      Padding(
        padding: const EdgeInsets.only(top: 8),
        child: _SearchField(controller: _query, onChanged: _onQuery),
      ),
    ];
    final rows = _rows;
    if (rows == null) {
      if (_rowsError != null) {
        out.add(
          ModelNote(
            top: 12,
            text: "Couldn't load the models. $_rowsError",
            action: NovaButton.text(label: 'Try again', onPressed: _watch),
          ),
        );
      } else {
        out.add(
          const Padding(
            padding: EdgeInsets.only(top: 24),
            child: Center(child: NovaSpinner(size: 22)),
          ),
        );
      }
      return out;
    }
    final local = [
      for (final r in rows)
        if (r.row.state == 'Ready' && _hit(r.model.name, modelMeta(r, cpu: _cpu[r.model.id]))) r,
    ];
    final remote = [
      for (final r in rows)
        if (r.row.state != 'Ready' && _hit(r.model.name, modelMeta(r))) r,
    ];
    final hosted = _hosted;
    final hostedOn = hosted != null && hosted.url.isNotEmpty;
    final hostedMeta = hostedOn
        ? 'Connected · ${isClaudeUrl(hosted.url) ? 'Claude' : hosted.model}'
        : 'Not connected · Claude or an OpenAI-compatible server';
    final showHosted = hosted != null && _hit('Hosted model', hostedMeta);

    if (local.isNotEmpty) out.add(ModelSection(title: 'On this device', children: [for (final r in local) _modelTile(r)]));
    if (remote.isNotEmpty) out.add(ModelSection(title: 'Ready to download', children: [for (final r in remote) _modelTile(r)]));
    if (showHosted) {
      out.add(
        ModelSection(
          title: 'Hosted',
          children: [
            ModelRowTile(
              title: 'Hosted model',
              description: hostedMeta,
              strong: true,
              chevron: true,
              semanticLabel: 'Hosted model. $hostedMeta',
              onTap: _openHosted,
            ),
          ],
        ),
      );
    }
    if (local.isEmpty && remote.isEmpty && !showHosted) {
      out.add(
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 12, 4, 0),
          child: Text(
            searching ? 'No model matches “${_query.text.trim()}”.' : 'No models yet. Add one by link.',
            style: NovaText.body.copyWith(color: NovaColors.muted),
          ),
        ),
      );
    }
    if (_notice != null) out.add(ModelNote(text: _notice!, top: 4));
    if (searching) out.addAll(_hfSection());
    out.add(const ModelFootnote('Only one model is loaded at a time.', padding: EdgeInsets.fromLTRB(4, 4, 4, 72)));
    return out;
  }

  List<Widget> _hfSection() {
    final q = _query.text.trim();
    final List<Widget> rows;
    if (q.length < 2) {
      rows = [const ModelRowTile(title: 'Keep typing', description: 'Type two letters or more to search Hugging Face.')];
    } else if (_hf.loading) {
      rows = [const ModelRowTile(title: 'Searching Hugging Face…', trailing: NovaSpinner(size: 18))];
    } else if (_hf.error != null) {
      rows = [
        ModelRowTile(
          title: "Couldn't search Hugging Face",
          description: _hf.error,
          trailing: RowPillButton(
            label: 'Try again',
            onPressed: () {
              _searched = '';
              _host!.hfRefresh().catchError((Object _) {});
              _search(q);
            },
          ),
        ),
      ];
    } else if (_hf.entries.isEmpty) {
      rows = [ModelRowTile(title: 'Nothing found', description: 'No model on Hugging Face matches “$q”.')];
    } else {
      rows = [
        for (final e in _hf.entries)
          () {
            final size = intOrNull(e.raw, 'sizeBytes');
            final meta = [
              ?e.author,
              '${formatCount(e.downloads)} downloads',
              if (size != null) formatBytes(size),
              if (boolean(e.raw, 'needsSignIn')) 'needs a token',
            ].join(' · ');
            final name = strOrNull(e.raw, 'name') ?? e.id;
            return ModelRowTile(
              key: ValueKey('hf-${e.id}'),
              title: name,
              description: meta,
              strong: true,
              chevron: true,
              semanticLabel: '$name. $meta. Add it',
              onTap: () => _pickHfFile(e),
            );
          }(),
        if (_hf.nextCursor != null || _hf.loadingMore)
          ModelRowTile(
            title: 'More results',
            trailing: RowPillButton(
              label: 'Show more',
              loading: _hf.loadingMore,
              onPressed: () => _host!.hfLoadMore().catchError((Object _) {}),
            ),
          ),
      ];
    }
    return [
      ModelSection(title: 'On Hugging Face', children: rows),
      ModelSection(
        top: 0,
        children: [
          ModelRowTile(
            title: 'Hugging Face token',
            description: _hfTokenSet ? 'Saved on this device' : 'Only for models that need you to sign in',
            trailing: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (_hfTokenSet) ...[RowPillButton(label: 'Remove', danger: true, onPressed: _removeToken), const SizedBox(width: 8)],
                RowPillButton(label: _hfTokenSet ? 'Change' : 'Add token', onPressed: _editToken),
              ],
            ),
          ),
        ],
      ),
      const ModelFootnote('Models from Hugging Face are not checked by NovaAgent. Use sources you trust.'),
    ];
  }
}

/// Asks for the Hugging Face token; pops with it. The field starts empty.
class _TokenSheet extends StatefulWidget {
  const _TokenSheet();
  @override
  State<_TokenSheet> createState() => _TokenSheetState();
}

class _TokenSheetState extends State<_TokenSheet> {
  final _controller = TextEditingController();

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Material(
    type: MaterialType.transparency,
    child: Padding(
      padding: const EdgeInsets.symmetric(horizontal: 16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        mainAxisSize: MainAxisSize.min,
        children: [
          NovaTextField(
            label: 'Token',
            controller: _controller,
            obscure: true,
            autofocus: true,
            placeholder: 'hf_…',
            hint: 'Kept on this device only. Some models need it to download.',
          ),
          const SizedBox(height: 16),
          Row(
            children: [
              Expanded(
                child: NovaButton.outlined(label: 'Cancel', expand: true, onPressed: () => Navigator.of(context).pop()),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: NovaButton.filled(label: 'Save', expand: true, onPressed: () => Navigator.of(context).pop(_controller.text.trim())),
              ),
            ],
          ),
        ],
      ),
    ),
  );
}

/// The pill search field ("Search models").
class _SearchField extends StatelessWidget {
  const _SearchField({required this.controller, required this.onChanged});
  final TextEditingController controller;
  final ValueChanged<String> onChanged;

  @override
  Widget build(BuildContext context) => Container(
    constraints: const BoxConstraints(minHeight: NovaSpace.target),
    padding: const EdgeInsets.symmetric(horizontal: 16),
    decoration: BoxDecoration(
      color: NovaColors.lite,
      borderRadius: NovaRadii.rPill,
      border: Border.all(color: NovaColors.liteEdge),
    ),
    child: Row(
      children: [
        NovaIcon(NovaIcons.search, size: 20, color: NovaColors.muted),
        const SizedBox(width: 10),
        Expanded(
          child: Semantics(
            label: 'Search models',
            textField: true,
            child: TextField(
              controller: controller,
              onChanged: onChanged,
              textInputAction: TextInputAction.search,
              style: NovaText.bodyLg,
              cursorColor: NovaColors.indigo,
              decoration: InputDecoration(
                isDense: true,
                border: InputBorder.none,
                contentPadding: const EdgeInsets.symmetric(vertical: 12),
                hintText: 'Search models',
                hintStyle: NovaText.bodyLg.copyWith(color: NovaColors.placeholder),
              ),
            ),
          ),
        ),
        if (controller.text.isNotEmpty)
          NovaIconButton(
            icon: NovaIcons.close,
            semanticLabel: 'Clear search',
            iconSize: 18,
            onPressed: () {
              controller.clear();
              onChanged('');
            },
          ),
      ],
    ),
  );
}

/// "Add a model": the 56px indigo pill at the bottom right.
class _AddModelButton extends StatelessWidget {
  const _AddModelButton({required this.onPressed});
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onPressed,
    semanticLabel: 'Add a model',
    excludeChildSemantics: true,
    builder: (context, s) => CustomPaint(
      painter: const OuterShadowPainter(NovaRadii.rPill, [
        BoxShadow(color: Color.fromRGBO(30, 58, 138, 0.3), offset: Offset(0, 12), blurRadius: 32),
      ]),
      child: AnimatedContainer(
        duration: NovaMotion.of(context),
        height: 56,
        padding: const EdgeInsets.symmetric(horizontal: 22),
        decoration: BoxDecoration(color: s.hovered || s.pressed ? NovaColors.indigoDeep : NovaColors.indigo, borderRadius: NovaRadii.rPill),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            NovaIcon(NovaIcons.plus, size: 20, color: NovaColors.surface, strokeWidth: 2),
            const SizedBox(width: 8),
            Text('Add a model', style: NovaText.rowTitle.weight(600).copyWith(color: NovaColors.surface)),
          ],
        ),
      ),
    ),
  );
}
