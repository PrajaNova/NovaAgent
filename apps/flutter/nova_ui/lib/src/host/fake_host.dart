import 'dart:async';

import 'package:flutter/services.dart' show PlatformException;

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
  String? _chatSkillId;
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
  late Map<int, List<JsonMap>> _runs;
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
          {'label': 'Found rent-december.pdf', 'state': 'done'},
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
        'text': 'Three things since 2 pm. One message is waiting on you.',
        'digest': [
          {
            'kind': 'messages',
            'title': 'Messages',
            'items': [
              {'title': 'Sam', 'text': 'Are we still on for 6?', 'replyTo': 'Sam'},
              {'title': 'Mom', 'text': 'Call me when you are free', 'replyTo': 'Mom'},
            ],
          },
          {
            'kind': 'calendar',
            'title': 'Calendar',
            'items': [
              {'title': 'Dentist', 'text': 'Tomorrow at 9:30'},
            ],
          },
        ],
        'running': false,
        'tainted': true,
        'steps': [
          {'label': 'Read your notifications', 'state': 'done'},
        ],
      }),
    ];
    _chatItems['c4'] = [
      _user('t5', 'Delete my grocery list note'),
      _agent('t5', {
        'type': 'stream',
        'text': 'Found it. Delete this note?',
        'running': true,
        'toolCard': {
          'type': 'confirm',
          'id': 'stream-confirm:t5:0',
          'title': 'Delete note',
          'lines': ['Grocery list', 'Milk, eggs, rice, coffee'],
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
    // Rules and runs follow the canvas (flow 5); `describe` says Example.
    int at(int daysBack, int hour) => DateTime(2026, 12, 24 - daysBack, hour).millisecondsSinceEpoch;
    _rules = [
      {'id': 1, 'name': 'Morning briefing', 'request': 'Morning briefing', 'time': '07:00', 'days': 'weekdays', 'enabled': true, 'trigger': 'time', 'action': 'agent', 'deliver': 'notify', 'mode': 'auto', 'describe': 'Example: Weekdays at 07:00 · Agent: Morning briefing → notification', 'whenText': 'Weekdays at 07:00', 'nextRunMs': at(-1, 7), 'lastRunMs': at(0, 7), 'lastResult': 'notified'},
      {'id': 2, 'name': 'Goodnight text to Mom', 'request': '', 'time': '22:00', 'days': 'daily', 'enabled': true, 'trigger': 'time', 'contact': 'Mom', 'app': 'whatsapp', 'action': 'send_text', 'text': 'Goodnight Mom', 'deliver': 'notify', 'mode': 'auto', 'describe': 'Example: Every day at 22:00 · WhatsApp Mom: "Goodnight Mom"', 'whenText': 'Every day at 22:00', 'actionKey': 'whatsapp.send:Mom', 'nextRunMs': at(0, 22), 'lastRunMs': at(1, 22), 'lastResult': 'sent'},
      {'id': 3, 'name': 'Reply while I sleep', 'request': '', 'enabled': false, 'trigger': 'message', 'contact': 'Mom', 'app': 'whatsapp', 'windowFrom': '22:00', 'windowTo': '08:00', 'action': 'write_reply', 'note': "Example: I'm asleep, I'll call in the morning", 'deliver': 'notify', 'mode': 'auto', 'describe': "Example: When Mom messages on WhatsApp (22:00–08:00) · Write a reply", 'whenText': '', 'actionKey': 'whatsapp.reply:Mom'},
    ];
    // Oldest first, as native sends them.
    _runs = {
      1: [
        for (final d in [3, 2, 1, 0]) {'atMs': at(d, 7), 'status': 'Done', 'label': 'Completed', 'text': 'Briefing read out', 'canSend': false},
      ],
      2: [
        {'atMs': at(4, 22), 'status': 'Failed', 'label': 'Failed', 'text': 'WhatsApp wasn’t set up for screen control. Fix it in Phone controls.', 'canSend': false},
        {'atMs': at(3, 22), 'status': 'Done', 'label': 'Sent', 'text': '“Goodnight Mom”', 'canSend': false},
        {'atMs': at(1, 22), 'status': 'Done', 'label': 'Sent', 'text': '“Goodnight Mom”', 'canSend': false},
      ],
      3: [],
    };
    // Example memories (the Memory board's sample list).
    _memories = [
      {'key': 'm1', 'text': 'Prefers short replies', 'updatedAt': h - 86400000},
      {'key': 'm2', 'text': 'Calls their mother “Mom”', 'updatedAt': h - 3 * 86400000},
      {'key': 'm3', 'text': 'Wakes up at 7 on weekdays', 'updatedAt': h - 5 * 86400000},
      {'key': 'm4', 'text': 'Uses metric units', 'updatedAt': h - 9 * 86400000},
    ];
    _allow = [
      {'key': 'sms:Mom', 'tool': 'sms.send', 'target': 'Mom', 'label': 'Text to Mom'},
      {'key': 'whatsapp.reply:Sam', 'tool': 'whatsapp.reply', 'target': 'Sam', 'label': 'Reply on WhatsApp'},
      {'key': 'tap:social:Post', 'tool': 'screen.tap', 'target': 'a social app', 'label': 'Tap Post'},
    ];
    _perm = {
      'contacts': true,
      'calendar': false,
      'microphone': true,
      'files': true,
      'showNotifications': true,
      'readNotifications': true,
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
        // The wake word model is optional and not downloaded in the example.
        'voice.model' => {'id': args['id'], 'state': args['id'] == 'KWS_EN' ? 'Missing' : 'Ready'},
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
        'rules.runs' => _runs[args['id']] ?? const <JsonMap>[],
        'perm.status' => _perm,
        'screen.state' => const {'enabled': false, 'connected': false},
        'app.lifecycle' => const {'resumed': true},
        _ => null,
      };

  static const List<JsonMap> _allSkills = [
    // Picked skills (spec sections 1 and 6).
    {
      'id': 'plan_a_trip',
      'name': 'Plan a trip',
      'description': 'A day out or a whole trip, planned day by day around what you like, researched for you.',
      'tools': ['web', 'notes', 'clock'],
      'pickable': true,
      'hint': 'Where to, which dates, and what do you enjoy?',
    },
    {
      'id': 'rewrite',
      'name': 'Rewrite',
      'description': 'Fix and rewrite your text: clearer, shorter, more formal or friendlier.',
      'tools': <String>[],
      'pickable': true,
      'hint': 'Paste text, and say how: shorter, formal, friendly…',
    },
    {
      'id': 'draft_reply',
      'name': 'Draft a reply',
      'description': 'Write a reply to a message or email in your voice. Sending always asks first.',
      'tools': ['message', 'whatsapp', 'send_email', 'notifications'],
      'pickable': true,
      'hint': 'Paste the message, or say who to reply to…',
    },
    {
      'id': 'summarize',
      'name': 'Summarize',
      'description': 'Short points from pasted text, a file, a web page or your notifications.',
      'tools': ['files', 'web', 'notifications'],
      'pickable': true,
      'hint': 'Paste text, a link, or name a file…',
    },
    {
      'id': 'explain_simply',
      'name': 'Explain simply',
      'description': 'Explain any topic in plain words, with one everyday example.',
      'tools': ['web'],
      'pickable': true,
      'hint': 'What should I explain?',
    },
    {
      'id': 'brainstorm',
      'name': 'Brainstorm',
      'description': '5 to 10 different ideas for anything, one line each.',
      'tools': <String>[],
      'pickable': true,
      'hint': 'Ideas for what?',
    },
    {
      'id': 'quiz_me',
      'name': 'Quiz me',
      'description': 'Quiz yourself on any topic, one question at a time, with a score.',
      'tools': <String>[],
      'pickable': true,
      'hint': 'What topic? Easy, medium or hard?',
    },
    {
      'id': 'decide',
      'name': 'Decide',
      'description': 'Weigh your options with pros and cons, then get a clear recommendation.',
      'tools': <String>[],
      'pickable': true,
      'hint': 'What are you deciding between?',
    },
    // Example found skills; the first five follow the canvas.
    {'id': 'morning', 'name': 'Morning briefing', 'description': 'Weather, calendar and what you missed', 'tools': ['weather.get', 'calendar.read', 'notifications.read']},
    {'id': 'bedtime', 'name': 'Bedtime', 'description': 'Alarm, quiet volume and a goodnight message', 'tools': ['alarm.set', 'volume.set', 'sms.send']},
    {'id': 'find_file', 'name': 'Find my file', 'description': "Search files by what's in them", 'tools': ['files.search', 'files.read']},
    {'id': 'summarize_content', 'name': 'Summarize content', 'description': 'Pages, files and long messages', 'tools': ['files.read', 'web.fetch']},
    {'id': 'whatsapp', 'name': 'WhatsApp', 'description': 'Read, summarize and reply', 'tools': ['whatsapp.read', 'whatsapp.reply']},
    {'id': 'timer', 'name': 'Timers', 'description': 'Example: start, check and stop timers', 'tools': ['timer.set', 'timer.cancel']},
    {'id': 'alarms', 'name': 'Alarms', 'description': 'Example: set and list alarms', 'tools': ['alarm.set', 'alarm.list']},
    {'id': 'reminders', 'name': 'Reminders', 'description': 'Example: remind me later today', 'tools': ['reminder.add', 'calendar.add']},
    {'id': 'calendar', 'name': 'My day', 'description': "Example: what's on my calendar", 'tools': ['calendar.read']},
    {'id': 'texts', 'name': 'Texts', 'description': 'Example: read and send SMS', 'tools': ['sms.read', 'sms.send']},
    {'id': 'contacts', 'name': 'Call someone', 'description': 'Example: find a contact and call', 'tools': ['contacts.find', 'call.start']},
    {'id': 'missed', 'name': 'What did I miss', 'description': 'Example: recent notifications in one list', 'tools': ['notifications.read']},
    {'id': 'notes', 'name': 'Notes', 'description': 'Example: save, find and delete notes', 'tools': ['notes.add', 'notes.search', 'notes.delete']},
    {'id': 'pdf', 'name': 'Make a PDF', 'description': 'Example: turn text into a PDF file', 'tools': ['files.write', 'pdf.make']},
    {'id': 'torch', 'name': 'Torch', 'description': 'Example: turn the torch on or off', 'tools': ['torch.set']},
    {'id': 'brightness', 'name': 'Brightness', 'description': 'Example: brighter or dimmer screen', 'tools': ['brightness.set']},
    {'id': 'volume', 'name': 'Volume', 'description': 'Example: media and alarm volume', 'tools': ['volume.set']},
    {'id': 'dnd', 'name': 'Do not disturb', 'description': 'Example: quiet the phone for a while', 'tools': ['dnd.set']},
    {'id': 'open_app', 'name': 'Open an app', 'description': 'Example: open any installed app', 'tools': ['app.open']},
    {'id': 'screen', 'name': 'Use another app', 'description': 'Example: tap and type in the app in front', 'tools': ['screen.read', 'screen.tap', 'screen.type']},
  ];

  JsonMap? _skillPayload(String? id) {
    if (id == null) return null;
    for (final s in _allSkills) {
      if (s['id'] == id && s['pickable'] == true) {
        return {'id': s['id'], 'name': s['name'], 'hint': s['hint']};
      }
    }
    return null;
  }

  void _openChat(String id) {
    final entry = _chats.firstWhere((c) => c['id'] == id, orElse: () => const {});
    final items = _chatItems[id] ?? [];
    _chatSkillId = strOrNull(entry, 'skill');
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
      'skill': _skillPayload(_chatSkillId),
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

  /// Route arguments for previews of a route opened without them (flow 5:
  /// the rule id for RuleHistory, a draft NovaTask for RuleEditor).
  Object? previewArguments;

  /// `contacts.names` throws `needsPermission` until `perm.request contacts`.
  bool contactsNeedPermission = false;

  /// What `rules.exactAlarms` returns.
  bool exactAlarmsAllowed = true;

  /// Replaces the rules (e.g. `[]` for the empty Scheduled screen).
  void setRules(List<JsonMap> rules) {
    _rules = rules;
    _set('rules.list', _rules);
  }

  /// Replaces one rule's runs (oldest first).
  void setRuleRuns(int id, List<JsonMap> runs) {
    _runs[id] = runs;
    _set('rules.runs', runs, {'id': id});
  }

  /// A subset of the Rust rule check (nova-brain rules.rs): one question
  /// when something is missing, else the task.
  JsonMap _checkRule(JsonMap a) {
    String s(String k) => '${a[k] ?? ''}'.trim();
    final timed = s('trigger') != 'message';
    final action = s('action').isEmpty ? 'agent' : s('action');
    String? ask;
    if (timed && s('time').isEmpty) ask = 'What time?';
    if (!timed && s('contact').isEmpty) ask = 'Whose messages should start it?';
    if (ask == null && (s('windowFrom').isEmpty != s('windowTo').isEmpty)) ask = 'From what time to what time?';
    ask ??= switch (action) {
        'send_text' when s('text').isEmpty => 'What should I send?',
        'send_text' when timed && s('contact').isEmpty => 'Who should I send it to?',
        'write_reply' when timed => 'I can only write a reply when someone messages.',
        'write_reply' when s('note').isEmpty => 'What should the reply say?',
        'agent' when s('request').isEmpty => 'What should I do each time?',
        _ => null,
      };
    if (ask != null) return {'ask': ask};
    final deliver = s('deliver').isEmpty ? 'notify' : s('deliver');
    final sends = action != 'agent' || deliver != 'notify';
    return {
      'task': {
        ...a,
        'id': 0,
        'app': 'whatsapp',
        'action': action,
        'deliver': deliver,
        'days': timed ? (s('days').isEmpty ? 'daily' : s('days')) : '',
        'time': timed ? s('time') : '',
        'mode': s('mode') == 'ask_me' ? 'ask_me' : 'auto',
        'describe': 'Example: a checked rule',
        'actionKey': sends ? 'whatsapp.send:${action == 'agent' ? deliver : s('contact')}' : null,
      },
    };
  }

  /// Replaces the open chat's items (for previews of one state).
  void showChat(String id) => _openChat(id);

  /// Renames an example chat in memory (for previews whose board uses a
  /// different title).
  void setChatTitle(String id, String title) {
    for (var i = 0; i < _chats.length; i++) {
      if (_chats[i]['id'] == id) _chats[i] = {..._chats[i], 'title': title};
    }
    _set('chat.list', List.of(_chats));
  }

  /// Sets an attachment on the composer (FileAttached preview).
  void attachExample() {
    _chat = {
      ..._chat,
      'attachment': {'name': 'rent-december.pdf', 'kind': 'PDF', 'pages': 2, 'label': 'PDF · 2 pages'},
      'attachmentIsNew': true,
    };
    _set('chat.state', _chat);
  }

  /// A new chat with a PDF attached and a question typed (FileAttached).
  void showFileAttachedExample() {
    clearChat();
    _chat = {
      ..._chat,
      'query': 'When does the lease end?',
      'attachment': {'name': 'lease-2026.pdf', 'kind': 'PDF', 'pages': 6, 'label': 'PDF · 6 pages'},
      'attachmentIsNew': true,
    };
    _set('chat.state', _chat);
  }

  /// A finished turn that read a file and made one (FileMade).
  void showFileMadeExample() {
    if (!_chats.any((c) => c['id'] == 'c6')) {
      _chats.insert(0, {'id': 'c6', 'title': 'Lease summary', 'updatedAt': _now, 'brain': 'phone'});
      _set('chat.list', List.of(_chats));
    }
    _chatItems['c6'] = [
      _user('t7', 'When does the lease end? Then make me a short summary file.'),
      _agent('t7', {
        'type': 'stream',
        'input': 'When does the lease end? Then make me a short summary file.',
        'text': 'The lease ends on [DATE]. I put the key dates and the notice period in a summary.',
        'running': false,
        'fromFile': true,
        'steps': [
          {'label': 'Read lease-2026.pdf', 'state': 'done'},
          {'label': 'Made lease-summary.md', 'state': 'done'},
        ],
        'media': [
          {'name': 'lease-summary.md', 'sizeLabel': 'Saved in Documents', 'mime': 'text/markdown', 'path': '/storage/emulated/0/Documents/lease-summary.md'},
        ],
        'stats': {'rounds': 3, 'promptTokens': 2400, 'reusedTokens': 0, 'outTokens': 212, 'prefillMs': 42, 'decodeMs': 11158},
      }),
    ];
    _openChat('c6');
  }

  /// A turn that failed, with Try again and Model settings.
  void showFailedExample() {
    _chatItems['c5'] = [
      _user('t6', 'Set an alarm for 7 am'),
      _agent('t6', {
        'type': 'stream',
        'text': '',
        'running': false,
        'failed': {'message': 'The model stopped before it answered.', 'retryable': true, 'action': 'OPEN_PHONE_BRAIN_SETTINGS'},
      }),
    ];
    _openChat('c5');
  }

  /// Opens an empty new chat.
  void clearChat() {
    _chatSkillId = null;
    _chat = {'chatId': null, 'chatBrain': 'phone', 'skill': null, 'query': '', 'items': const <JsonMap>[]};
    _set('chat.state', _chat);
  }

  /// Example older chats that only search finds (they are past Recent).
  late final List<JsonMap> _olderChats = [
    {'id': 'c6', 'title': 'Pasta night', 'updatedAt': _now - 3 * 86400000, 'brain': 'phone', 'text': 'Set a timer for 12 minutes'},
  ];

  /// `chat.search`: chats whose title or messages contain [q], each with a
  /// `snippet` (the first message that matches, else the last reply).
  List<JsonMap> _search(String q) {
    final needle = q.trim().toLowerCase();
    String? textOf(JsonMap item) {
      if (item['type'] == 'user') return strOrNull(item, 'text');
      return strOrNull(asMap(item['card']), 'text');
    }

    final out = <JsonMap>[];
    for (final c in [..._chats, ..._olderChats]) {
      final id = str(c, 'id');
      final texts = [
        for (final i in _chatItems[id] ?? const <JsonMap>[]) ?textOf(i),
        if (c['text'] != null) str(c, 'text'),
      ];
      final hit = texts.where((t) => t.toLowerCase().contains(needle)).toList();
      if (needle.isNotEmpty && hit.isEmpty && !str(c, 'title').toLowerCase().contains(needle)) continue;
      final snippet = hit.isNotEmpty ? hit.last : (texts.isEmpty ? null : texts.last);
      out.add({for (final e in c.entries) if (e.key != 'text') e.key: e.value, 'snippet': ?snippet});
    }
    return out;
  }

  void setVoice(JsonMap state) => _set('voice.state', state);

  /// `app.startupCheck` asks for the screen control prompt while true.
  bool showScreenControlPrompt = false;

  /// What `activity.list` pages through, newest first (the Activity board).
  late List<JsonMap> activity = [
    {
      'atMs': _now - (20 * 60 + 30) * 60000,
      'kind': 'rule',
      'source': 'rule',
      'title': 'Goodnight text to Mom',
      'result': 'Done',
      'ruleId': 2,
      'steps': ['Opened WhatsApp', 'Sent “Goodnight Mom”'],
    },
    {
      'atMs': _now - (23 * 60 + 18) * 60000,
      'kind': 'turn',
      'source': 'bubble',
      'title': 'Book a table in another app',
      'result': 'Stopped',
      'chatId': 'c3',
      'steps': ['Opened the app', 'Picked 8 pm', 'Stopped: you said no to Confirm'],
    },
    {
      'atMs': _now - (23 * 60 + 50) * 60000,
      'kind': 'turn',
      'source': 'chat',
      'title': 'Set a timer',
      'result': 'Done',
      'chatId': 'c1',
      'steps': ['Timer set for 10 minutes'],
    },
  ];

  /// A running screen task (TaskRunning), or one paused for the user
  /// (HandBack) with [handBack] set. Null clears it.
  void setScreenTask(JsonMap? task) => _set('screen.state', {
        'enabled': true,
        'connected': true,
        'frontPackage': 'com.example.booking',
        'frontLabel': 'A booking app',
        'task': task,
      });

  /// Sets `voice.levels` (0..1), for the voice bars in previews.
  void setVoiceLevels(double input, double output) => _set('voice.levels', {'in': input, 'out': output});

  /// Merges [changes] into `perm.status` (e.g. `{'microphone': false}`).
  void setPerm(JsonMap changes) {
    _perm = {..._perm, ...changes};
    _set('perm.status', _perm);
  }

  /// Opens one of the voice examples (flow 3) as the current chat without
  /// listing it in Recent: "talk" (Talk speaking), "working", "approval" and
  /// "result" (the bubble boards).
  void showVoiceExample(String which) {
    final h = _now;
    final id = 'v-$which';
    final JsonMap card = switch (which) {
      'talk' => {
          'type': 'stream',
          'input': 'Turn on the torch and remind me to call Sam at 8',
          'text': 'Torch is on. I set a reminder for 8 pm to call Sam.',
          'running': false,
          'steps': [
            {'label': 'Torch on', 'state': 'done'},
            {'label': 'Reminder · 20:00', 'state': 'done'},
          ],
        },
      'working' => {
          'type': 'stream',
          'input': 'turn on the torch and set a timer for 5 minutes',
          'text': '',
          'running': true,
          'steps': [
            {'label': 'Torch on', 'state': 'done'},
            {'label': 'Setting a 5 minute timer', 'state': 'running'},
          ],
        },
      'approval' => {
          'type': 'stream',
          'input': 'post that comment',
          'text': '',
          'running': true,
          'toolCard': {
            'type': 'confirm',
            'id': 'stream-confirm:tv:0',
            'title': 'Tap Post in this app?',
            'lines': ['Posting is public, so I check first.'],
            'verb': 'Post',
            'target': 'Post',
            'alwaysLabel': 'Always allow Post in this app',
            'danger': false,
            'voiceConfirmable': true,
            'shownAtMs': h,
          },
          'toolCardShownAtMs': h,
        },
      _ => {
          'type': 'stream',
          'input': 'turn on the torch and set a timer for 5 minutes',
          'text': 'Torch is on and your 5 minute timer is running.',
          'running': false,
          'steps': [
            {'label': 'Torch on', 'state': 'done'},
            {'label': 'Timer · 05:00', 'state': 'done'},
          ],
          // Not in SPEC yet: an undo for the turn's last action (chat.undo).
          'undo': {'label': 'Undo torch'},
        },
    };
    _chatItems[id] = [_user('tv', str(card, 'input')), _agent('tv', card)];
    final pending = card['toolCard'] != null;
    _chat = {
      'chatId': id,
      'chatBrain': 'phone',
      'actionableTurnId': pending ? 'tv' : null,
      'toolCardPending': pending,
      'query': '',
      'items': _keyed(_chatItems[id]!),
    };
    _set('chat.state', _chat);
  }
  void setMemories(List<JsonMap> list) {
    _memories = list;
    _set('memory.list', _memories);
  }

  // ------------------------------------------------------------ first run (flow 1) previews

  /// What `models.memoryCheck` returns, when set (LowMemory preview).
  JsonMap? memoryCheckResult;

  void setVoicePack(JsonMap state) => _set('voice.pack', state);
  void setVoiceModel(String id, JsonMap state) => _set('voice.model', state, {'id': id});

  /// First run not finished: `app.bootstrap` says `onboardingDone: false`.
  void startFirstRun() {
    _settings = NovaSettings.fromMap({..._settings.toMap(), 'onboardingDone': false});
    _set('settings', _settings.toMap());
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
        return {'missingRuntime': <String>[], 'showScreenControlPrompt': showScreenControlPrompt};
      case 'app.dismissScreenControlPrompt':
        showScreenControlPrompt = false;
        return null;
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
      case 'chat.rename':
        // Not in SPEC yet: `chat.rename {chatId, title}` -> null.
        final id = strOrNull(args, 'chatId') ?? strOrNull(_chat, 'chatId');
        for (var i = 0; i < _chats.length; i++) {
          if (_chats[i]['id'] == id) _chats[i] = {..._chats[i], 'title': str(args, 'title')};
        }
        _set('chat.list', List.of(_chats));
        return null;
      case 'chat.retry':
        _updateAgent(str(args, 'turnId'), (c) => {...c, 'failed': null, 'running': false, 'text': 'Done. Your alarm is set for 7:00 tomorrow.'});
        return null;
      case 'chat.search':
        return _search(str(args, 'q'));
      case 'chat.setBrain':
        _chat = {..._chat, 'chatBrain': str(args, 'brain', 'phone')};
        _set('chat.state', _chat);
        return null;
      case 'chat.setSkill':
        final raw = strOrNull(args, 'skillId')?.trim();
        _chatSkillId = (raw == null || raw.isEmpty) ? null : raw;
        final cid = strOrNull(_chat, 'chatId');
        if (cid != null) {
          for (var i = 0; i < _chats.length; i++) {
            if (_chats[i]['id'] == cid) _chats[i] = {..._chats[i], 'skill': _chatSkillId};
          }
        }
        _chat = {..._chat, 'skill': _skillPayload(_chatSkillId)};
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
      case 'attach.summarise':
        _submit('Summarise ${str(asMap(_chat['attachment']), 'name', 'the file')}');
        return null;
      case 'attach.remove':
        _chat = {..._chat, 'attachment': null, 'attachmentIsNew': false};
        _set('chat.state', _chat);
        return null;
      case 'files.open':
      case 'files.share':
        return {'ok': true};
      case 'files.thumbnail':
        return {'status': 'invalid'};
      case 'models.confirmPrompt':
      case 'models.dismissPrompt':
        _set('models.prompt', null);
        return null;
      case 'voice.pack.download':
        _set('voice.pack', {'state': 'Downloading', 'bytes': 0, 'total': 157286400});
        return null;
      case 'voice.tapMic':
        return {'needsSetup': false};
      case 'voice.startTalkMode':
        _set('voice.state', {'phase': 'Listening', 'partial': '', 'talkMode': true});
        return null;
      case 'voice.endTalkMode':
      case 'voice.stop':
        _set('voice.state', {'phase': 'Idle', 'partial': '', 'talkMode': false});
        return null;
      case 'voice.bargeIn':
        _set('voice.state', {'phase': 'Listening', 'partial': '', 'talkMode': asMap(_get('voice.state'))['talkMode'] == true});
        return null;
      case 'voice.setMuted':
        // Not in SPEC yet: mute the microphone in talk mode ({muted}).
        _set('voice.state', {...asMap(_get('voice.state')), 'muted': args['muted'] == true});
        return null;
      case 'chat.undo':
        // Not in SPEC yet: undo the turn's last action ({turnId}).
        _updateAgent(str(args, 'turnId'), (c) => {...c, 'undo': null, 'text': 'Undone.'});
        return null;
      case 'voice.voices':
        return {'count': 10};
      case 'voice.setWakeWord':
        final on = args['enabled'] == true;
        if (on && asMap(_get('voice.model', const {'id': 'KWS_EN'}))['state'] != 'Ready') {
          _set('voice.model', const {'id': 'KWS_EN', 'state': 'Downloading', 'bytes': 1048576, 'total': 3145728}, const {'id': 'KWS_EN'});
          return {'ok': false, 'needs': 'download'};
        }
        _settings = NovaSettings.fromMap({..._settings.toMap(), 'wakeWord': on});
        _set('settings', _settings.toMap());
        return {'ok': true};
      case 'voice.pack.delete':
        _set('voice.pack', const {'state': 'Missing'});
        for (final id in const ['VAD', 'ASR_MOONSHINE_BASE_EN', 'TTS_SUPERTONIC_EN', 'KWS_EN']) {
          _set('voice.model', {'id': id, 'state': 'Missing'}, {'id': id});
        }
        return null;
      case 'voice.model.download':
        final id = str(args, 'id');
        _set('voice.model', {'id': id, 'state': 'Downloading', 'bytes': 0, 'total': 3145728}, {'id': id});
        return null;
      case 'voice.model.delete':
        final id = str(args, 'id');
        _set('voice.model', {'id': id, 'state': 'Missing'}, {'id': id});
        return null;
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
        if (memoryCheckResult != null) return memoryCheckResult;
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
        return _allSkills;
      case 'contacts.names':
        if (contactsNeedPermission) throw PlatformException(code: 'needsPermission', message: 'Allow contacts');
        return ['Mom', 'Sam', 'Priya', 'Alex'];
      case 'rules.get':
        return _rules.firstWhere((r) => r['id'] == args['id'], orElse: () => const {});
      case 'rules.check':
        return _checkRule(args);
      case 'rules.add':
        final id = _seq++;
        _rules = [..._rules, {...args, 'id': id}];
        _runs[id] = [];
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
      case 'rules.runNow':
        final id = args['id'] as int;
        _runs[id] = [...?_runs[id], {'atMs': _now, 'status': 'Done', 'label': 'Completed', 'text': 'Example: ran just now', 'canSend': false}];
        _set('rules.runs', _runs[id], {'id': id});
        return null;
      case 'rules.sendWaiting':
        final id = args['id'] as int;
        _runs[id] = [
          for (final r in _runs[id] ?? const <JsonMap>[])
            if (r['atMs'] == args['atMs']) {...r, 'status': 'Done', 'label': 'Sent', 'canSend': false} else r,
        ];
        _set('rules.runs', _runs[id], {'id': id});
        return {'result': 'sent'};
      case 'rules.suggested':
        return [
          {
            'title': 'Morning briefing',
            'description': 'Weekdays at 07:00 · your calendar, the weather and news',
            'request': 'Give me my calendar for today, the weather and the top news',
            'time': '07:00',
            'days': 'weekdays',
          },
          {
            'title': 'Evening catch-up',
            'description': 'Every day at 21:00 · a summary of messages you missed',
            'request': 'Sum up the messages I missed today',
            'time': '21:00',
            'days': 'daily',
          },
          {
            'title': 'Weekly note review',
            'description': 'Sundays at 18:00 · the notes you saved this week',
            'request': 'List the notes I saved this week',
            'time': '18:00',
            'days': 'sunday',
          },
        ];
      case 'rules.exactAlarms':
        return {'allowed': exactAlarmsAllowed};
      case 'rules.openExactAlarms':
        exactAlarmsAllowed = true;
        return null;
      case 'perm.status':
        return _perm;
      case 'perm.request':
        if (args['permission'] == 'contacts' && contactsNeedPermission) {
          contactsNeedPermission = false;
          return {'granted': true, 'openedSettings': false};
        }
        return {'granted': false, 'openedSettings': true};
      case 'activity.list':
        final before = intOrNull(args, 'before');
        final limit = intOrNull(args, 'limit') ?? 50;
        return [
          for (final a in activity)
            if (before == null || integer(a, 'atMs') < before) a,
        ].take(limit).toList();
      case 'screen.state':
        return _get('screen.state');
      case 'screen.stop':
        _set('screen.state', {...asMap(_get('screen.state')), 'task': null});
        return null;
      case 'screen.resume':
        final go = args['continue'];
        if (go is! bool) throw PlatformException(code: 'badArgs', message: 'Missing continue');
        final st = asMap(_get('screen.state'));
        final task = st['task'];
        final tm = task is Map ? asMap(task) : null;
        if (tm == null || tm['handBack'] == null) {
          throw PlatformException(code: 'notPaused', message: 'No screen task is paused');
        }
        _set('screen.state', {
          ...st,
          'task': go ? {...tm, 'handBack': null} : null,
        });
        return {'resumed': go};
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
    final skillId = _skillPayload(_chatSkillId)?['id'] as String?;
    var id = strOrNull(_chat, 'chatId');
    if (id == null) {
      id = 'c${_seq++}';
      final title = text.length > 32 ? '${text.substring(0, 32)}…' : text;
      _chats.insert(0, {'id': id, 'title': title, 'updatedAt': _now, 'brain': 'phone', 'skill': _chatSkillId});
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
        'skillId': skillId,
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
