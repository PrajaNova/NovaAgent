import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../host/models.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/overlays.dart';
import 'first_run.dart';

/// Voice setup (canvas board "VoiceSetup"), the last first-run step: Add
/// voice pack starts `voice.pack.download` (it keeps going in the
/// background), Not now skips it. Both finish onboarding
/// (`app.finishOnboarding`) and open Home.
class VoiceSetupScreen extends StatefulWidget {
  const VoiceSetupScreen({super.key});

  @override
  State<VoiceSetupScreen> createState() => _VoiceSetupScreenState();
}

class _VoiceSetupScreenState extends State<VoiceSetupScreen> {
  bool _busy = false;

  Future<void> _finish({required bool addPack}) async {
    final host = context.host;
    setState(() => _busy = true);
    try {
      if (addPack) await host.voicePackDownload();
      await host.appFinishOnboarding();
      if (!mounted) return;
      Navigator.of(context).pushNamedAndRemoveUntil(NovaRoutes.main, (_) => false);
    } catch (e) {
      if (mounted) {
        setState(() => _busy = false);
        showNovaSnackbar(context, hostErrorText(e));
      }
    }
  }

  @override
  Widget build(BuildContext context) => HostWatch<DownloadState>(
        stream: (h) => h.voicePack,
        builder: (context, pack) {
          final state = pack.data?.state;
          final ready = state == 'Ready';
          final downloading = state == 'Downloading';
          return FirstRunPage(
            padding: const EdgeInsets.fromLTRB(0, 12, 0, 32),
            children: [
              const SizedBox(height: 48),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 28),
                child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                  TintedIcon(icon: NovaIcons.talk, color: NovaColors.indigo, tint: NovaColors.indigoTint),
                  const SizedBox(height: 12),
                  Semantics(header: true, child: Text('Talk to NovaAgent', style: NovaText.headline)),
                  const SizedBox(height: 18),
                  Text(
                    'Add the voice pack to talk hands-free and use the voice bubble. It runs on your device, in English.',
                    style: novaSans(14, 20, 400, color: NovaColors.muted),
                  ),
                ]),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(20, 28, 20, 0),
                child: DecoratedBox(
                  decoration: BoxDecoration(
                    color: NovaColors.lite,
                    borderRadius: NovaRadii.rLg,
                    border: Border.all(color: NovaColors.liteEdge),
                  ),
                  child: Column(children: [
                    _PackPart(id: VoiceModelIds.asr, title: 'Listening', engine: 'Moonshine', ready: ready),
                    const SizedBox(height: 1, width: double.infinity, child: ColoredBox(color: NovaColors.line)),
                    _PackPart(id: VoiceModelIds.tts, title: 'Speaking', engine: 'Supertonic 3', ready: ready),
                  ]),
                ),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(28, 16, 28, 0),
                child: Text(
                  pack.data?.state == 'Failed'
                      ? (pack.data?.message ?? "The voice pack didn't download. You can try again from Settings.")
                      : 'NovaAgent asks for the microphone only when you first tap Talk.',
                  style: NovaText.caption.copyWith(color: pack.data?.state == 'Failed' ? NovaColors.danger : NovaColors.muted),
                ),
              ),
              const FirstRunGap(),
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 20),
                child: Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
                  if (ready || downloading)
                    NovaButton.filled(label: 'Continue', expand: true, loading: _busy, onPressed: () => _finish(addPack: false))
                  else ...[
                    NovaButton.filled(
                      label: 'Add voice pack',
                      icon: FirstRunIcons.download,
                      expand: true,
                      loading: _busy,
                      loadingLabel: 'Adding voice pack…',
                      onPressed: () => _finish(addPack: true),
                    ),
                    const SizedBox(height: 8),
                    NovaButton.text(label: 'Not now', expand: true, onPressed: _busy ? null : () => _finish(addPack: false)),
                  ],
                ]),
              ),
            ],
          );
        },
      );
}

/// One part of the voice pack with its download size from `voice.model`.
class _PackPart extends StatelessWidget {
  const _PackPart({required this.id, required this.title, required this.engine, required this.ready});
  final String id, title, engine;
  final bool ready;

  @override
  Widget build(BuildContext context) => HostWatch<VoiceModelState>(
        stream: (h) => h.voiceModel(id),
        builder: (context, snap) {
          final m = snap.data;
          final size = m?.total;
          final trailing = (ready || m?.state == 'Ready')
              ? 'Ready'
              : (m?.state == 'Downloading' && size != null && m?.bytes != null)
                  ? '${formatBytes(m!.bytes!)} of ${formatBytes(size)}'
                  : (size != null ? formatBytes(size) : null);
          return MergeSemantics(
            child: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 64),
              child: Padding(
                padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 12),
                child: Row(children: [
                  Expanded(
                    child: Column(crossAxisAlignment: CrossAxisAlignment.start, mainAxisSize: MainAxisSize.min, children: [
                      Text(title, style: NovaText.rowTitle),
                      const SizedBox(height: 2),
                      Text(engine, style: NovaText.caption.copyWith(color: NovaColors.muted)),
                    ]),
                  ),
                  if (trailing != null) ...[
                    const SizedBox(width: 16),
                    Text(trailing, style: NovaText.data.copyWith(color: NovaColors.muted)),
                  ],
                ]),
              ),
            ),
          );
        },
      );
}
