import 'dart:async';

import 'models.dart';
import 'nova_host.dart';

/// An in-memory [NovaHost] with sample data, for previews, screenshots, the
/// macOS build with `--dart-define=FAKE_HOST=true`, and tests. It speaks the
/// same wire shapes as native, so the typed layer is exercised too.
///
/// Sample content is example data: chats follow the canvas, and everything
/// else (memories, rules, skills, model summaries) says "Example".
class FakeHost extends NovaHost {
  FakeHost({String? openChat = 'c1', this.live = true}) {
    _seed();
    if (openChat != null) _openChat(openChat);
  }

  /// When false nothing runs on timers: replies appear at once and downloads
  /// stand still (for tests and screenshots).
  final bool live;

  /// Every call made, newest last, for tests.
  final List<(String, JsonMap)> calls = [];

  final Map<String, _Topic> _topics = {};
  final List<Timer> _timers = [];
  final Map<String, List<JsonMap>> _chatItems = {};
  final List<JsonMap> _chats = [];
  JsonMap _chat = {};
  int _seq = 100;
  int get _now => DateTime(2026, 12, 24, 18, 30).millisecondsSinceEpoch;

  _Topic _t(String topic, [JsonMap args = const {}]) {
    final key = args.isEmpty ? topic : '$topic${args.values.join(',')}';
    return _topics.putIfAbsent(key, () => _Topic(_initial(topic, args)));
  }

  void _set(String topic, Object? value, [JsonMap args = const {}]) => _t(topic, args).set(value);
  Object? _get(String topic, [JsonMap args = const {}]) => _t(topic, args).value;

  // ------------------------------------------------------------ sample data

  late NovaSettings _settings;
  late List<JsonMap> _models;
  late List<JsonMap> _rules;
  late List<JsonMap> _memories;
  late List<JsonMap> _allow;
  late JsonMap _perm;
  late JsonMap _hosted;

  void _seed() {
    _settings = const NovaSettings(onboardingDone: true, talkHintShown: true);
    final h = _now;
    _chats.addAll([
      {'id': 'c1', 'title': 'Timer and a message', 'updatedAt': h - 60000, 'brain': 'phone'},
      {'id': 'c2', 'title': 'Rent PDF for Sam', 'updatedAt': h - 3600000, 'brain': 'phone'},
      {'id': 'c3', 'title': 'What did I miss', 'updatedAt': h - 7200000, 'brain': 'phone'},
      {'id': 'c4', 'title': 'Grocery list note', 'updatedAt': h - 86400000, 'brain': 'phone'},
      {'id': 'c5', 'title': 'Alarm for 7 am', 'updatedAt': h - 2 * 86400000, 'brain': 'phone'},
    ]);
    _chatItems['c1'] = [
      _user('t1', 'Set a timer for 10 minutes'),
      _agent('t1', {
        'type': 'stream',
        'input': 'Set a timer for 10 minutes',
        'text': 'Done. Your 10 minute timer is running.',
        'running': false,
        'steps': [
          {'label': 'Set a timer · 10:00', 'state': 'done'},
        ],
        'stats': {'rounds': 2, 'promptTokens': 812, 'reusedTokens': 790, 'outTokens': 48, 'prefillMs': 0, 'decodeMs': 2286},
      }),
      _user('t2', "Text Mom that I'm on my way"),
      _agent('t2', {
        'type': 'stream',
        'input': "Text Mom that I'm on my way",
        'text': "Here's the message. Should I send it?",
        'running': true,
        'steps': const <JsonMap>[],
        'toolCard': {
          'type': 'confirm',
          'id': 'stream-confirm:t2:0',
          'title': 'Send text to Mom',
          'lines': ["I'm on my way, see you soon."],
          'verb': 'Send',
          'target': 'Mom',
          'alwaysLabel': 'Always allow texts to Mom',
          'danger': false,
          'voiceConfirmable': true,
          'shownAtMs': h,
        },
        'toolCardShownAtMs': h,
      }),
    ];
    _chatItems['c2'] = [
      _user('t3', 'Find the rent PDF and send it to Sam'),
      _agent('t3', {
        'type': 'stream',
        'input': 'Find the rent PDF and send it to Sam',
        'text': '',
        'running': true,
        'steps': [
          {'label': 'Searched your files', 'state': 'done'},
          {'label': 'Finding Sam in your contacts', 'state': 'running'},
          {'label': 'Ask you before sending', 'state': 'todo'},
        ],
        'status': 'Running on your device, so this can take a few seconds.',
      }),
    ];
    _chatItems['c3'] = [
      _user('t4', 'What did I miss?'),
      _agent('t4', {
        'type': 'stream',
        'text': 'While you were away:\n\n- **Sam** asked if the rent is sorted.\n- Your **10:00** standup moved to 10:30.\n- 2 new emails from the bank.',
        'running': false,
        'tainted': true,
        'steps': [
          {'label': 'Read your notifications', 'state': 'done'},
        ],
        'stats': {'outTokens': 61, 'prefillMs': 900, 'decodeMs': 2900},
      }),
    ];
    _chatItems['c4'] = [
      _user('t5', 'Delete my grocery list note'),
      _agent('t5', {
        'type': 'stream',
        'text': 'This note will be deleted.',
        'running': true,
        'toolCard': {
          'type': 'confirm',
          'id': 'stream-confirm:t5:0',
          'title': 'Delete note',
          'lines': ['“Grocery list”'],
          'verb': 'Delete',
          'target': 'Grocery list',
          'danger': true,
          'shownAtMs': h,
        },
      }),
    ];
    _chatItems['c5'] = [
      _user('t6', 'Set an alarm for 7 am'),
      _agent('t6', {
        'type': 'stream',
        'text': 'Done. Your alarm is set for 7:00 tomorrow.',
        'running': false,
        'steps': [
          {'label': 'Set an alarm · 07:00', 'state': 'done'},
        ],
        'stats': {'outTokens': 22, 'prefillMs': 300, 'decodeMs': 1100},
      }),
    ];

    _models = [
      _modelRow(
        {'id': 'lfm3_1_7b', 'name': 'LFM3 1.7B', 'url': 'https://example.invalid/lfm3-1.7b-q4_0.gguf', 'sizeBytes': 1073741824, 'builtIn': true, 'minTotalRamGb': 4.0, 'maxContextTokens': 32768, 'summary': 'Example: the default. Fast and good with tools.', 'tools': true, 'architecture': 'lfm', 'parameterCount': 1700000000},
        {'state': 'Ready'},
        active: true,
        downloaded: 1073741824,
      ),
      _modelRow(
        {'id': 'qwen3_5_2b', 'name': 'Qwen3.5 2B', 'url': 'https://example.invalid/qwen3.5-2b-q4_0.gguf', 'sizeBytes': 1073741824, 'builtIn': true, 'minTotalRamGb': 4.0, 'maxContextTokens': 32768, 'summary': 'Example: a little slower, careful answers.', 'tools': true, 'architecture': 'qwen35', 'parameterCount': 2000000000},
        {'state': 'Downloading', 'percent': 39},
        downloaded: 432013312,
      ),
      _modelRow(
        {'id': 'qwen3_5_4b', 'name': 'Qwen3.5 4B', 'url': 'https://example.invalid/qwen3.5-4b-q4_0.gguf', 'sizeBytes': 2684354560, 'builtIn': true, 'minTotalRamGb': 8.0, 'maxContextTokens': 32768, 'summary': 'Example: the best answers here, needs 8 GB of memory.', 'tools': true, 'vision': false, 'architecture': 'qwen35', 'parameterCount': 4000000000},
        {'state': 'NotDownloaded'},
        maybeTooBig: true,
      ),
    ];
    _rules = [
      {'id': 1, 'request': 'Example: tell me the weather', 'time': '07:30', 'days': 'Mon,Tue,Wed,Thu,Fri', 'enabled': true, 'trigger': 'time', 'action': 'agent', 'describe': 'Example: every weekday at 7:30, tell me the weather', 'whenText': 'Weekdays at 07:30', 'nextRunMs': h + 13 * 3600000, 'lastRunMs': h - 11 * 3600000, 'lastResult': 'Done'},
      {'id': 2, 'request': 'Example: reply to Sam that I am driving', 'trigger': 'message', 'contact': 'Sam', 'app': 'WhatsApp', 'action': 'reply', 'text': "I'm driving, I'll call you back.", 'enabled': true, 'describe': 'Example: when Sam messages on WhatsApp, reply that I am driving', 'whenText': 'When Sam messages', 'actionKey': 'whatsapp.reply'},
      {'id': 3, 'request': 'Example: remind me to water the plants', 'time': '18:00', 'days': 'Sun', 'enabled': false, 'trigger': 'time', 'action': 'agent', 'describe': 'Example: every Sunday at 18:00, remind me to water the plants', 'whenText': 'Sundays at 18:00'},
    ];
    _memories = [
      {'key': 'm1', 'text': 'Example: prefers short replies', 'updatedAt': h - 86400000},
      {'key': 'm2', 'text': 'Example: Sam is my flatmate', 'updatedAt': h - 3 * 86400000},
      {'key': 'm3', 'text': 'Example: works from home on Fridays', 'updatedAt': h - 9 * 86400000},
    ];
    _allow = [
      {'key': 'sms:Mom', 'tool': 'sms.send', 'target': 'Mom', 'label': 'Texts to Mom'},
      {'key': 'tap:com.spotify:Play', 'tool': 'screen.tap', 'target': 'Spotify · Play', 'label': 'Tap Play in Spotify'},
    ];
    _perm = {
      'contacts': true,
      'calendar': false,
      'microphone': true,
      'files': true,
      'showNotifications': true,
      'readNotifications': false,
      'screenControl': false,
      'shizuku': false,
    };
    _hosted = {'url': '', 'model': '', 'hasKey': false};
    if (live) {
      _timers.add(Timer.periodic(const Duration(seconds: 1), (_) => _tickDownloads()));
    }
  }

  JsonMap _user(String turnId, String text) => {'type': 'user', 'turnId': turnId, 'text': text};
  JsonMap _agent(String turnId, JsonMap card) => {'type': 'agent', 'turnId': turnId, 'card': card};

  JsonMap _modelRow(JsonMap model, JsonMap row, {bool active = false, bool maybeTooBig = false, int downloaded = 0}) => {
        'model': model,
        'row': row,
        'active': active,
        'maybeTooBig': maybeTooBig,
        'hasToken': false,
        'memoryNeedBytes': ((model['sizeBytes'] as int) * 1.3).round(),
        'downloadedBytes': downloaded,
        'totalBytes': model['sizeBytes'],
      };

  Object? _initial(String topic, JsonMap args) => switch (topic) {
        'chat.state' => _chat,
        'chat.inputReset' => {'seq': 0},
        'chat.list' => _chats,
        'nav.openModels' => null,
        'settings' => _settings.toMap(),
        'voice.state' => const {'phase': 'Idle', 'partial': '', 'talkMode': false, 'readingAloud': false, 'bubbleConversation': false},
        'voice.levels' => const {'in': 0.0, 'out': 0.0},
        'voice.pack' => const {'state': 'Ready'},
        'voice.model' => {'id': args['id'], 'state': 'Ready'},
        'models.rows' => _models,
        'models.slot' => const {'state': 'Ready', 'backend': 'CPU', 'status': 'LFM3 1.7B on the CPU'},
        'models.loadingIds' => const <String>[],
        'models.prompt' => null,
        'models.notice' => null,
        'hf.state' => {
            'entries': _hfExampleEntries,
            'loading': false,
            'loadingMore': false,
            'query': {'text': '', 'sort': 'downloads'},
          },
        'hfToken.isSet' => false,
        'memory.list' => _memories,
        'rules.list' => _rules,
        'rules.runs' => [
            {'atMs': _now - 11 * 3600000, 'status': 'Done', 'label': 'Ran at 07:30', 'text': 'Example: 12 degrees and dry all day.', 'canSend': false},
            {'atMs': _now - 35 * 3600000, 'status': 'Waiting', 'label': 'Needs you', 'text': "Example: I'm driving, I'll call you back.", 'canSend': true},
            {'atMs': _now - 59 * 3600000, 'status': 'Failed', 'label': 'Failed', 'text': 'Example: the model was not loaded.', 'canSend': false},
          ],
        'perm.status' => _perm,
        'screen.state' => const {'enabled': false, 'connected': false},
        'app.lifecycle' => const {'resumed': true},
        _ => null,
      };

  void _openChat(String id) {
    final entry = _chats.firstWhere((c) => c['id'] == id, orElse: () => const {});
    final items = _chatItems[id] ?? [];
    String? actionable;
    var pending = false;
    for (final it in items) {
      final card = asMap(it['card']);
      if (card['toolCard'] != null) {
        actionable = str(it, 'turnId');
        pending = true;
      }
    }
    _chat = {
      'chatId': entry.isEmpty ? null : id,
      'chatBrain': entry['brain'] ?? 'phone',
      'actionableTurnId': actionable,
      'toolCardPending': pending,
      'phoneBrainNudge': false,
      'query': '',
      'attaching': false,
      'attachmentIsNew': false,
      'items': _keyed(items),
    };
    _set('chat.state', _chat);
  }

  void _pushChat() {
    _chat = {..._chat, 'items': _keyed(_chatItems[_chat['chatId']] ?? const [])};
    _set('chat.state', _chat);
  }

  /// Items as native sends them: each with `key` = `user:<turnId>` / `agent:<turnId>`.
  static List<JsonMap> _keyed(List<JsonMap> items) =>
      [for (final it in items) {...it, 'key': '${it['type']}:${it['turnId']}'}];

  /// Replaces the open chat's items (for previews of one state).
  void showChat(String id) => _openChat(id);

  /// Sets an attachment on the composer (FileAttached preview).
  void attachExample() {
    _chat = {
      ..._chat,
      'attachment': {'name': 'rent-december.pdf', 'kind': 'PDF', 'pages': 2, 'label': 'PDF · 2 pages'},
      'attachmentIsNew': true,
    };
    _set('chat.state', _chat);
  }

  /// Opens an empty new chat.
  void clearChat() {
    _chat = {'chatId': null, 'chatBrain': 'phone', 'query': '', 'items': const <JsonMap>[]};
    _set('chat.state', _chat);
  }

  void setVoice(JsonMap state) => _set('voice.state', state);
  void setMemories(List<JsonMap> list) {
    _memories = list;
    _set('memory.list', _memories);
  }

  void _tickDownloads() {
    var changed = false;
    _models = [
      for (final r in _models)
        if (asMap(r['row'])['state'] == 'Downloading')
          () {
            changed = true;
            final total = r['totalBytes'] as int;
            final next = ((r['downloadedBytes'] as int) + 24 * 1024 * 1024).clamp(0, total);
            final pct = (next * 100 / total).floor();
            return {
              ...r,
              'downloadedBytes': next,
              'row': next >= total ? {'state': 'Ready'} : {'state': 'Downloading', 'percent': pct},
            };
          }()
        else
          r,
    ];
    if (changed) _set('models.rows', _models);
  }

  // ------------------------------------------------------------ NovaHost

  @override
  Stream<Object?> watchTopic(String topic, [JsonMap args = const {}]) => _t(topic, args).stream;

  @override
  Future<Object?> invoke(String method, [JsonMap args = const {}]) async {
    calls.add((method, args));
    final handled = _modelsInvoke(method, args);
    if (!identical(handled, _notHandled)) return handled;
    switch (method) {
      case 'app.bootstrap':
        return {
          'onboardingDone': _settings.onboardingDone,
          'settings': _settings.toMap(),
          'platform': 'android',
          'sdk': 35,
          'totalRamBytes': 12 * 1024 * 1024 * 1024,
          'appVersion': '0.1.0 (Example data)',
        };
      case 'app.startupCheck':
        return {'missingRuntime': <String>[], 'showScreenControlPrompt': false};
      case 'app.requestStartupPermissions':
        return {'granted': <String, bool>{}};
      case 'app.licenses':
        return [
          {'name': 'Plus Jakarta Sans', 'license': 'OFL-1.1', 'text': 'SIL Open Font License 1.1'},
          {'name': 'Geist Mono', 'license': 'OFL-1.1', 'text': 'SIL Open Font License 1.1'},
          {'name': 'llama.cpp', 'license': 'MIT', 'text': 'MIT License'},
        ];
      case 'app.finishOnboarding':
        _settings = NovaSettings.fromMap({..._settings.toMap(), 'onboardingDone': true});
        _set('settings', _settings.toMap());
        return null;
      case 'settings.get':
        return _settings.toMap();
      case 'settings.set':
        _settings = NovaSettings.fromMap({..._settings.toMap(), str(args, 'key'): args['value']});
        _set('settings', _settings.toMap());
        return null;
      case 'settings.dismissTalkHint':
        _settings = NovaSettings.fromMap({..._settings.toMap(), 'talkHintShown': true});
        _set('settings', _settings.toMap());
        return null;
      case 'chat.setQuery':
        _chat = {..._chat, 'query': str(args, 'text')};
        _set('chat.state', _chat);
        return null;
      case 'chat.submit':
        return {'turnId': _submit(strOrNull(args, 'text') ?? str(_chat, 'query'))};
      case 'chat.stop':
      case 'chat.cancelCard':
        _finishTurn(str(args, 'turnId'), text: 'Stopped. Nothing was sent.', stopped: true);
        return null;
      case 'chat.confirm':
        final turnId = str(args, 'turnId');
        final card = _toolCard(turnId);
        if (card == null) return {'accepted': false, 'reason': 'NOT_ACTIONABLE'};
        if (card['id'] != args['cardId']) return {'accepted': false, 'reason': 'STALE_CARD'};
        final saved = args['choice'] == 'always' && card['alwaysLabel'] != null;
        if (saved) {
          _allow.add({'key': 'k${_seq++}', 'tool': 'example', 'target': str(card, 'target'), 'label': str(card, 'alwaysLabel')});
        }
        _finishTurn(turnId, text: card['danger'] == true ? 'Deleted.' : 'Sent.', doneStep: str(card, 'title'));
        return {'accepted': true, if (saved) 'saved': true};
      case 'chat.new':
        clearChat();
        return null;
      case 'chat.open':
        _openChat(str(args, 'chatId'));
        return null;
      case 'chat.delete':
        final id = strOrNull(args, 'chatId') ?? strOrNull(_chat, 'chatId');
        _chats.removeWhere((c) => c['id'] == id);
        _chatItems.remove(id);
        _set('chat.list', List.of(_chats));
        if (_chat['chatId'] == id) clearChat();
        return null;
      case 'chat.search':
        final q = str(args, 'q').toLowerCase();
        return [for (final c in _chats) if (str(c, 'title').toLowerCase().contains(q)) c];
      case 'chat.setBrain':
        _chat = {..._chat, 'chatBrain': str(args, 'brain', 'phone')};
        _set('chat.state', _chat);
        return null;
      case 'allowList.list':
        return _allow;
      case 'allowList.remove':
        _allow.removeWhere((a) => a['key'] == args['key']);
        return null;
      case 'attach.pick':
        attachExample();
        return {'picked': true};
      case 'attach.remove':
        _chat = {..._chat, 'attachment': null, 'attachmentIsNew': false};
        _set('chat.state', _chat);
        return null;
      case 'files.open':
      case 'files.share':
        return {'ok': true};
      case 'files.thumbnail':
        return {'status': 'invalid'};
      case 'voice.tapMic':
        return {'needsSetup': false};
      case 'voice.startTalkMode':
        _set('voice.state', {'phase': 'Listening', 'partial': '', 'talkMode': true});
        return null;
      case 'voice.endTalkMode':
      case 'voice.stop':
        _set('voice.state', {'phase': 'Idle', 'partial': '', 'talkMode': false});
        return null;
      case 'voice.voices':
        return {'count': 10};
      case 'voice.setWakeWord':
        return {'ok': false, 'needs': 'download'};
      case 'models.use':
        _models = [for (final r in _models) {...r, 'active': asMap(r['model'])['id'] == args['id']}];
        _set('models.rows', _models);
        return null;
      case 'models.download':
        _models = [
          for (final r in _models)
            if (asMap(r['model'])['id'] == args['id']) {...r, 'row': {'state': 'Downloading', 'percent': 0}} else r,
        ];
        _set('models.rows', _models);
        return null;
      case 'models.cancel':
      case 'models.delete':
        _models = [
          for (final r in _models)
            if (asMap(r['model'])['id'] == args['id']) {...r, 'downloadedBytes': 0, 'row': {'state': 'NotDownloaded'}} else r,
        ];
        _set('models.rows', _models);
        return null;
      case 'models.add':
        final url = str(args, 'url');
        if (!url.startsWith('https://') || !url.endsWith('.gguf')) return {'invalid': 'That link is not a .gguf file. Check it and try again.'};
        final m = {'id': 'custom${_seq++}', 'name': strOrNull(args, 'name') ?? url.split('/').last, 'url': url, 'builtIn': false, 'sizeBytes': args['sizeBytes']};
        _models = [..._models, _modelRow({...m, 'sizeBytes': args['sizeBytes'] ?? 0}, {'state': 'NotDownloaded'})];
        _set('models.rows', _models);
        return {'added': m};
      case 'models.remove':
        _models = [for (final r in _models) if (asMap(r['model'])['id'] != args['id']) r];
        _set('models.rows', _models);
        return null;
      case 'models.options.get':
        return {'contextTokens': 4096, 'cpu': true, 'temperature': 0.7, 'thinkingTokens': 0, 'min': 1024, 'max': 32768};
      case 'models.memoryCheck':
        final ctx = integer(args, 'contextTokens');
        return {'fits': ctx <= 16384, 'needBytes': 1400000000 + ctx * 60000, 'likelyTooBig': ctx > 16384, 'belowMinRam': false};
      case 'hf.lookupRepo':
      case 'hf.fetchFileInfo':
        return null;
      case 'hfToken.set':
        _set('hfToken.isSet', args['token'] != null);
        return null;
      case 'hosted.get':
        return _hosted;
      case 'hosted.save':
        _hosted = {'url': str(args, 'url'), 'model': str(args, 'model'), 'hasKey': args['apiKey'] != null || _hosted['hasKey'] == true};
        return null;
      case 'hosted.remove':
        _hosted = {'url': '', 'model': '', 'hasKey': false};
        return null;
      case 'memory.forget':
        _memories = [for (final m in _memories) if (m['key'] != args['key']) m];
        _set('memory.list', _memories);
        return null;
      case 'memory.add':
        _memories = [{'key': 'm${_seq++}', 'text': str(args, 'text'), 'updatedAt': _now}, ..._memories];
        _set('memory.list', _memories);
        return null;
      case 'skills.list':
        return [
          {'id': 'messages', 'name': 'Messages', 'description': 'Example: read, draft and send texts and WhatsApp messages.', 'tools': ['sms.send', 'whatsapp.send', 'whatsapp.reply']},
          {'id': 'clock', 'name': 'Clock', 'description': 'Example: alarms and timers.', 'tools': ['alarm.set', 'timer.set']},
          {'id': 'files', 'name': 'Files', 'description': 'Example: find, read and share files on this device.', 'tools': ['files.search', 'files.read']},
        ];
      case 'contacts.names':
        return ['Mom', 'Sam', 'Priya', 'Alex'];
      case 'rules.get':
        return _rules.firstWhere((r) => r['id'] == args['id'], orElse: () => const {});
      case 'rules.check':
        return {'task': {...args, 'describe': 'Example: ${str(args, 'request')}', 'whenText': str(args, 'time')}};
      case 'rules.add':
        final id = _seq++;
        _rules = [..._rules, {...args, 'id': id}];
        _set('rules.list', _rules);
        return {'id': id};
      case 'rules.update':
        _rules = [for (final r in _rules) if (r['id'] == args['id']) {...r, ...args} else r];
        _set('rules.list', _rules);
        return null;
      case 'rules.setEnabled':
        _rules = [for (final r in _rules) if (r['id'] == args['id']) {...r, 'enabled': args['enabled']} else r];
        _set('rules.list', _rules);
        return null;
      case 'rules.delete':
        _rules = [for (final r in _rules) if (r['id'] != args['id']) r];
        _set('rules.list', _rules);
        return null;
      case 'rules.sendWaiting':
        return {'result': 'sent'};
      case 'rules.suggested':
        return [
          {'title': 'Morning weather', 'description': 'Example: the weather every weekday at 07:30', 'request': 'Tell me the weather', 'time': '07:30', 'days': 'Mon,Tue,Wed,Thu,Fri'},
          {'title': 'Evening summary', 'description': 'Example: what you missed, every evening at 19:00', 'request': 'What did I miss today?', 'time': '19:00', 'days': 'Mon,Tue,Wed,Thu,Fri,Sat,Sun'},
        ];
      case 'perm.status':
        return _perm;
      case 'perm.request':
        return {'granted': false, 'openedSettings': true};
      case 'activity.list':
        return [
          {'atMs': _now - 60000, 'kind': 'tool', 'title': 'Set a timer · 10:00', 'result': 'Done', 'chatId': 'c1'},
          {'atMs': _now - 3600000, 'kind': 'turn', 'title': 'Rent PDF for Sam', 'result': 'Waiting', 'chatId': 'c2'},
          {'atMs': _now - 11 * 3600000, 'kind': 'rule', 'title': 'Example: tell me the weather', 'result': 'Done', 'ruleId': 1, 'text': 'Example: 12 degrees and dry all day.'},
          {'atMs': _now - 30 * 3600000, 'kind': 'tool', 'title': 'Tap Sign in in Example Bank', 'result': 'Stopped'},
        ];
      case 'screen.state':
        return _get('screen.state');
      default:
        return null;
    }
  }

  // ------------------------------------------------------------ models, Hugging Face, hosted (flow 7)

  static const _notHandled = Object();
  final Map<String, JsonMap> _options = {};

  static final List<JsonMap> _hfExampleEntries = [
    {
      'id': 'LiquidAI/LFM3-1.7B-GGUF', 'name': 'LFM3 1.7B (Example)', 'author': 'LiquidAI', 'downloads': 48210, 'likes': 312,
      'fileName': 'LFM3-1.7B-Q4_0.gguf', 'downloadUrl': 'https://example.invalid/LiquidAI/LFM3-1.7B-GGUF/LFM3-1.7B-Q4_0.gguf',
      'files': ['LFM3-1.7B-Q4_0.gguf', 'LFM3-1.7B-Q8_0.gguf'], 'defaultFileName': 'LFM3-1.7B-Q4_0.gguf',
      'fileSizes': {'LFM3-1.7B-Q4_0.gguf': 1073741824, 'LFM3-1.7B-Q8_0.gguf': 1932735283}, 'sizeBytes': 1073741824,
      'tools': true, 'contextWindow': 32768,
    },
    {
      'id': 'Qwen/Qwen3.5-2B-GGUF', 'name': 'Qwen3.5 2B (Example)', 'author': 'Qwen', 'downloads': 91544, 'likes': 860,
      'fileName': 'Qwen3.5-2B-Q4_0.gguf', 'downloadUrl': 'https://example.invalid/Qwen/Qwen3.5-2B-GGUF/Qwen3.5-2B-Q4_0.gguf',
      'files': ['Qwen3.5-2B-Q4_0.gguf', 'Qwen3.5-2B-Q4_K_M.gguf'], 'defaultFileName': 'Qwen3.5-2B-Q4_0.gguf',
      'fileSizes': {'Qwen3.5-2B-Q4_0.gguf': 1288490189}, 'sizeBytes': 1288490189, 'tools': true, 'contextWindow': 32768,
    },
  ];

  /// Example model rows (previews of flow 7). [model] and [row] use the
  /// `models.rows` wire shapes.
  static JsonMap exampleModelRow(JsonMap model, JsonMap row, {bool active = false, bool maybeTooBig = false, int downloaded = 0, bool hasToken = false}) =>
      {..._staticRow(model, row, active: active, maybeTooBig: maybeTooBig, downloaded: downloaded), 'hasToken': hasToken};

  static JsonMap _staticRow(JsonMap model, JsonMap row, {bool active = false, bool maybeTooBig = false, int downloaded = 0}) => {
        'model': model,
        'row': row,
        'active': active,
        'maybeTooBig': maybeTooBig,
        'hasToken': false,
        'memoryNeedBytes': (((model['sizeBytes'] as int?) ?? 0) * 1.3).round(),
        'downloadedBytes': downloaded,
        'totalBytes': model['sizeBytes'] ?? 0,
      };

  /// Replaces `models.rows`.
  void setModelRows(List<JsonMap> rows) {
    _models = rows;
    _set('models.rows', _models);
  }

  void setModelSlot(JsonMap slot) => _set('models.slot', slot);
  void setModelPrompt(JsonMap? prompt) => _set('models.prompt', prompt);
  void setModelNotice(String? notice) => _set('models.notice', notice);
  void setHfTokenSet(bool isSet) => _set('hfToken.isSet', isSet);

  /// Sets what `hosted.get` returns.
  void setHosted(JsonMap hosted) => _hosted = hosted;

  /// Sets a raw settings field (keys the typed [NovaSettings] doesn't name).
  void setSettingRaw(String key, Object? value) {
    _settings = NovaSettings.fromMap({..._settings.toMap(), key: value});
    _set('settings', _settings.toMap());
  }

  JsonMap? _rowOf(Object? id) {
    for (final r in _models) {
      if (asMap(r['model'])['id'] == id) return r;
    }
    return null;
  }

  void _startDownload(Object? id) {
    _models = [
      for (final r in _models)
        if (asMap(r['model'])['id'] == id) {...r, 'row': {'state': 'Downloading', 'percent': 0}} else r,
    ];
    _set('models.rows', _models);
  }

  Object? _modelsInvoke(String method, JsonMap args) {
    switch (method) {
      case 'models.download':
        final r = _rowOf(args['id']);
        if (r != null && r['maybeTooBig'] == true) {
          _set('models.prompt', {'kind': 'MaybeTooBig', 'id': args['id']});
          return null;
        }
        _startDownload(args['id']);
        return null;
      case 'models.confirmPrompt':
        final p = asMap(_get('models.prompt'));
        _set('models.prompt', null);
        if (p['kind'] == 'MaybeTooBig' || p['kind'] == 'MeteredWarning') _startDownload(p['id']);
        return null;
      case 'models.dismissPrompt':
        _set('models.prompt', null);
        return null;
      case 'models.remove':
        final r = _rowOf(args['id']);
        if (r != null && asMap(r['model'])['builtIn'] != true) _set('models.prompt', {'kind': 'ConfirmRemove', 'id': args['id']});
        return null;
      case 'models.confirmRemove':
        final p = asMap(_get('models.prompt'));
        _set('models.prompt', null);
        if (p['kind'] == 'ConfirmRemove') {
          _models = [for (final r in _models) if (asMap(r['model'])['id'] != p['id']) r];
          _set('models.rows', _models);
        }
        return null;
      case 'models.edit':
        _models = [
          for (final r in _models)
            if (asMap(r['model'])['id'] == args['id'])
              {
                ...r,
                'model': {...asMap(r['model']), 'name': args['name']},
                'hasToken': switch (asMap(args['token'])) { final t when t['clear'] == true => false, final t when t['set'] != null => true, _ => r['hasToken'] },
              }
            else
              r,
        ];
        _set('models.rows', _models);
        return null;
      case 'models.load':
        _models = [for (final r in _models) {...r, 'active': asMap(r['model'])['id'] == args['id']}];
        _set('models.rows', _models);
        final name = str(asMap(_rowOf(args['id'])?['model']), 'name');
        _set('models.slot', {'state': 'Ready', 'backend': 'CPU', 'status': '$name on the CPU'});
        return null;
      case 'models.options.get':
        return _options[str(args, 'id')] ?? {'contextTokens': 4096, 'cpu': true, 'temperature': 0.7, 'thinkingTokens': 0, 'min': 1024, 'max': 32768};
      case 'models.options.set':
        _options[str(args, 'id')] = {...args, 'min': 1024, 'max': 32768}..remove('id');
        return null;
      case 'hf.ensureLoaded':
      case 'hf.refresh':
      case 'hf.loadMore':
        return null;
      case 'hf.search':
        final q = str(args, 'text').toLowerCase();
        _set('hf.state', {
          'entries': [for (final e in _hfExampleEntries) if (q.isEmpty || '${e['id']} ${e['name']}'.toLowerCase().contains(q)) e],
          'loading': false,
          'loadingMore': false,
          'query': {'text': str(args, 'text'), 'sort': str(args, 'sort', 'Trending'), 'recommendedOnly': args['recommendedOnly'] == true},
        });
        return null;
      case 'hf.chooseFile':
        final st = asMap(_get('hf.state'));
        _set('hf.state', {
          ...st,
          'entries': [
            for (final e in asList(st['entries']).map(asMap))
              if (e['id'] == args['id']) {...e, 'fileName': args['fileName'], 'sizeBytes': asMap(e['fileSizes'])[args['fileName']]} else e,
          ],
        });
        return null;
      case 'hf.prefetchFileInfo':
        return null;
      default:
        return _notHandled;
    }
  }

  JsonMap? _toolCard(String turnId) {
    for (final it in _chatItems[_chat['chatId']] ?? const <JsonMap>[]) {
      if (it['type'] == 'agent' && it['turnId'] == turnId) {
        final c = asMap(it['card'])['toolCard'];
        return c == null ? null : asMap(c);
      }
    }
    return null;
  }

  void _updateAgent(String turnId, JsonMap Function(JsonMap card) f) {
    final items = _chatItems[_chat['chatId']];
    if (items == null) return;
    for (var i = 0; i < items.length; i++) {
      if (items[i]['type'] == 'agent' && items[i]['turnId'] == turnId) {
        items[i] = {...items[i], 'card': f(asMap(items[i]['card']))};
      }
    }
    _pushChat();
  }

  void _finishTurn(String turnId, {required String text, bool stopped = false, String? doneStep}) {
    _updateAgent(turnId, (c) => {
          ...c,
          'running': false,
          'toolCard': null,
          'text': text,
          'steps': [
            for (final s in asList(c['steps'])) {...asMap(s), 'state': stopped && asMap(s)['state'] != 'done' ? 'todo' : 'done'},
            if (doneStep != null) {'label': doneStep, 'state': 'done'},
          ],
        });
    _chat = {..._chat, 'toolCardPending': false, 'actionableTurnId': null};
    _pushChat();
  }

  String _submit(String text) {
    final turnId = 't${_seq++}';
    var id = strOrNull(_chat, 'chatId');
    if (id == null) {
      id = 'c${_seq++}';
      final title = text.length > 32 ? '${text.substring(0, 32)}…' : text;
      _chats.insert(0, {'id': id, 'title': title, 'updatedAt': _now, 'brain': 'phone'});
      _chatItems[id] = [];
      _chat = {..._chat, 'chatId': id};
      _set('chat.list', List.of(_chats));
    }
    _chatItems[id]!.addAll([
      _user(turnId, text),
      _agent(turnId, {
        'type': 'stream',
        'input': text,
        'text': '',
        'running': true,
        'steps': [
          {'label': 'Reading your request', 'state': 'running'},
        ],
        'status': 'Running on your device, so this can take a few seconds.',
      }),
    ]);
    _chat = {..._chat, 'query': ''};
    _pushChat();
    _set('chat.inputReset', {'seq': _seq++});

    const reply = 'This is an example reply from the in-memory host. On a phone, '
        'NovaAgent answers here with the model on the device.';
    final stats = {'rounds': 1, 'promptTokens': 640, 'reusedTokens': 600, 'outTokens': 24, 'prefillMs': 400, 'decodeMs': 1150};
    if (!live) {
      _updateAgent(turnId, (c) => {...c, 'running': false, 'status': null, 'text': reply, 'steps': const [], 'stats': stats});
      return turnId;
    }
    final words = reply.split(' ');
    var n = 0;
    _timers.add(Timer(const Duration(milliseconds: 700), () {
      _updateAgent(turnId, (c) => {...c, 'steps': const [], 'status': null});
      late Timer t;
      t = Timer.periodic(const Duration(milliseconds: 60), (_) {
        n++;
        final done = n >= words.length;
        _updateAgent(turnId, (c) => {
              ...c,
              'text': words.take(n).join(' '),
              'running': !done,
              if (done) 'stats': stats,
            });
        if (done) t.cancel();
      });
      _timers.add(t);
    }));
    return turnId;
  }

  @override
  void dispose() {
    for (final t in _timers) {
      t.cancel();
    }
    for (final t in _topics.values) {
      t.close();
    }
  }
}

/// A topic that replays its latest value to every new listener.
class _Topic {
  _Topic(this.value);
  Object? value;
  final _c = StreamController<Object?>.broadcast(sync: true);

  void set(Object? v) {
    value = v;
    _c.add(v);
  }

  Stream<Object?> get stream => Stream.multi((m) {
        // Like a StateFlow, but a null value is not replayed (one-shot
        // topics such as nav.openModels start empty).
        if (value != null) m.add(value);
        final sub = _c.stream.listen(m.add, onError: m.addError, onDone: m.close);
        m.onCancel = sub.cancel;
      });

  void close() => _c.close();
}
