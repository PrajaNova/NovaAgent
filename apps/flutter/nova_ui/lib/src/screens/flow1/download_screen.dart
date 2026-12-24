import 'package:flutter/widgets.dart';

import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/logo.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/controls.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';
import 'first_run.dart';

/// Downloading (canvas board "Download"): the model's progress from
/// `models.rows`, Pause (`models.cancel`) and on to Voice setup. Native may
/// ask first through `models.prompt` (mobile data, low space, maybe too big);
/// that shows as a dialog here.
class DownloadScreen extends StatefulWidget {
  const DownloadScreen({super.key, this.modelId});

  /// The model being downloaded. Null: the row that is downloading, else the
  /// active one.
  final String? modelId;

  @override
  State<DownloadScreen> createState() => _DownloadScreenState();
}

class _DownloadScreenState extends State<DownloadScreen> {
  String? _id;
  bool _promptOpen = false;

  /// The prompt last shown; it is not shown again until native clears it.
  ModelPrompt? _shown;

  ModelRow? _row(List<ModelRow> rows) {
    if (rows.isEmpty) return null;
    final id = _id ?? widget.modelId;
    final byId = id == null ? null : rows.where((r) => r.model.id == id).firstOrNull;
    final r = byId ??
        rows.where((r) => r.row.state == 'Downloading').firstOrNull ??
        rows.where((r) => r.active).firstOrNull ??
        rows.first;
    _id = r.model.id;
    return r;
  }

  Future<void> _call(Future<void> Function() f) async {
    try {
      await f();
    } catch (e) {
      if (mounted) showNovaSnackbar(context, hostErrorText(e));
    }
  }

  void _onPrompt(ModelPrompt? p, List<ModelRow> rows) {
    if (p == null || _promptOpen || p.kind == 'ConfirmRemove') return;
    if (_shown != null && _shown!.kind == p.kind && _shown!.id == p.id) return;
    _promptOpen = true;
    _shown = p;
    final row = rows.where((r) => r.model.id == (p.id ?? _id)).firstOrNull;
    final name = row?.model.name ?? 'This model';
    final size = row == null ? null : formatBytes(row.model.sizeBytes ?? row.totalBytes);
    final host = context.host;
    final (title, text, confirm) = switch (p.kind) {
      'LowSpace' => ('Not enough space', 'Free up space on your device for $name${size == null ? '' : ' ($size)'}, then try again.', null),
      'MaybeTooBig' => (
          '$name may be too big',
          'It may not fit in your device\'s memory and could fail to load.',
          'Download anyway'
        ),
      _ => ('Download on mobile data?', '$name${size == null ? '' : ' is $size. It'} downloads faster on Wi-Fi and uses no mobile data there.', 'Download'),
    };
    showNovaSheet<void>(
      context,
      title: title,
      alert: true,
      dismissible: false,
      builder: (ctx) => Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
        Text(text, style: NovaText.body.copyWith(color: NovaColors.muted)),
        const SizedBox(height: 24),
        Row(mainAxisAlignment: MainAxisAlignment.end, children: [
          NovaButton.outlined(
            label: confirm == null ? 'OK' : 'Not now',
            onPressed: () {
              Navigator.of(ctx).pop();
              _call(host.modelsDismissPrompt);
            },
          ),
          if (confirm != null) ...[
            const SizedBox(width: 8),
            NovaButton.filled(
              label: confirm,
              onPressed: () {
                Navigator.of(ctx).pop();
                _call(host.modelsConfirmPrompt);
              },
            ),
          ],
        ]),
      ]),
    ).whenComplete(() => _promptOpen = false);
  }

  @override
  Widget build(BuildContext context) => HostWatch<List<ModelRow>>(
        stream: (h) => h.modelRows,
        builder: (context, snap) {
          final rows = snap.data ?? const <ModelRow>[];
          return HostWatch<ModelPrompt?>(
            stream: (h) => h.modelPrompt,
            builder: (context, prompt) {
              if (prompt.hasData && prompt.data == null) _shown = null;
              if (prompt.hasData && prompt.data != null && !_promptOpen) {
                WidgetsBinding.instance.addPostFrameCallback((_) {
                  if (mounted) _onPrompt(prompt.data, rows);
                });
              }
              return _page(context, snap, _row(rows));
            },
          );
        },
      );

  Widget _page(BuildContext context, AsyncSnapshot<List<ModelRow>> snap, ModelRow? row) {
    final host = context.host;
    final name = row?.model.name ?? 'Your model';
    final state = row?.row.state ?? 'NotDownloaded';
    final total = row == null ? 0 : (row.totalBytes > 0 ? row.totalBytes : (row.model.sizeBytes ?? 0));
    final done = row == null ? 0 : (state == 'Ready' ? total : row.downloadedBytes);
    final ready = state == 'Ready';
    final failed = state == 'Error';
    final downloading = state == 'Downloading';
    final paused = !ready && !downloading && !failed;

    final subtitle = switch (state) {
      'Ready' => '$name is ready. NovaAgent works offline now.',
      'Error' => "$name didn't finish downloading.",
      'Downloading' => '$name is downloading. After this, NovaAgent works offline.',
      _ => done > 0 ? '$name is paused.' : '$name is waiting to download.',
    };
    final note = switch (state) {
      'Ready' => 'Downloaded and ready to use.',
      'Error' => row?.row.message ?? 'The download stopped. Check your connection and try again.',
      'Downloading' => "You can leave this screen. It keeps downloading, and we'll tell you when it's ready.",
      _ => 'Nothing is downloading right now.',
    };
    final numbers = total > 0 ? (ready ? formatBytes(total) : '${formatBytes(done)} of ${formatBytes(total)}') : null;

    Widget progressCard;
    if (row == null) {
      progressCard = LiteCard(
        padding: const EdgeInsets.all(18),
        child: snap.hasError
            ? Text("Couldn't read the download. ${hostErrorText(snap.error!)}", style: NovaText.caption.copyWith(color: NovaColors.danger))
            : const Center(child: NovaSpinner(size: 22)),
      );
    } else {
      progressCard = LiteCard(
        padding: const EdgeInsets.all(18),
        child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          Row(crossAxisAlignment: CrossAxisAlignment.baseline, textBaseline: TextBaseline.alphabetic, children: [
            Expanded(child: Text(name, style: novaSans(15, 20, 700))),
            if (numbers != null) ...[
              const SizedBox(width: 12),
              Text(numbers, style: NovaText.data.copyWith(color: NovaColors.muted)),
            ],
          ]),
          const SizedBox(height: 12),
          NovaProgress(value: total > 0 ? done / total : null, semanticLabel: 'Download'),
          const SizedBox(height: 12),
          Text(note, style: NovaText.caption.copyWith(color: failed ? NovaColors.danger : NovaColors.muted)),
        ]),
      );
    }

    final id = row?.model.id;
    return FirstRunPage(
      padding: const EdgeInsets.fromLTRB(0, 12, 0, 32),
      children: [
        const SizedBox(height: 48),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 28),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            const Align(alignment: Alignment.centerLeft, child: NovaLogo(size: 40)),
            const SizedBox(height: 12),
            Semantics(header: true, child: Text('Getting your brain ready', style: NovaText.headline)),
            const SizedBox(height: 18),
            Text(subtitle, style: novaSans(14, 20, 400, color: NovaColors.muted)),
          ]),
        ),
        Padding(padding: const EdgeInsets.fromLTRB(20, 32, 20, 0), child: progressCard),
        Padding(
          padding: const EdgeInsets.fromLTRB(20, 20, 20, 0),
          child: LiteCard(
            child: MergeSemantics(
              child: Row(children: [
                TintedIcon(icon: FirstRunIcons.speaker, color: NovaColors.indigo, tint: NovaColors.indigoTint, size: 48, iconSize: 22),
                const SizedBox(width: 14),
                Expanded(
                  child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                    Text('Voice pack next', style: novaSans(15, 20, 700)),
                    Text('Listening and speaking, also offline. You can add it later.',
                        style: NovaText.caption.copyWith(color: NovaColors.muted)),
                  ]),
                ),
              ]),
            ),
          ),
        ),
        const FirstRunGap(),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 20),
          child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
            if (id != null && downloading)
              NovaButton.outlined(label: 'Pause', expand: true, onPressed: () => _call(() => host.modelsCancel(id))),
            if (id != null && (paused || failed))
              NovaButton.outlined(
                label: failed ? 'Try again' : (done > 0 ? 'Resume' : 'Download'),
                expand: true,
                onPressed: () => _call(() => host.modelsDownload(id)),
              ),
            if (!ready) const SizedBox(height: 8),
            if (ready)
              NovaButton.filled(
                label: 'Continue to voice setup',
                expand: true,
                onPressed: () => Navigator.of(context).pushNamed(FirstRunRoutes.voiceSetup),
              )
            else
              NovaButton.text(
                label: 'Continue to voice setup',
                expand: true,
                onPressed: () => Navigator.of(context).pushNamed(FirstRunRoutes.voiceSetup),
              ),
          ]),
        ),
      ],
    );
  }
}
