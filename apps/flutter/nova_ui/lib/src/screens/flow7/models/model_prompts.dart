// Shows the native model prompts (`models.prompt`) as dialogs: mobile data,
// low space, maybe too big, remove a model you added.
import 'dart:async';

import 'package:flutter/widgets.dart';

import '../../../host/models.dart';
import '../../../host/nova_host.dart';
import '../../../host/scope.dart';
import '../../../icons/nova_icons.dart';
import 'model_format.dart';
import 'model_widgets.dart';

/// Wraps a model screen: while `models.prompt` is set, its dialog is open;
/// the answer goes back through `models.confirmPrompt`,
/// `models.confirmRemove` or `models.dismissPrompt`.
class ModelPromptHost extends StatefulWidget {
  const ModelPromptHost({super.key, required this.child});
  final Widget child;

  @override
  State<ModelPromptHost> createState() => _ModelPromptHostState();
}

class _ModelPromptHostState extends State<ModelPromptHost> {
  /// Mounted hosts, newest last: only the newest (the screen on top) shows
  /// a prompt, so a detail page over the list doesn't show it twice.
  static final List<_ModelPromptHostState> _stack = [];
  bool get _onTop => _stack.isNotEmpty && identical(_stack.last, this);
  ModelPrompt? _latest;

  @override
  void initState() {
    super.initState();
    _stack.add(this);
  }
  NovaHost? _host;
  StreamSubscription<ModelPrompt?>? _promptSub;
  StreamSubscription<List<ModelRow>>? _rowsSub;
  List<ModelRow> _rows = const [];
  ModelPrompt? _showing;
  NavigatorState? _dialogNav;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h == _host) return;
    _host = h;
    _promptSub?.cancel();
    _rowsSub?.cancel();
    _rowsSub = h.modelRows.listen((r) => _rows = r, onError: (Object _) {});
    _promptSub = h.modelPrompt.listen(_onPrompt, onError: (Object _) {});
  }

  @override
  void dispose() {
    final wasTop = _onTop;
    _stack.remove(this);
    if (wasTop && _stack.isNotEmpty) {
      final next = _stack.last;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (next.mounted) next._onPrompt(next._latest);
      });
    }
    _promptSub?.cancel();
    _rowsSub?.cancel();
    super.dispose();
  }

  ModelRow? _row(String? id) {
    for (final r in _rows) {
      if (r.model.id == id) return r;
    }
    return null;
  }

  void _onPrompt(ModelPrompt? p) {
    _latest = p;
    if (!mounted || !_onTop) return;
    if (p == null) {
      // Native cleared it: close ours if it is still open.
      if (_showing != null) {
        _showing = null;
        _dialogNav?.pop();
      }
      return;
    }
    if (_showing != null && _showing!.kind == p.kind && _showing!.id == p.id) return;
    if (_showing != null) _dialogNav?.pop();
    _show(p);
  }

  Future<void> _show(ModelPrompt p) async {
    _showing = p;
    _dialogNav = Navigator.of(context);
    final host = _host!;
    final r = _row(p.id);
    final name = r?.model.name ?? 'This model';
    final size = r == null ? null : formatBytes(modelSize(r));
    final bool? ok;
    switch (p.kind) {
      case 'MeteredWarning':
        ok = await showModelDialog(
          context,
          title: 'Download on mobile data?',
          message: '$name is ${size ?? 'a large file'}. You are on mobile data, so this may use a lot of your plan.',
          confirmLabel: 'Download',
        );
      case 'LowSpace':
        ok = await showModelDialog(
          context,
          title: 'Not enough space',
          message: 'There is not enough free space on this phone for this model. Free up some space, then try again.',
          confirmLabel: 'OK',
          cancelLabel: null,
        );
      case 'MaybeTooBig':
        final need = r?.memoryNeedBytes;
        ok = await showModelDialog(
          context,
          title: '$name may not fit in memory',
          message: need == null
              ? 'It may be too big for this phone and fail to load. You can still try.'
              : 'It needs about ${formatBytes(need)} while it runs, so on this phone it may be slow or fail to load. You can still try.',
          confirmLabel: 'Download anyway',
        );
      case 'ConfirmRemove':
        ok = await showModelDialog(
          context,
          title: 'Remove $name?',
          message: 'It is deleted from this phone and from the model list. Chats use another downloaded model.',
          confirmLabel: 'Remove',
          icon: NovaIcons.trash,
          danger: true,
        );
      default:
        ok = false;
    }
    // Popped because native moved on: answer nothing.
    if (!identical(_showing, p)) return;
    _showing = null;
    if (ok == true && p.kind == 'ConfirmRemove') {
      await host.modelsConfirmRemove();
    } else if (ok == true && p.kind != 'LowSpace') {
      await host.modelsConfirmPrompt();
    } else {
      await host.modelsDismissPrompt();
    }
  }

  @override
  Widget build(BuildContext context) => widget.child;
}
