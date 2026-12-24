import 'package:flutter/widgets.dart';

import 'nova_host.dart';

/// Makes the [NovaHost] reachable from any widget: `NovaHostScope.of(context)`.
class NovaHostScope extends InheritedWidget {
  const NovaHostScope({super.key, required this.host, required super.child});

  final NovaHost host;

  static NovaHost of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<NovaHostScope>();
    assert(scope != null, 'No NovaHostScope above this widget');
    return scope!.host;
  }

  static NovaHost? maybeOf(BuildContext context) =>
      context.dependOnInheritedWidgetOfExactType<NovaHostScope>()?.host;

  @override
  bool updateShouldNotify(NovaHostScope old) => old.host != host;
}

/// Shorthand: `context.host`.
extension NovaHostContext on BuildContext {
  NovaHost get host => NovaHostScope.of(this);
}

/// Builds from a host stream, starting from [initial] until the first event.
/// The stream is created once per [streamOf] identity key ([watchKey]).
class HostStreamBuilder<T> extends StatefulWidget {
  const HostStreamBuilder({
    super.key,
    required this.stream,
    required this.initial,
    required this.builder,
    this.watchKey,
  });

  /// Called once (again when [watchKey] changes) to open the stream.
  final Stream<T> Function(NovaHost host) stream;
  final T initial;
  final Widget Function(BuildContext context, T value) builder;
  final Object? watchKey;

  @override
  State<HostStreamBuilder<T>> createState() => _HostStreamBuilderState<T>();
}

class _HostStreamBuilderState<T> extends State<HostStreamBuilder<T>> {
  Stream<T>? _stream;
  NovaHost? _host;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final h = NovaHostScope.of(context);
    if (h != _host) {
      _host = h;
      _stream = widget.stream(h);
    }
  }

  @override
  void didUpdateWidget(HostStreamBuilder<T> old) {
    super.didUpdateWidget(old);
    if (old.watchKey != widget.watchKey) _stream = widget.stream(_host!);
  }

  @override
  Widget build(BuildContext context) => StreamBuilder<T>(
        stream: _stream,
        initialData: widget.initial,
        builder: (context, snap) => widget.builder(context, snap.data ?? widget.initial),
      );
}
