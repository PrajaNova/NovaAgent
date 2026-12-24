import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:nova_ui/nova_ui.dart';

/// A host that replays scripted `chat.state` events.
class _ScriptHost extends NovaHost {
  final events = StreamController<Object?>();
  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async => null;
  @override
  Stream<Object?> watchTopic(String topic, [JsonMap args = const {}]) => events.stream;
}

JsonMap _user(String t, String text) => {'key': 'user:$t', 'type': 'user', 'turnId': t, 'text': text};
JsonMap _agent(String t, String text) => {
      'key': 'agent:$t',
      'type': 'agent',
      'turnId': t,
      'card': {'type': 'stream', 'text': text, 'running': false, 'steps': const [], 'media': const []},
    };

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('chat.state applies order + upserts diffs', () async {
    final h = _ScriptHost();
    final out = <ChatState>[];
    final sub = h.chatState.listen(out.add);
    h.events
      ..add({'chatId': 'c', 'items': [_user('t1', 'hi'), _agent('t1', 'Hel')]})
      ..add({'chatId': 'c', 'order': ['user:t1', 'agent:t1'], 'upserts': [_agent('t1', 'Hello')]})
      ..add({'chatId': 'c', 'order': ['user:t1', 'agent:t1', 'user:t2'], 'upserts': [_user('t2', 'again')]})
      ..add({'chatId': 'c', 'order': ['user:t2'], 'upserts': const []});
    await pumpEventQueue();
    expect(out, hasLength(4));
    expect(((out[1].items[1] as AgentItem).card as StreamCard).text, 'Hello');
    expect(out[2].items.map((i) => i.key), ['user:t1', 'agent:t1', 'user:t2']);
    expect(out[3].items.map((i) => i.key), ['user:t2']);
    await sub.cancel();
  });

  test('models parse tolerantly', () {
    final c = ChatCard.fromMap({
      'type': 'confirm',
      'id': 'stream-confirm:t1:0',
      'title': 'Send text to Mom',
      'target': 'Mom',
      'verb': 'Send',
      'lines': ['On my way'],
      'shownAtMs': 5,
    }) as ConfirmCardData;
    expect(c.id, 'stream-confirm:t1:0');
    expect(c.alwaysLabel, isNull);
    expect(ChatCard.fromMap({'type': 'brandNew'}), isA<UnknownCard>());
    expect(ConfirmResult.fromMap({'accepted': false, 'reason': 'NOT_ARMED'}).reason, 'NOT_ARMED');
    expect(VoiceLevels.fromMap({'in': 0.5, 'out': 1}).output, 1.0);
    expect(DownloadState.fromMap({'state': 'Failed', 'error': 'NET', 'message': 'No network'}).message, 'No network');
    expect(RuleRun.fromMap({'atMs': 1, 'status': 'Waiting', 'canSend': true}).canSend, isTrue);
  });

  test('ChannelNovaHost watch protocol', () async {
    const methods = MethodChannel('nova/host');
    final calls = <MethodCall>[];
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'watch') return 7;
      if (call.method == 'models.optionsGet') return {'supported': false};
      return null;
    });
    messenger.setMockStreamHandler(
      const EventChannel('nova/host/events'),
      MockStreamHandler.inline(onListen: (_, sink) {
        sink.success({'topic': 'chat.inputReset', 'sub': 7, 'data': {'seq': 3}});
      }),
    );
    final host = ChannelNovaHost();
    final seq = await host.chatInputReset.first;
    expect(seq, 3);
    await pumpEventQueue();
    expect(calls.map((c) => c.method), ['watch', 'unwatch']);
    expect(calls.first.arguments, {'topic': 'chat.inputReset', 'args': <String, Object?>{}});
    expect((calls.last.arguments as Map)['subId'], 7);
    await expectLater(host.invoke('models.optionsGet'), throwsA(isA<NovaUnsupported>()));
    host.dispose();
  });

  test('FakeHost confirm refuses a stale card', () async {
    final h = FakeHost(live: false);
    final r = await h.chatConfirm(turnId: 't2', cardId: 'wrong', choice: 'once');
    expect(r.accepted, isFalse);
    expect(r.reason, 'STALE_CARD');
    h.dispose();
  });

  test('UserItem parses string attachment name', () {
    final item = ChatItem.fromMap({'type': 'user', 'turnId': '1', 'text': 'Summarise', 'attachment': 'notes.pdf'});
    expect(item, isA<UserItem>());
    expect((item as UserItem).attachment?.name, 'notes.pdf');
  });
}
