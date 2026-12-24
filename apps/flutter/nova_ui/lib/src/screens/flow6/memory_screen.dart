import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../app/routes.dart';
import '../../app/shell.dart';
import '../../host/models.dart';
import '../../host/nova_host.dart';
import '../../host/scope.dart';
import '../../icons/nova_icons.dart';
import '../../theme/tokens.dart';
import '../../widgets/buttons.dart';
import '../../widgets/overlays.dart';
import '../../widgets/pressable.dart';
import '../../widgets/surfaces.dart';

/// Route name of the Add a memory page.
const addMemoryRoute = 'AddMemory';

/// Memory (canvas boards "Memory" and "MemoryEmpty"): what NovaAgent
/// remembers, from the `memory.list` stream. The bin forgets one at once
/// (`memory.forget`) and a snackbar offers Undo, which adds the same text
/// back (`memory.add`). "Add memory" opens the AddMemory page.
class MemoryScreen extends StatefulWidget {
  const MemoryScreen({super.key});

  @override
  State<MemoryScreen> createState() => _MemoryScreenState();
}

class _MemoryScreenState extends State<MemoryScreen> {
  NovaHost? _host;
  StreamSubscription<List<MemoryItem>>? _sub;
  List<MemoryItem>? _items;
  Object? _error;

  /// Keys forgotten in this session but not yet gone from the stream, so
  /// the row disappears at once.
  final Set<String> _forgetting = {};

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = context.host;
    if (h != _host) {
      _host = h;
      _listen();
    }
  }

  void _listen() {
    _sub?.cancel();
    setState(() => _error = null);
    _sub = _host!.memoryList.listen(
      (l) {
        if (!mounted) return;
        setState(() {
          _items = l;
          _forgetting.removeWhere((k) => !l.any((m) => m.key == k));
        });
      },
      onError: (Object e) {
        if (mounted) setState(() => _error = e);
      },
    );
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<void> _forget(MemoryItem m) async {
    final host = context.host;
    setState(() => _forgetting.add(m.key));
    try {
      await host.memoryForget(m.key);
      if (!mounted) return;
      showNovaSnackbar(
        context,
        'Forgot “${_short(m.text)}”',
        actionLabel: 'Undo',
        onAction: () {
          host.memoryAdd(m.text);
        },
      );
    } catch (_) {
      if (!mounted) return;
      setState(() => _forgetting.remove(m.key));
      showNovaSnackbar(context, "Couldn't forget that. Try again.");
    }
  }

  static String _short(String t) => t.length <= 32 ? t : '${t.substring(0, 31).trimRight()}…';

  void _add() => context.novaPush(addMemoryRoute);

  @override
  Widget build(BuildContext context) {
    final items = _items?.where((m) => !_forgetting.contains(m.key)).toList();
    final empty = items != null && items.isEmpty;
    final Widget body;
    if (_error != null && items == null) {
      body = _ErrorState(onRetry: _listen);
    } else if (items == null) {
      body = const Padding(
        padding: EdgeInsets.only(top: 40),
        child: Align(alignment: Alignment.centerLeft, child: NovaSpinner(size: 22)),
      );
    } else if (empty) {
      body = Padding(
        padding: const EdgeInsets.only(top: 12 + 40),
        child: _EmptyState(
          onStart: () {
            context.host.chatNew();
            context.novaGo(NovaRoutes.main);
          },
        ),
      );
    } else {
      body = Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const SizedBox(height: 24),
          for (final m in items) _MemoryRow(item: m, onForget: () => _forget(m)),
          const _Divider(),
          const SizedBox(height: 16),
          Text(
            'Tap Add memory, or say “remember that…” in a chat.',
            style: NovaText.caption.copyWith(color: NovaColors.muted, height: 1.3),
          ),
        ],
      );
    }

    return Stack(
      children: [
        Positioned.fill(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              const NovaTopBar(),
              Expanded(
                child: SingleChildScrollView(
                  child: NovaColumn(
                    maxWidth: NovaSpace.columnNarrow,
                    padding: EdgeInsets.fromLTRB(20, 4, 20, 112 + MediaQuery.viewPaddingOf(context).bottom),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        Semantics(header: true, child: Text('Memory', style: NovaText.headline)),
                        const SizedBox(height: 6),
                        Text(
                          empty
                              ? 'What NovaAgent remembers about you. Kept on this device.'
                              : 'What NovaAgent remembers about you. Kept on this device. Tap the bin to forget one.',
                          style: NovaText.label.weight(400).copyWith(color: NovaColors.muted),
                        ),
                        body,
                      ],
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
        Positioned(
          right: 20,
          bottom: 24 + MediaQuery.viewPaddingOf(context).bottom,
          child: _AddFab(onPressed: _add),
        ),
      ],
    );
  }
}

class _Divider extends StatelessWidget {
  const _Divider();
  @override
  Widget build(BuildContext context) => const SizedBox(height: 1, child: ColoredBox(color: NovaColors.line));
}

class _MemoryRow extends StatelessWidget {
  const _MemoryRow({required this.item, required this.onForget});
  final MemoryItem item;
  final VoidCallback onForget;

  @override
  Widget build(BuildContext context) => Column(
    crossAxisAlignment: CrossAxisAlignment.stretch,
    children: [
      const _Divider(),
      ConstrainedBox(
        constraints: const BoxConstraints(minHeight: 56),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 4, 8, 4),
          child: Row(
            children: [
              Expanded(child: Text(item.text, style: NovaText.bubble)),
              const SizedBox(width: 12),
              NovaIconButton(
                icon: NovaIcons.trash,
                semanticLabel: 'Forget: ${item.text}',
                iconSize: 18,
                color: NovaColors.muted,
                onPressed: onForget,
              ),
            ],
          ),
        ),
      ),
    ],
  );
}

class _EmptyState extends StatelessWidget {
  const _EmptyState({required this.onStart});
  final VoidCallback onStart;

  @override
  Widget build(BuildContext context) => Align(
    alignment: Alignment.centerLeft,
    child: ConstrainedBox(
      constraints: const BoxConstraints(maxWidth: 420),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        mainAxisSize: MainAxisSize.min,
        children: [
          Container(
            width: 48,
            height: 48,
            decoration: const BoxDecoration(color: NovaColors.indigoTint, shape: BoxShape.circle),
            alignment: Alignment.center,
            child: NovaIcon(NovaIcons.memory, size: 22, color: NovaColors.indigo),
          ),
          const SizedBox(height: 12),
          Text('Nothing remembered yet', style: novaSans(17, 24, 700)),
          const SizedBox(height: 12),
          Text(
            'Tap Add memory to write one yourself, or say “remember that I prefer short replies” '
            'in any chat. You can forget anything at any time.',
            style: NovaText.bubble.copyWith(color: NovaColors.muted),
          ),
          const SizedBox(height: 12),
          NovaButton.tonal(label: 'Start a chat', onPressed: onStart),
        ],
      ),
    ),
  );
}

class _ErrorState extends StatelessWidget {
  const _ErrorState({required this.onRetry});
  final VoidCallback onRetry;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(top: 24),
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Semantics(
          liveRegion: true,
          child: Text(
            "Couldn't load your memories. Try again.",
            style: NovaText.body.copyWith(color: NovaColors.danger),
          ),
        ),
        const SizedBox(height: 8),
        NovaButton.outlined(label: 'Try again', onPressed: onRetry),
      ],
    ),
  );
}

/// The floating "Add memory" button: 56px indigo pill, bottom right.
class _AddFab extends StatelessWidget {
  const _AddFab({required this.onPressed});
  final VoidCallback onPressed;

  @override
  Widget build(BuildContext context) => Pressable(
    onTap: onPressed,
    semanticLabel: 'Add memory',
    excludeChildSemantics: true,
    radius: _fabRadius,
    builder: (context, s) => CustomPaint(
      painter: const OuterShadowPainter(_fabRadius, _fabShadow),
      child: AnimatedContainer(
        duration: NovaMotion.of(context),
        height: 56,
        padding: const EdgeInsets.symmetric(horizontal: 22),
        decoration: BoxDecoration(
          color: s.hovered || s.pressed ? NovaColors.indigoDeep : NovaColors.indigo,
          borderRadius: _fabRadius,
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            NovaIcon(NovaIcons.plus, size: 20, color: NovaColors.surface, strokeWidth: 2),
            const SizedBox(width: 8),
            Text('Add memory', style: novaSans(15, 22, 600).copyWith(color: NovaColors.surface)),
          ],
        ),
      ),
    ),
  );

  static const _fabRadius = BorderRadius.all(Radius.circular(28));
  static const _fabShadow = [BoxShadow(color: Color.fromRGBO(30, 58, 138, 0.3), offset: Offset(0, 12), blurRadius: 32)];
}
