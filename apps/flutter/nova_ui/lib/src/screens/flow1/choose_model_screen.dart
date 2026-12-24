import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/scope.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'first_run.dart';

/// Why the picked model can't run (the "Not enough memory" state).
class _LowMemory {
  const _LowMemory({required this.model, required this.needBytes, this.freeBytes});
  final NovaModel model;
  final int needBytes;
  final int? freeBytes;
}

/// Choose a model (canvas boards "ChooseModel" and "LowMemory"): the
/// built-in models from `models.rows`, CPU or GPU, and Download. Before the
/// download, `models.memoryCheck` asks whether the model fits; when it
/// doesn't, the screen shows the "Not enough memory" state.
class ChooseModelScreen extends StatefulWidget {
  const ChooseModelScreen({super.key, this.checkOnOpen});

  /// Runs the memory check for this model id as soon as the rows arrive
  /// (the LowMemory board).
  final String? checkOnOpen;

  @override
  State<ChooseModelScreen> createState() => _ChooseModelScreenState();
}

class _ChooseModelScreenState extends State<ChooseModelScreen> {
  String? _picked;
  bool _gpu = false;
  bool _busy = false;
  bool _checkedOnOpen = false;
  _LowMemory? _low;

  List<ModelRow> _builtIns(List<ModelRow> rows) => [for (final r in rows) if (r.model.builtIn) r];

  ModelRow? _pickedRow(List<ModelRow> rows) {
    if (rows.isEmpty) return null;
    final id = _picked ?? rows.where((r) => r.active).firstOrNull?.model.id ?? rows.first.model.id;
    return rows.where((r) => r.model.id == id).firstOrNull ?? rows.first;
  }

  int _size(ModelRow r) => r.model.sizeBytes ?? r.totalBytes;

  /// Memory check, then CPU/GPU, use and download; opens Downloading.
  Future<void> _download(ModelRow row, {bool skipCheck = false}) async {
    final host = context.host;
    setState(() => _busy = true);
    try {
      final id = row.model.id;
      final opts = await host.modelsOptionsGet(id);
      if (!skipCheck) {
        final raw = asMap(await host.invoke('models.memoryCheck', {'id': id, 'contextTokens': opts.contextTokens, 'sizeBytes': ?row.model.sizeBytes}));
        final check = MemoryCheck.fromMap(raw);
        if (!check.fits) {
          if (mounted) {
            setState(() => _low = _LowMemory(model: row.model, needBytes: check.needBytes, freeBytes: intOrNull(raw, 'freeBytes')));
          }
          return;
        }
      }
      if (opts.cpu == _gpu) {
        await host.modelsOptionsSet(id,
            contextTokens: opts.contextTokens, cpu: !_gpu, temperature: opts.temperature, thinkingTokens: opts.thinkingTokens);
      }
      await host.modelsUse(id);
      if (!mounted) return;
      if (row.row.state == 'Ready') {
        Navigator.of(context).pushNamed(FirstRunRoutes.voiceSetup);
      } else {
        await host.modelsDownload(id);
        if (mounted) Navigator.of(context).pushNamed(FirstRunRoutes.download, arguments: id);
      }
    } catch (e) {
      if (mounted) showNovaSnackbar(context, hostErrorText(e));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) => HostWatch<List<ModelRow>>(
        stream: (h) => h.modelRows,
        builder: (context, snap) {
          final rows = _builtIns(snap.data ?? const []);
          if (!_checkedOnOpen && widget.checkOnOpen != null && rows.isNotEmpty) {
            _checkedOnOpen = true;
            final r = rows.where((r) => r.model.id == widget.checkOnOpen).firstOrNull;
            if (r != null) {
              _picked = r.model.id;
              WidgetsBinding.instance.addPostFrameCallback((_) {
                if (mounted) _download(r);
              });
            }
          }
          final low = _low;
          if (low != null) return _lowMemory(context, low, rows);
          return _list(context, snap, rows);
        },
      );

  Widget _list(BuildContext context, AsyncSnapshot<List<ModelRow>> snap, List<ModelRow> rows) {
    final picked = _pickedRow(rows);
    Widget body;
    if (snap.hasError && rows.isEmpty) {
      body = Text("Couldn't load the models. ${hostErrorText(snap.error!)}", style: NovaText.caption.copyWith(color: NovaColors.danger));
    } else if (snap.connectionState == ConnectionState.waiting) {
      body = const Padding(padding: EdgeInsets.all(24), child: Center(child: NovaSpinner(size: 22)));
    } else if (rows.isEmpty) {
      body = Text('No models are available right now.', style: NovaText.caption.copyWith(color: NovaColors.muted));
    } else {
      body = Semantics(
        label: 'Model',
        explicitChildNodes: true,
        child: Column(children: [
          for (final (i, r) in rows.indexed) ...[
            if (i > 0) const SizedBox(height: 10),
            _ModelOption(
              row: r,
              size: formatBytes(_size(r)),
              selected: r.model.id == picked?.model.id,
              onTap: () => setState(() => _picked = r.model.id),
            ),
          ],
        ]),
      );
    }
    return FirstRunPage(
      maxWidth: 520,
      padding: const EdgeInsets.fromLTRB(0, 12, 0, 32),
      children: [
        FirstRunBack(onPressed: () => firstRunBack(context, FirstRunRoutes.welcome)),
        Padding(
          padding: const EdgeInsets.fromLTRB(28, 12, 28, 0),
          child: Semantics(header: true, child: Text('Pick a brain', style: NovaText.headline)),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(28, 8, 28, 0),
          child: Text('It downloads once and then works offline. You can change it later.',
              style: novaSans(15, 22, 400, color: NovaColors.muted)),
        ),
        Padding(padding: const EdgeInsets.fromLTRB(20, 28, 20, 0), child: body),
        Padding(
          padding: const EdgeInsets.fromLTRB(28, 28, 28, 0),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            Text('Run it on', style: novaSans(13, 18, 500, color: NovaColors.muted)),
            const SizedBox(height: 10),
            _CpuGpu(gpu: _gpu, onChanged: (g) => setState(() => _gpu = g)),
            if (_gpu) ...[
              const SizedBox(height: 10),
              Text('Faster to read your request, but on some phones, such as the Galaxy S22, the GPU gives worse answers.',
                  style: NovaText.caption.copyWith(color: NovaColors.warning)),
            ],
          ]),
        ),
        const FirstRunGap(),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 20),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            TallCta(
              label: picked == null ? 'Download' : 'Download ${formatBytes(_size(picked))}',
              loading: _busy,
              loadingLabel: 'Checking memory…',
              onPressed: picked == null ? null : () => _download(picked),
            ),
            const SizedBox(height: 12),
            Text('Use Wi-Fi for a faster download.', textAlign: TextAlign.center, style: novaSans(12, 16, 400, color: NovaColors.muted)),
          ]),
        ),
      ],
    );
  }

  Widget _lowMemory(BuildContext context, _LowMemory low, List<ModelRow> rows) {
    final fallback = rows.where((r) => r.model.id == kDefaultModelId).firstOrNull ??
        rows.where((r) => r.model.id != low.model.id).firstOrNull;
    final need = formatGb(low.needBytes);
    final sentence = low.freeBytes != null
        ? 'Your phone has about ${formatGb(low.freeBytes!)} GB free right now, and this model needs about $need GB while it runs.'
        : 'This model needs about $need GB of memory while it runs.';
    return FirstRunPage(
      padding: const EdgeInsets.fromLTRB(0, 12, 0, 32),
      children: [
        FirstRunBack(onPressed: () => setState(() => _low = null)),
        Padding(
          padding: const EdgeInsets.fromLTRB(28, 24, 28, 0),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            const _WarningIcon(),
            const SizedBox(height: 16),
            Semantics(header: true, child: Text('${low.model.name} needs more memory', style: NovaText.headline)),
            const SizedBox(height: 22),
            Text(sentence, style: novaSans(14, 20, 400, color: NovaColors.muted)),
          ]),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(20, 28, 20, 0),
          child: LiteCard(
            child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
              Text('What you can do', style: novaSans(15, 20, 700)),
              const SizedBox(height: 12),
              if (fallback != null) _Bullet('Pick a smaller model, such as ${fallback.model.name}'),
              if (fallback != null) const SizedBox(height: 6),
              const _Bullet('Close other apps and try again'),
            ]),
          ),
        ),
        const FirstRunGap(),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 20),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            if (fallback != null) ...[
              NovaButton.filled(
                label: 'Use ${fallback.model.name} instead',
                expand: true,
                onPressed: _busy
                    ? null
                    : () {
                        setState(() {
                          _low = null;
                          _picked = fallback.model.id;
                        });
                        _download(fallback);
                      },
              ),
              const SizedBox(height: 8),
            ],
            NovaButton.outlined(
              label: 'Try again',
              expand: true,
              loading: _busy,
              loadingLabel: 'Checking memory…',
              onPressed: () {
                final r = rows.where((r) => r.model.id == low.model.id).firstOrNull;
                if (r != null) _download(r);
              },
            ),
          ]),
        ),
      ],
    );
  }
}

class _WarningIcon extends StatelessWidget {
  const _WarningIcon();
  @override
  Widget build(BuildContext context) =>
      TintedIcon(icon: FirstRunIcons.warning, color: NovaColors.warning, tint: NovaColors.warningTint);
}

class _Bullet extends StatelessWidget {
  const _Bullet(this.text);
  final String text;

  @override
  Widget build(BuildContext context) {
    final style = novaSans(14, 20, 400, color: NovaColors.ink2);
    return Padding(
      padding: const EdgeInsets.only(left: 6),
      child: Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
        SizedBox(width: 14, child: Text('•', style: style)),
        Expanded(child: Text(text, style: style)),
      ]),
    );
  }
}

/// One model as a radio card.
class _ModelOption extends StatelessWidget {
  const _ModelOption({required this.row, required this.size, required this.selected, required this.onTap});

  final ModelRow row;
  final String size;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final note = row.model.summary;
    return Semantics(
      inMutuallyExclusiveGroup: true,
      checked: selected,
      child: Pressable(
        onTap: onTap,
        semanticLabel: '${row.model.name}, $size${note == null ? '' : '. $note'}',
        selected: selected,
        excludeChildSemantics: true,
        radius: NovaRadii.rLg,
        builder: (context, s) => AnimatedContainer(
          duration: NovaMotion.of(context),
          curve: NovaMotion.curve,
          padding: EdgeInsets.all(selected ? 15 : 16),
          decoration: BoxDecoration(
            color: Color.fromRGBO(255, 255, 255, selected ? 0.8 : (s.hovered ? 0.6 : 0.45)),
            borderRadius: NovaRadii.rLg,
            border: selected
                ? Border.all(color: NovaColors.indigo, width: 2)
                : Border.all(color: const Color(0xFFE3E8F4)),
          ),
          child: Row(children: [
            AnimatedContainer(
              duration: NovaMotion.of(context),
              width: 22,
              height: 22,
              decoration: BoxDecoration(
                shape: BoxShape.circle,
                border: selected
                    ? Border.all(color: NovaColors.indigo, width: 7)
                    : Border.all(color: NovaColors.switchOff, width: 2),
              ),
            ),
            const SizedBox(width: 14),
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text(row.model.name, style: novaSans(16, 20, 600)),
                if (note != null) ...[
                  const SizedBox(height: 2),
                  Text(note, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                ],
              ]),
            ),
            const SizedBox(width: 14),
            Text(size, style: NovaText.data.copyWith(fontSize: 12, color: NovaColors.muted)),
          ]),
        ),
      ),
    );
  }
}

/// CPU / GPU: a full-width two-segment switch on lite glass.
class _CpuGpu extends StatelessWidget {
  const _CpuGpu({required this.gpu, required this.onChanged});
  final bool gpu;
  final ValueChanged<bool> onChanged;

  @override
  Widget build(BuildContext context) {
    Widget seg(String label, bool isGpu) {
      final on = gpu == isGpu;
      return Expanded(
        child: Pressable(
          onTap: () => onChanged(isGpu),
          semanticLabel: label,
          toggled: on,
          excludeChildSemantics: true,
          minSize: const Size(NovaSpace.target, 40),
          builder: (context, _) => AnimatedContainer(
            duration: NovaMotion.of(context),
            height: 40,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: on ? NovaColors.surface : const Color(0x00FFFFFF),
              borderRadius: BorderRadius.circular(20),
              boxShadow: on ? NovaShadows.segment : null,
            ),
            child: Text(label, style: NovaText.label),
          ),
        ),
      );
    }

    return Container(
      padding: const EdgeInsets.all(4),
      decoration: BoxDecoration(
        color: NovaColors.lite,
        borderRadius: BorderRadius.circular(24),
        border: Border.all(color: NovaColors.liteEdge),
      ),
      child: Row(children: [seg('CPU', false), seg('GPU', true)]),
    );
  }
}
