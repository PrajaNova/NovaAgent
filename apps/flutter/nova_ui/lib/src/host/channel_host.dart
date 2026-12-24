import 'dart:async';

import 'package:flutter/services.dart';

import 'models.dart';
import 'nova_host.dart';

/// [NovaHost] over MethodChannel `nova/host` and EventChannel
/// `nova/host/events` (StandardMethodCodec).
///
/// Watch protocol: `watch({topic, args}) -> subId` and `unwatch({subId})`;
/// every event on the EventChannel is `{topic, sub, data}` and is routed to
/// the stream that owns `sub`. Native only collects a topic while watched.
class ChannelNovaHost extends NovaHost {
  // ignore_for_file: prefer_initializing_formals
  ChannelNovaHost({
    MethodChannel methods = const MethodChannel('nova/host'),
    EventChannel events = const EventChannel('nova/host/events'),
  })  : _methods = methods,
        _events = events;

  final MethodChannel _methods;
  final EventChannel _events;
  final Map<String, StreamController<Object?>> _subs = {};
  final Map<String, List<Object?>> _early = {};
  StreamSubscription<Object?>? _eventSub;

  void _ensureEvents() {
    _eventSub ??= _events.receiveBroadcastStream().listen((event) {
      final m = asMap(event);
      final sub = '${m['sub']}';
      final data = m['data'];
      final c = _subs[sub];
      if (c == null) {
        // An event can beat the watch() reply; keep it until the id is known.
        (_early[sub] ??= []).add(data);
        return;
      }
      _deliver(c, str(m, 'topic'), data);
    }, onError: (Object e) {
      for (final c in _subs.values) {
        c.addError(e);
      }
    });
  }

  void _deliver(StreamController<Object?> c, String topic, Object? data) {
    final m = data is Map ? asMap(data) : null;
    if (m != null && m.length == 1 && m['supported'] == false) {
      c.addError(NovaUnsupported(topic));
    } else {
      c.add(data);
    }
  }

  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async {
    final r = await _methods.invokeMethod<Object?>(method, args);
    if (r is Map && r.length == 1 && r['supported'] == false) throw NovaUnsupported(method);
    return r;
  }

  @override
  Stream<Object?> watchTopic(String topic, [JsonMap args = const {}]) {
    String? subId;
    Object? rawId; // native's id as sent (a number on Android), echoed to unwatch
    var cancelled = false;
    late final StreamController<Object?> controller;
    controller = StreamController<Object?>(
      onListen: () async {
        _ensureEvents();
        try {
          final id = await _methods.invokeMethod<Object?>('watch', {'topic': topic, 'args': args});
          if (id is Map && id['supported'] == false) {
            controller.addError(NovaUnsupported(topic));
            return;
          }
          rawId = id;
          subId = '$id';
          if (cancelled) {
            await _methods.invokeMethod<void>('unwatch', {'subId': rawId});
            return;
          }
          _subs[subId!] = controller;
          for (final d in _early.remove(subId) ?? const []) {
            _deliver(controller, topic, d);
          }
        } catch (e) {
          controller.addError(e);
        }
      },
      onCancel: () async {
        cancelled = true;
        final id = subId;
        if (id == null) return;
        _subs.remove(id);
        try {
          await _methods.invokeMethod<void>('unwatch', {'subId': rawId});
        } catch (_) {
          // The engine may already be gone.
        }
      },
    );
    return controller.stream;
  }

  @override
  void dispose() {
    _eventSub?.cancel();
    _eventSub = null;
    for (final c in _subs.values) {
      c.close();
    }
    _subs.clear();
  }
}
