import 'dart:async';

import 'models.dart';

/// The one API between Dart and native (apps/flutter/SPEC.md).
///
/// Implementations provide two primitives: [invoke] (a `nova/host` method
/// call) and [watchTopic] (a watched event topic). Every SPEC method and
/// topic has a typed wrapper below; screens use only the typed wrappers.
///
/// Errors arrive as `PlatformException(code, message)` from [ChannelNovaHost].
/// A method or topic a platform doesn't have throws / emits [NovaUnsupported].
abstract class NovaHost {
  /// Calls `method` with `args` and returns the decoded result.
  Future<Object?> invoke(String method, [JsonMap args = const {}]);

  /// A stream of `data` for [topic]. Watching starts on the first listen and
  /// stops when the last listener cancels.
  Stream<Object?> watchTopic(String topic, [JsonMap args = const {}]);

  Future<JsonMap> _map(String method, [JsonMap args = const {}]) async => asMap(await invoke(method, args));
  Future<void> _void(String method, [JsonMap args = const {}]) => invoke(method, args);
  Stream<T> _watch<T>(String topic, T Function(Object? data) parse, [JsonMap args = const {}]) =>
      watchTopic(topic, args).map(parse);

  // ------------------------------------------------------------ app and first run
  Future<AppBootstrap> appBootstrap() async => AppBootstrap.fromMap(await _map('app.bootstrap'));
  Future<void> appFinishOnboarding() => _void('app.finishOnboarding');
  Future<StartupCheck> appStartupCheck() async => StartupCheck.fromMap(await _map('app.startupCheck'));
  Future<Map<String, bool>> appRequestStartupPermissions() async {
    final g = asMap((await _map('app.requestStartupPermissions'))['granted']);
    return g.map((k, v) => MapEntry(k, v == true));
  }

  Future<void> appDismissScreenControlPrompt() => _void('app.dismissScreenControlPrompt');
  Future<List<License>> appLicenses() async => listOf(await invoke('app.licenses'), License.fromMap);

  // ------------------------------------------------------------ settings
  Future<NovaSettings> settingsGet() async => NovaSettings.fromMap(await _map('settings.get'));

  /// [key] is one of [SettingKeys].
  Future<void> settingsSet(String key, Object? value) => _void('settings.set', {'key': key, 'value': value});
  Future<void> settingsDismissTalkHint() => _void('settings.dismissTalkHint');

  // ------------------------------------------------------------ chat
  Future<void> chatSetQuery(String text) => _void('chat.setQuery', {'text': text});

  /// Sends [text] (or the current query when null). Returns the turn id.
  Future<String?> chatSubmit([String? text]) async =>
      strOrNull(await _map('chat.submit', {'text': ?text}), 'turnId');
  Future<void> chatStop(String turnId) => _void('chat.stop', {'turnId': turnId});
  Future<void> chatCancelCard(String turnId) => _void('chat.cancelCard', {'turnId': turnId});

  /// [choice] is "once" or "always". Native re-checks [cardId] and the card's
  /// `shownAtMs`, so a stale tap can't approve the wrong card; then
  /// `accepted` is false with a `reason`.
  Future<ConfirmResult> chatConfirm({required String turnId, required String cardId, required String choice}) async =>
      ConfirmResult.fromMap(await _map('chat.confirm', {'turnId': turnId, 'cardId': cardId, 'choice': choice}));

  /// A refused tap throws `PlatformException('refused', reason)`.
  Future<void> chatPickContact(String turnId, ContactOption option, {String? cardId}) =>
      _void('chat.pickContact', {'turnId': turnId, 'option': option.toMap(), 'cardId': ?cardId});

  /// A refused tap throws `PlatformException('refused', reason)`.
  Future<void> chatRequestPermission(String turnId, String permission, {String? cardId}) =>
      _void('chat.requestPermission', {'turnId': turnId, 'permission': permission, 'cardId': ?cardId});
  Future<void> chatRetry(String turnId) => _void('chat.retry', {'turnId': turnId});

  /// "OPEN_PHONE_BRAIN_SETTINGS" or "USE_DEFAULT_MODEL".
  Future<void> chatFailureAction(String action) => _void('chat.failureAction', {'action': action});

  /// "phone" or "hosted".
  Future<void> chatSetBrain(String brain) => _void('chat.setBrain', {'brain': brain});

  /// Sets the picked skill for this chat, or clears it when [id] is null.
  Future<void> chatSetSkill(String? id) => _void('chat.setSkill', {'skillId': id});
  Future<void> chatNew() => _void('chat.new');
  Future<void> chatOpen(String chatId) => _void('chat.open', {'chatId': chatId});
  Future<void> chatDelete([String? chatId]) => _void('chat.delete', {'chatId': ?chatId});
  Future<List<ChatEntry>> chatSearch(String q) async => listOf(await invoke('chat.search', {'q': q}), ChatEntry.fromMap);

  Future<List<AllowListEntry>> allowListList() async => listOf(await invoke('allowList.list'), AllowListEntry.fromMap);
  Future<void> allowListRemove(String key) => _void('allowList.remove', {'key': key});

  // ------------------------------------------------------------ attachments and files
  /// [source] is "photo", "file" or "camera".
  Future<bool> attachPick(String source) async => boolean(await _map('attach.pick', {'source': source}), 'picked');
  Future<void> attachRemove() => _void('attach.remove');
  Future<void> attachSummarise() => _void('attach.summarise');
  Future<bool> filesOpen({required String path, required String mime, String? name}) async =>
      boolean(await _map('files.open', {'path': path, 'mime': mime, 'name': ?name}), 'ok');
  Future<bool> filesShare({required String path, required String mime, String? name}) async =>
      boolean(await _map('files.share', {'path': path, 'mime': mime, 'name': ?name}), 'ok');
  Future<FileThumbnail> filesThumbnail(String path, int maxPx) async =>
      FileThumbnail.fromMap(await _map('files.thumbnail', {'path': path, 'maxPx': maxPx}));
  Future<void> textShare(String text) => _void('text.share', {'text': text});

  // ------------------------------------------------------------ voice
  /// Returns true when the voice pack must be set up first.
  Future<bool> voiceTapMic() async => boolean(await _map('voice.tapMic'), 'needsSetup');
  Future<void> voiceStartTalkMode() => _void('voice.startTalkMode');
  Future<void> voiceEndTalkMode() => _void('voice.endTalkMode');
  Future<void> voiceHoldStart() => _void('voice.holdStart');
  Future<void> voiceHoldEnd() => _void('voice.holdEnd');
  Future<void> voiceBargeIn() => _void('voice.bargeIn');
  Future<void> voiceStop() => _void('voice.stop');
  Future<void> voiceClearMessage() => _void('voice.clearMessage');
  Future<void> voicePreviewVoice() => _void('voice.previewVoice');
  Future<void> voiceReadAloud(String turnId, String text) => _void('voice.readAloud', {'turnId': turnId, 'text': text});
  Future<int> voiceVoices() async => integer(await _map('voice.voices'), 'count');
  Future<void> voicePackDownload() => _void('voice.pack.download');
  Future<void> voicePackDelete() => _void('voice.pack.delete');
  Future<void> voiceModelDownload(String id) => _void('voice.model.download', {'id': id});
  Future<void> voiceModelDelete(String id) => _void('voice.model.delete', {'id': id});
  Future<WakeWordResult> voiceSetWakeWord(bool enabled) async =>
      WakeWordResult.fromMap(await _map('voice.setWakeWord', {'enabled': enabled}));

  // ------------------------------------------------------------ models
  Future<void> modelsDownload(String id) => _void('models.download', {'id': id});
  Future<void> modelsCancel(String id) => _void('models.cancel', {'id': id});
  Future<void> modelsDelete(String id) => _void('models.delete', {'id': id});
  Future<void> modelsUse(String id) => _void('models.use', {'id': id});
  Future<void> modelsLoad(String id) => _void('models.load', {'id': id});
  Future<void> modelsConfirmPrompt() => _void('models.confirmPrompt');
  Future<void> modelsDismissPrompt() => _void('models.dismissPrompt');
  Future<void> modelsConfirmRemove() => _void('models.confirmRemove');
  Future<AddModelResult> modelsAdd({
    required String url,
    String? name,
    String? token,
    double? minRamGb,
    int? sizeBytes,
    String? sha256,
    int? maxContextTokens,
  }) async =>
      AddModelResult.fromMap(await _map('models.add', {
        'url': url,
        'name': ?name,
        'token': ?token,
        'minRamGb': ?minRamGb,
        'sizeBytes': ?sizeBytes,
        'sha256': ?sha256,
        'maxContextTokens': ?maxContextTokens,
      }));
  Future<void> modelsEdit(String id, {required String name, TokenEdit token = const TokenKeep()}) =>
      _void('models.edit', {'id': id, 'name': name, 'token': token.toWire()});
  Future<void> modelsRemove(String id) => _void('models.remove', {'id': id});
  Future<ModelOptions> modelsOptionsGet(String id) async => ModelOptions.fromMap(await _map('models.options.get', {'id': id}));
  Future<void> modelsOptionsSet(String id, {required int contextTokens, required bool cpu, required double temperature, required int thinkingTokens}) =>
      _void('models.options.set', {'id': id, 'contextTokens': contextTokens, 'cpu': cpu, 'temperature': temperature, 'thinkingTokens': thinkingTokens});
  Future<MemoryCheck> modelsMemoryCheck(String id, {required int contextTokens, int? sizeBytes}) async =>
      MemoryCheck.fromMap(await _map('models.memoryCheck', {'id': id, 'contextTokens': contextTokens, 'sizeBytes': ?sizeBytes}));

  Future<void> hfEnsureLoaded() => _void('hf.ensureLoaded');
  Future<void> hfRefresh() => _void('hf.refresh');
  Future<void> hfLoadMore() => _void('hf.loadMore');
  Future<void> hfSearch({required String text, required String sort, String? author, int? maxParameters, bool recommendedOnly = false}) =>
      _void('hf.search', {'text': text, 'sort': sort, 'author': ?author, 'maxParameters': ?maxParameters, 'recommendedOnly': recommendedOnly});
  Future<void> hfChooseFile(String id, String fileName) => _void('hf.chooseFile', {'id': id, 'fileName': fileName});
  Future<HfEntry?> hfLookupRepo(String repoId) async {
    final r = await invoke('hf.lookupRepo', {'repoId': repoId});
    return r == null ? null : HfEntry.fromMap(asMap(r));
  }

  Future<HfEntry?> hfFetchFileInfo(String id) async {
    final r = await invoke('hf.fetchFileInfo', {'id': id});
    return r == null ? null : HfEntry.fromMap(asMap(r));
  }

  Future<void> hfPrefetchFileInfo(List<String> ids) => _void('hf.prefetchFileInfo', {'ids': ids});

  /// Sends the token to native; it never comes back. Null clears it.
  Future<void> hfTokenSet(String? token) => _void('hfToken.set', {'token': token});

  // ------------------------------------------------------------ hosted model
  Future<HostedConnection> hostedGet() async => HostedConnection.fromMap(await _map('hosted.get'));

  /// The key goes to native only; [hostedGet] returns `hasKey`.
  Future<void> hostedSave({required String url, required String model, String? apiKey}) =>
      _void('hosted.save', {'url': url, 'model': model, 'apiKey': ?apiKey});
  Future<void> hostedRemove() => _void('hosted.remove');

  // ------------------------------------------------------------ memory, skills, contacts, rules
  Future<void> memoryForget(String key) => _void('memory.forget', {'key': key});
  Future<void> memoryAdd(String text) => _void('memory.add', {'text': text});
  Future<List<Skill>> skillsList() async => listOf(await invoke('skills.list'), Skill.fromMap);

  /// Throws `PlatformException(code: 'needsPermission')` without contacts access.
  Future<List<String>> contactsNames() async => [for (final n in asList(await invoke('contacts.names'))) '$n'];
  Future<NovaTask?> rulesGet(int id) async {
    final r = await invoke('rules.get', {'id': id});
    return r == null ? null : NovaTask.fromMap(asMap(r));
  }

  /// [form] holds the RuleForm fields.
  Future<RuleCheck> rulesCheck(JsonMap form) async => RuleCheck.fromMap(await _map('rules.check', form));
  Future<int> rulesAdd(NovaTask task) async => integer(await _map('rules.add', task.toMap()), 'id');
  Future<void> rulesUpdate(NovaTask task) => _void('rules.update', task.toMap());
  Future<void> rulesSetEnabled(int id, bool enabled) => _void('rules.setEnabled', {'id': id, 'enabled': enabled});
  Future<void> rulesDelete(int id) => _void('rules.delete', {'id': id});
  Future<void> rulesRunNow(int id) => _void('rules.runNow', {'id': id});
  Future<String> rulesSendWaiting(int id, {required int atMs, required String text}) async =>
      str(await _map('rules.sendWaiting', {'id': id, 'atMs': atMs, 'text': text}), 'result');
  Future<List<SuggestedRule>> rulesSuggested() async => listOf(await invoke('rules.suggested'), SuggestedRule.fromMap);
  Future<bool> rulesExactAlarms() async => boolean(await _map('rules.exactAlarms'), 'allowed', true);
  Future<void> rulesOpenExactAlarms() => _void('rules.openExactAlarms');

  Future<PermStatus> permStatus() async => PermStatus.fromMap(await _map('perm.status'));
  /// [permission] is a `perm.status` key (contacts, calendar, microphone,
  /// showNotifications, files, screenControl, readNotifications).
  Future<PermRequestResult> permRequest(String permission) async =>
      PermRequestResult.fromMap(await _map('perm.request', {'permission': permission}));

  /// [page]: "accessibility", "notificationListener", "allFiles",
  /// "writeSettings", "dnd", "appNotifications" or "appDetails".
  Future<void> permOpenSettings(String page) => _void('perm.openSettings', {'page': page});
  Future<List<ActivityEntry>> activityList({int limit = 50, int? before}) async =>
      listOf(await invoke('activity.list', {'limit': limit, 'before': ?before}), ActivityEntry.fromMap);
  Future<ScreenState> screenState() async => ScreenState.fromMap(await _map('screen.state'));
  Future<void> screenStop() => _void('screen.stop');

  /// Answers a paused task's hand-back (`continue`: true = Continue, false =
  /// Stop task). Returns `{resumed}` or throws `PlatformException("notPaused")`.
  Future<bool> screenResume({required bool go}) async =>
      boolean(await _map('screen.resume', {'continue': go}), 'resumed');

  // ------------------------------------------------------------ topics
  /// `chat.state`: the first event has full `items`; later events send
  /// `order` (every key, in order) and `upserts` (changed items only; key =
  /// `user:<turnId>` / `agent:<turnId>`). The list is kept and the diff
  /// applied here, so listeners always get a whole [ChatState].
  Stream<ChatState> get chatState {
    var items = <String, ChatItem>{};
    var order = <String>[];
    return watchTopic('chat.state').map((data) {
      final m = asMap(data);
      if (m.containsKey('items')) {
        final list = listOf(m['items'], ChatItem.fromMap);
        items = {for (final i in list) i.key: i};
        order = [for (final i in list) i.key];
      } else {
        final ups = m['upserts'];
        final upList = ups is Map ? ups.values.toList() : asList(ups);
        final upKeys = <String>[];
        for (final u in upList) {
          final it = ChatItem.fromMap(asMap(u));
          items[it.key] = it;
          upKeys.add(it.key);
        }
        if (m['order'] != null) {
          // `order` lists every key: anything not in it is gone.
          order = strings(m, 'order');
          final keep = order.toSet();
          items.removeWhere((k, _) => !keep.contains(k));
        } else {
          final known = order.toSet();
          order = [...order, for (final k in upKeys) if (!known.contains(k)) k];
        }
      }
      return ChatState.fromMap(m, items: [for (final k in order) ?items[k]]);
    });
  }

  Stream<int> get chatInputReset => _watch('chat.inputReset', (d) => integer(asMap(d), 'seq'));
  Stream<List<ChatEntry>> get chatList => _watch('chat.list', (d) => listOf(d, ChatEntry.fromMap));
  Stream<void> get navOpenModels => _watch('nav.openModels', (_) {});
  Stream<NovaSettings> get settings => _watch('settings', (d) => NovaSettings.fromMap(asMap(d)));
  Stream<VoiceState> get voiceState => _watch('voice.state', (d) => VoiceState.fromMap(asMap(d)));
  Stream<VoiceLevels> get voiceLevels => _watch('voice.levels', (d) => VoiceLevels.fromMap(asMap(d)));
  Stream<DownloadState> get voicePack => _watch('voice.pack', (d) => DownloadState.fromMap(asMap(d)));
  Stream<VoiceModelState> voiceModel(String id) =>
      _watch('voice.model', (d) => VoiceModelState.fromMap(asMap(d)), {'id': id});
  Stream<List<ModelRow>> get modelRows => _watch('models.rows', (d) => listOf(d, ModelRow.fromMap));
  Stream<ModelSlot> get modelSlot => _watch('models.slot', (d) => ModelSlot.fromMap(asMap(d)));
  Stream<List<String>> get modelLoadingIds => _watch('models.loadingIds', (d) => [for (final e in asList(d)) '$e']);
  Stream<ModelPrompt?> get modelPrompt => _watch('models.prompt', (d) => d == null ? null : ModelPrompt.fromMap(asMap(d)));
  Stream<String?> get modelNotice => _watch('models.notice', (d) => d as String?);
  Stream<HfState> get hfState => _watch('hf.state', (d) => HfState.fromMap(asMap(d)));
  Stream<bool> get hfTokenIsSet => _watch('hfToken.isSet', (d) => d == true);
  Stream<List<MemoryItem>> get memoryList => _watch('memory.list', (d) => listOf(d, MemoryItem.fromMap));
  Stream<List<NovaTask>> get rulesList => _watch('rules.list', (d) => listOf(d, NovaTask.fromMap));
  Stream<List<RuleRun>> ruleRuns(int id) => _watch('rules.runs', (d) => listOf(d, RuleRun.fromMap), {'id': id});
  Stream<PermStatus> get permStatusUpdates => _watch('perm.status', (d) => PermStatus.fromMap(asMap(d)));
  Stream<ScreenState> get screenStateUpdates => _watch('screen.state', (d) => ScreenState.fromMap(asMap(d)));
  Stream<AppLifecycle> get appLifecycle => _watch('app.lifecycle', (d) => AppLifecycle.fromMap(asMap(d)));

  /// Releases channels and timers.
  void dispose() {}
}
