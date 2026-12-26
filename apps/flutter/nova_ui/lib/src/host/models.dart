// Dart shapes of the NovaHost payloads (apps/flutter/SPEC.md). Every
// `fromMap` is tolerant: missing or wrong-typed fields take a default, so a
// newer native side never crashes an older UI.

typedef JsonMap = Map<String, Object?>;

JsonMap asMap(Object? v) {
  if (v is Map) return v.map((k, val) => MapEntry('$k', val));
  return const {};
}

List<Object?> asList(Object? v) => v is List ? v : const [];

String str(JsonMap m, String k, [String d = '']) {
  final v = m[k];
  return v == null ? d : (v is String ? v : '$v');
}

String? strOrNull(JsonMap m, String k) {
  final v = m[k];
  if (v == null) return null;
  final s = v is String ? v : '$v';
  return s;
}

bool boolean(JsonMap m, String k, [bool d = false]) {
  final v = m[k];
  if (v is bool) return v;
  if (v is num) return v != 0;
  if (v is String) return v == 'true';
  return d;
}

int integer(JsonMap m, String k, [int d = 0]) => intOrNull(m, k) ?? d;

int? intOrNull(JsonMap m, String k) {
  final v = m[k];
  if (v is int) return v;
  if (v is num) return v.toInt();
  if (v is String) return int.tryParse(v);
  return null;
}

double dbl(JsonMap m, String k, [double d = 0]) => dblOrNull(m, k) ?? d;

double? dblOrNull(JsonMap m, String k) {
  final v = m[k];
  if (v is num) return v.toDouble();
  if (v is String) return double.tryParse(v);
  return null;
}

List<String> strings(JsonMap m, String k) => [for (final v in asList(m[k])) if (v != null) '$v'];

List<T> listOf<T>(Object? v, T Function(JsonMap) f) => [for (final e in asList(v)) f(asMap(e))];

/// Thrown when a platform doesn't have a method or topic (`{supported:false}`).
class NovaUnsupported implements Exception {
  const NovaUnsupported(this.name);
  final String name;
  @override
  String toString() => 'NovaUnsupported($name)';
}

// ---------------------------------------------------------------- app

class AppBootstrap {
  const AppBootstrap({
    required this.onboardingDone,
    required this.settings,
    required this.platform,
    required this.sdk,
    required this.totalRamBytes,
    required this.appVersion,
  });
  final bool onboardingDone;
  final NovaSettings settings;

  /// "android", "ios" or "macos".
  final String platform;
  final int sdk;
  final int totalRamBytes;
  final String appVersion;

  factory AppBootstrap.fromMap(JsonMap m) => AppBootstrap(
        onboardingDone: boolean(m, 'onboardingDone'),
        settings: NovaSettings.fromMap(asMap(m['settings'])),
        platform: str(m, 'platform', 'android'),
        sdk: integer(m, 'sdk'),
        totalRamBytes: integer(m, 'totalRamBytes'),
        appVersion: str(m, 'appVersion'),
      );
}

class StartupCheck {
  const StartupCheck({this.missingRuntime = const [], this.showScreenControlPrompt = false});
  final List<String> missingRuntime;
  final bool showScreenControlPrompt;
  factory StartupCheck.fromMap(JsonMap m) => StartupCheck(
        missingRuntime: strings(m, 'missingRuntime'),
        showScreenControlPrompt: boolean(m, 'showScreenControlPrompt'),
      );
}

class License {
  const License({required this.name, required this.license, required this.text});
  final String name, license, text;
  factory License.fromMap(JsonMap m) =>
      License(name: str(m, 'name'), license: str(m, 'license'), text: str(m, 'text'));
}

class AppLifecycle {
  const AppLifecycle(this.resumed);
  final bool resumed;
  factory AppLifecycle.fromMap(JsonMap m) => AppLifecycle(boolean(m, 'resumed', true));
}

// ---------------------------------------------------------------- settings

/// Every field of `LauncherSettings`. [raw] keeps fields this UI doesn't know.
class NovaSettings {
  const NovaSettings({
    this.theme = 'GLASS',
    this.fontScale = 'MEDIUM',
    this.backgroundUri,
    this.voiceReply = true,
    this.voiceHandsFree = false,
    this.voiceSpeakerId = 0,
    this.voiceSpeed = 1.0,
    this.voicePacing = 'NATURAL',
    this.voiceListenSensitivity = 'NORMAL',
    this.voiceNoiseReduction = true,
    this.wakeWord = false,
    this.wakeScreenOff = true,
    this.talkHintShown = false,
    this.onboardingDone = false,
    this.hostedUrl = '',
    this.hostedModel = '',
    this.raw = const {},
  });

  final String theme, fontScale;
  final String? backgroundUri;
  final bool voiceReply, voiceHandsFree;
  final int voiceSpeakerId;
  final double voiceSpeed;
  final String voicePacing, voiceListenSensitivity;
  final bool voiceNoiseReduction, wakeWord, wakeScreenOff, talkHintShown, onboardingDone;
  final String hostedUrl, hostedModel;
  final JsonMap raw;

  factory NovaSettings.fromMap(JsonMap m) => NovaSettings(
        theme: str(m, 'theme', 'GLASS'),
        fontScale: str(m, 'fontScale', 'MEDIUM'),
        backgroundUri: strOrNull(m, 'backgroundUri'),
        voiceReply: boolean(m, 'voiceReply', true),
        voiceHandsFree: boolean(m, 'voiceHandsFree'),
        voiceSpeakerId: integer(m, 'voiceSpeakerId'),
        voiceSpeed: dbl(m, 'voiceSpeed', 1),
        voicePacing: str(m, 'voicePacing', 'NATURAL'),
        voiceListenSensitivity: str(m, 'voiceListenSensitivity', 'NORMAL'),
        voiceNoiseReduction: boolean(m, 'voiceNoiseReduction', true),
        wakeWord: boolean(m, 'wakeWord'),
        wakeScreenOff: boolean(m, 'wakeScreenOff', true),
        talkHintShown: boolean(m, 'talkHintShown'),
        onboardingDone: boolean(m, 'onboardingDone'),
        hostedUrl: str(m, 'hostedUrl'),
        hostedModel: str(m, 'hostedModel'),
        raw: m,
      );

  JsonMap toMap() => {
        ...raw,
        'theme': theme,
        'fontScale': fontScale,
        'backgroundUri': backgroundUri,
        'voiceReply': voiceReply,
        'voiceHandsFree': voiceHandsFree,
        'voiceSpeakerId': voiceSpeakerId,
        'voiceSpeed': voiceSpeed,
        'voicePacing': voicePacing,
        'voiceListenSensitivity': voiceListenSensitivity,
        'voiceNoiseReduction': voiceNoiseReduction,
        'wakeWord': wakeWord,
        'wakeScreenOff': wakeScreenOff,
        'talkHintShown': talkHintShown,
        'onboardingDone': onboardingDone,
        'hostedUrl': hostedUrl,
        'hostedModel': hostedModel,
      };
}

/// Keys accepted by `settings.set`.
abstract final class SettingKeys {
  static const fontScale = 'fontScale';
  static const theme = 'theme';
  static const voiceReply = 'voiceReply';
  static const voiceHandsFree = 'voiceHandsFree';
  static const voiceSpeakerId = 'voiceSpeakerId';
  static const voiceSpeed = 'voiceSpeed';
  static const voicePacing = 'voicePacing';
  static const voiceListenSensitivity = 'voiceListenSensitivity';
  static const voiceNoiseReduction = 'voiceNoiseReduction';
  static const wakeScreenOff = 'wakeScreenOff';
  static const talkHintShown = 'talkHintShown';
}

// ---------------------------------------------------------------- chat

class ChatAttachment {
  const ChatAttachment({required this.name, required this.kind, this.pages, this.label = ''});
  final String name;

  /// "PICTURE", "PDF" or "TEXT".
  final String kind;
  final int? pages;
  final String label;
  factory ChatAttachment.fromMap(JsonMap m) => ChatAttachment(
        name: str(m, 'name'),
        kind: str(m, 'kind', 'TEXT'),
        pages: intOrNull(m, 'pages'),
        label: str(m, 'label'),
      );
  JsonMap toMap() => {'name': name, 'kind': kind, 'pages': pages, 'label': label};
}

/// The picked skill currently active on a chat (`chat.state.skill`).
class ChatSkill {
  const ChatSkill({required this.id, required this.name, this.hint});
  final String id, name;
  final String? hint;
  factory ChatSkill.fromMap(JsonMap m) =>
      ChatSkill(id: str(m, 'id'), name: str(m, 'name'), hint: strOrNull(m, 'hint'));
  JsonMap toMap() => {'id': id, 'name': name, 'hint': hint};
}

class ChatState {
  const ChatState({
    this.chatId,
    this.chatBrain = 'phone',
    this.skill,
    this.actionableTurnId,
    this.toolCardPending = false,
    this.phoneBrainNudge = false,
    this.query = '',
    this.attaching = false,
    this.attachError,
    this.attachment,
    this.attachmentIsNew = false,
    this.items = const [],
  });

  final String? chatId;

  /// "phone" or "hosted".
  final String chatBrain;
  final ChatSkill? skill;
  final String? actionableTurnId;
  final bool toolCardPending, phoneBrainNudge;
  final String query;
  final bool attaching;
  final String? attachError;
  final ChatAttachment? attachment;
  final bool attachmentIsNew;
  final List<ChatItem> items;

  bool get isEmpty => items.isEmpty;

  /// True while the newest turn is still running.
  bool get running {
    for (final it in items.reversed) {
      if (it is AgentItem) {
        final c = it.card;
        return c is WorkingCard || (c is StreamCard && c.running);
      }
    }
    return false;
  }

  factory ChatState.fromMap(JsonMap m, {List<ChatItem>? items}) => ChatState(
        chatId: strOrNull(m, 'chatId'),
        chatBrain: str(m, 'chatBrain', 'phone'),
        skill: m['skill'] is Map ? ChatSkill.fromMap(asMap(m['skill'])) : null,
        actionableTurnId: strOrNull(m, 'actionableTurnId'),
        toolCardPending: boolean(m, 'toolCardPending'),
        phoneBrainNudge: boolean(m, 'phoneBrainNudge'),
        query: str(m, 'query'),
        attaching: boolean(m, 'attaching'),
        attachError: strOrNull(m, 'attachError'),
        attachment: m['attachment'] == null ? null : ChatAttachment.fromMap(asMap(m['attachment'])),
        attachmentIsNew: boolean(m, 'attachmentIsNew'),
        items: items ?? listOf(m['items'], ChatItem.fromMap),
      );
}

sealed class ChatItem {
  const ChatItem(this.turnId, this._key);
  final String turnId;
  final String? _key;

  /// Identity in `chat.state` diffs: `user:<turnId>` or `agent:<turnId>`
  /// (sent by native as `key`; computed when missing).
  String get key;

  static ChatItem fromMap(JsonMap m) => str(m, 'type') == 'user'
      ? UserItem(
          turnId: str(m, 'turnId'),
          text: str(m, 'text'),
          attachment: m['attachment'] == null
              ? null
              : m['attachment'] is String
                  ? ChatAttachment(name: m['attachment'] as String, kind: 'TEXT')
                  : ChatAttachment.fromMap(asMap(m['attachment'])),
          key: strOrNull(m, 'key'),
        )
      : AgentItem(turnId: str(m, 'turnId'), card: ChatCard.fromMap(asMap(m['card'])), key: strOrNull(m, 'key'));
}

class UserItem extends ChatItem {
  const UserItem({required String turnId, required this.text, this.attachment, String? key}) : super(turnId, key);
  final String text;
  final ChatAttachment? attachment;
  @override
  String get key => _key ?? 'user:$turnId';
}

class AgentItem extends ChatItem {
  const AgentItem({required String turnId, required this.card, String? key}) : super(turnId, key);
  final ChatCard card;
  @override
  String get key => _key ?? 'agent:$turnId';
}

class TurnStep {
  const TurnStep(this.label, this.state);
  final String label;

  /// "done", "running" or "todo".
  final String state;
  factory TurnStep.fromMap(JsonMap m) => TurnStep(str(m, 'label'), str(m, 'state', 'todo'));
}

class TurnFailure {
  const TurnFailure({required this.message, this.retryable = false, this.action});
  final String message;
  final bool retryable;

  /// "OPEN_PHONE_BRAIN_SETTINGS" or "USE_DEFAULT_MODEL".
  final String? action;
  factory TurnFailure.fromMap(JsonMap m) => TurnFailure(
      message: str(m, 'message'), retryable: boolean(m, 'retryable'), action: strOrNull(m, 'action'));
}

class MediaFile {
  const MediaFile({required this.name, required this.sizeLabel, required this.mime, required this.path});
  final String name, sizeLabel, mime, path;
  factory MediaFile.fromMap(JsonMap m) => MediaFile(
      name: str(m, 'name'), sizeLabel: str(m, 'sizeLabel'), mime: str(m, 'mime'), path: str(m, 'path'));
}

class ReplyStats {
  const ReplyStats({
    this.rounds = 0,
    this.promptTokens = 0,
    this.reusedTokens = 0,
    this.outTokens = 0,
    this.prefillMs = 0,
    this.decodeMs = 0,
  });
  final int rounds, promptTokens, reusedTokens, outTokens, prefillMs, decodeMs;

  factory ReplyStats.fromMap(JsonMap m) => ReplyStats(
        rounds: integer(m, 'rounds'),
        promptTokens: integer(m, 'promptTokens'),
        reusedTokens: integer(m, 'reusedTokens'),
        outTokens: integer(m, 'outTokens'),
        prefillMs: integer(m, 'prefillMs'),
        decodeMs: integer(m, 'decodeMs'),
      );

  /// "48 tokens · 21 tok/s · 2.3 s".
  String get label {
    final total = (prefillMs + decodeMs) / 1000;
    final rate = decodeMs > 0 ? (outTokens * 1000 / decodeMs).round() : 0;
    return '$outTokens tokens · $rate tok/s · ${total.toStringAsFixed(1)} s';
  }
}

class ContactOption {
  const ContactOption({required this.name, required this.number, this.label = ''});
  final String name, number, label;
  factory ContactOption.fromMap(JsonMap m) =>
      ContactOption(name: str(m, 'name'), number: str(m, 'number'), label: str(m, 'label'));
  JsonMap toMap() => {'name': name, 'number': number, 'label': label};
}

/// The agent side of a turn. `type` picks the variant.
sealed class ChatCard {
  const ChatCard();

  static ChatCard fromMap(JsonMap m) {
    switch (str(m, 'type')) {
      case 'working':
        return WorkingCard(label: str(m, 'label'), canStop: boolean(m, 'canStop', true));
      case 'answer':
        return AnswerCard(text: str(m, 'text'), input: str(m, 'input'), moreOnScreen: boolean(m, 'moreOnScreen'));
      case 'done':
        return DoneCard(text: str(m, 'text'), collapsed: boolean(m, 'collapsed'));
      case 'status':
        return StatusCard(str(m, 'text'));
      case 'confirm':
        return ConfirmCardData.fromMap(m);
      case 'chooseContact':
        return ChooseContactCard(
          id: str(m, 'id'),
          options: listOf(m['options'], ContactOption.fromMap),
          shownAtMs: integer(m, 'shownAtMs'),
          cancelPrimary: boolean(m, 'cancelPrimary'),
        );
      case 'needsPermission':
        return NeedsPermissionCard(
          id: str(m, 'id'),
          permission: str(m, 'permission'),
          message: str(m, 'message'),
          requestSeq: integer(m, 'requestSeq'),
          shownAtMs: integer(m, 'shownAtMs'),
        );
      case 'fallback':
        return FallbackCard(message: str(m, 'message'), input: str(m, 'input'));
      case 'stream':
        return StreamCard.fromMap(m);
      default:
        return UnknownCard(m);
    }
  }
}

class WorkingCard extends ChatCard {
  const WorkingCard({this.label = '', this.canStop = true});
  final String label;
  final bool canStop;
}

class AnswerCard extends ChatCard {
  const AnswerCard({required this.text, this.input = '', this.moreOnScreen = false});
  final String text, input;
  final bool moreOnScreen;
}

class DoneCard extends ChatCard {
  const DoneCard({required this.text, this.collapsed = false});
  final String text;
  final bool collapsed;
}

class StatusCard extends ChatCard {
  const StatusCard(this.text);
  final String text;
}

class ConfirmCardData extends ChatCard {
  const ConfirmCardData({
    required this.id,
    required this.title,
    this.lines = const [],
    required this.verb,
    this.target = '',
    this.alwaysLabel,
    this.danger = false,
    this.cancelPrimary = false,
    this.voiceConfirmable = false,
    this.shownAtMs = 0,
  });

  /// The cardId (`confirm:<turn>:<n>`, `stream-` prefixed inside a stream).
  final String id;

  /// "Send text to Mom": the action and its target.
  final String title;

  /// Exactly what will be sent or done.
  final List<String> lines;

  /// "Send" -> the button reads "Send once". "Allow" when the card has no
  /// single tool call.
  final String verb;
  final String target;

  /// "Always allow texts to Mom". Present only when the action can be
  /// always-allowed; null means no Always allow button. Never on delete.
  final String? alwaysLabel;
  final bool danger, cancelPrimary, voiceConfirmable;
  final int shownAtMs;

  factory ConfirmCardData.fromMap(JsonMap m) => ConfirmCardData(
        id: str(m, 'id'),
        title: str(m, 'title'),
        lines: strings(m, 'lines'),
        verb: str(m, 'verb', 'Allow'),
        target: str(m, 'target'),
        alwaysLabel: strOrNull(m, 'alwaysLabel'),
        danger: boolean(m, 'danger'),
        cancelPrimary: boolean(m, 'cancelPrimary'),
        voiceConfirmable: boolean(m, 'voiceConfirmable'),
        shownAtMs: integer(m, 'shownAtMs'),
      );
}

/// Result of `chat.confirm`.
class ConfirmResult {
  const ConfirmResult({required this.accepted, this.saved = false, this.reason});
  final bool accepted;

  /// True when "always" saved an allow-list entry.
  final bool saved;

  /// When refused: NOT_ACTIONABLE, STALE_CARD, WRONG_KIND or NOT_ARMED.
  final String? reason;
  factory ConfirmResult.fromMap(JsonMap m) =>
      ConfirmResult(accepted: boolean(m, 'accepted'), saved: boolean(m, 'saved'), reason: strOrNull(m, 'reason'));
}

class ChooseContactCard extends ChatCard {
  const ChooseContactCard({this.id = '', required this.options, this.shownAtMs = 0, this.cancelPrimary = false});

  /// The cardId (`contact:<turn>:<n>`, `stream-` prefixed inside a stream).
  final String id;
  final List<ContactOption> options;
  final int shownAtMs;
  final bool cancelPrimary;
}

class NeedsPermissionCard extends ChatCard {
  const NeedsPermissionCard({this.id = '', required this.permission, required this.message, this.requestSeq = 0, this.shownAtMs = 0});

  /// The cardId (`perm-req:<turn>:<seq>`, `stream-` prefixed inside a stream).
  final String id;
  final String permission, message;
  final int requestSeq, shownAtMs;
}

class FallbackCard extends ChatCard {
  const FallbackCard({required this.message, this.input = ''});
  final String message, input;
}

class StreamCard extends ChatCard {
  const StreamCard({
    this.input = '',
    this.text = '',
    this.status,
    this.running = false,
    this.tainted = false,
    this.fromFile = false,
    this.moreOnScreen = false,
    this.queuedTools = 0,
    this.steps = const [],
    this.toolCard,
    this.toolCardShownAtMs = 0,
    this.failed,
    this.media = const [],
    this.stats,
    this.skillId,
    this.digest = const [],
  });

  final String input;

  /// The reply so far, as Markdown.
  final String text;
  final String? status;
  final bool running, tainted, fromFile, moreOnScreen;
  final int queuedTools;
  final List<TurnStep> steps;
  final ChatCard? toolCard;
  final int toolCardShownAtMs;
  final TurnFailure? failed;
  final List<MediaFile> media;
  final ReplyStats? stats;
  final String? skillId;

  /// "What did I miss": grouped items (messages, calendar, …) shown as
  /// cards under the reply. Empty for every other reply.
  final List<DigestSection> digest;

  factory StreamCard.fromMap(JsonMap m) => StreamCard(
        input: str(m, 'input'),
        text: str(m, 'text'),
        status: strOrNull(m, 'status'),
        running: boolean(m, 'running'),
        tainted: boolean(m, 'tainted'),
        fromFile: boolean(m, 'fromFile'),
        moreOnScreen: boolean(m, 'moreOnScreen'),
        queuedTools: integer(m, 'queuedTools'),
        steps: listOf(m['steps'], TurnStep.fromMap),
        toolCard: m['toolCard'] == null ? null : ChatCard.fromMap(asMap(m['toolCard'])),
        toolCardShownAtMs: integer(m, 'toolCardShownAtMs'),
        failed: m['failed'] == null ? null : TurnFailure.fromMap(asMap(m['failed'])),
        media: listOf(m['media'], MediaFile.fromMap),
        stats: m['stats'] == null ? null : ReplyStats.fromMap(asMap(m['stats'])),
        skillId: strOrNull(m, 'skillId'),
        digest: listOf(m['digest'], DigestSection.fromMap),
      );
}

/// One group of a "What did I miss" reply: `{kind, title, items}`.
class DigestSection {
  const DigestSection({required this.kind, required this.title, this.items = const []});

  /// "messages", "calendar", "email" or "notifications".
  final String kind;
  final String title;
  final List<DigestItem> items;
  factory DigestSection.fromMap(JsonMap m) =>
      DigestSection(kind: str(m, 'kind'), title: str(m, 'title'), items: listOf(m['items'], DigestItem.fromMap));
}

/// `{title, text, replyTo?}`: [replyTo] (a contact name) shows Reply.
class DigestItem {
  const DigestItem({required this.title, this.text = '', this.replyTo});
  final String title, text;
  final String? replyTo;
  factory DigestItem.fromMap(JsonMap m) =>
      DigestItem(title: str(m, 'title'), text: str(m, 'text'), replyTo: strOrNull(m, 'replyTo'));
}

class UnknownCard extends ChatCard {
  const UnknownCard(this.raw);
  final JsonMap raw;
}

class ChatEntry {
  const ChatEntry({required this.id, required this.title, this.updatedAt = 0, this.brain = 'phone'});
  final String id, title;
  final int updatedAt;
  final String brain;
  factory ChatEntry.fromMap(JsonMap m) => ChatEntry(
      id: str(m, 'id'), title: str(m, 'title'), updatedAt: integer(m, 'updatedAt'), brain: str(m, 'brain', 'phone'));
  JsonMap toMap() => {'id': id, 'title': title, 'updatedAt': updatedAt, 'brain': brain};
}

class AllowListEntry {
  const AllowListEntry({required this.key, required this.tool, required this.target, required this.label});
  final String key, tool, target, label;
  factory AllowListEntry.fromMap(JsonMap m) =>
      AllowListEntry(key: str(m, 'key'), tool: str(m, 'tool'), target: str(m, 'target'), label: str(m, 'label'));
  JsonMap toMap() => {'key': key, 'tool': tool, 'target': target, 'label': label};
}

class FileThumbnail {
  const FileThumbnail({this.bytes, required this.status});
  final List<int>? bytes;

  /// "ok", "tooLarge", "invalid" or "needsPermission".
  final String status;
  factory FileThumbnail.fromMap(JsonMap m) {
    final b = m['bytes'];
    return FileThumbnail(bytes: b is List ? b.cast<int>() : null, status: str(m, 'status', 'invalid'));
  }
}

// ---------------------------------------------------------------- voice

class VoiceState {
  const VoiceState({
    this.phase = 'Idle',
    this.partial = '',
    this.talkMode = false,
    this.message,
    this.readingAloud = false,
    this.bubbleConversation = false,
  });

  /// "Idle", "Listening", "Thinking" or "Speaking".
  final String phase;
  final String partial;
  final bool talkMode;
  final String? message;
  final bool readingAloud, bubbleConversation;

  factory VoiceState.fromMap(JsonMap m) => VoiceState(
        phase: str(m, 'phase', 'Idle'),
        partial: str(m, 'partial'),
        talkMode: boolean(m, 'talkMode'),
        message: strOrNull(m, 'message'),
        readingAloud: boolean(m, 'readingAloud'),
        bubbleConversation: boolean(m, 'bubbleConversation'),
      );
}

class VoiceLevels {
  const VoiceLevels(this.input, this.output);
  final double input, output;
  factory VoiceLevels.fromMap(JsonMap m) => VoiceLevels(dbl(m, 'in'), dbl(m, 'out'));
}

class DownloadState {
  const DownloadState({required this.state, this.bytes, this.total, this.error, this.message});

  /// voice.pack: "Missing", "UpdateAvailable", "Downloading", "Ready", "Failed".
  final String state;
  final int? bytes, total;

  /// On "Failed": a code ([error]) and words for the user ([message]).
  final String? error, message;
  double? get fraction => (bytes != null && total != null && total! > 0) ? bytes! / total! : null;
  factory DownloadState.fromMap(JsonMap m) => DownloadState(
      state: str(m, 'state', 'Missing'),
      bytes: intOrNull(m, 'bytes'),
      total: intOrNull(m, 'total'),
      error: strOrNull(m, 'error'),
      message: strOrNull(m, 'message'));
}

/// `voice.model` ids.
abstract final class VoiceModelIds {
  static const vad = 'VAD';
  static const asr = 'ASR_MOONSHINE_BASE_EN';
  static const tts = 'TTS_SUPERTONIC_EN';
  static const kws = 'KWS_EN';
  static const all = [vad, asr, tts, kws];
}

class VoiceModelState {
  /// [state] includes "Extracting" besides the voice.pack states.
  const VoiceModelState({required this.id, required this.state, this.bytes, this.total, this.reason, this.retryable = false});
  final String id, state;
  final int? bytes, total;
  final String? reason;
  final bool retryable;
  factory VoiceModelState.fromMap(JsonMap m) => VoiceModelState(
        id: str(m, 'id'),
        state: str(m, 'state', 'Missing'),
        bytes: intOrNull(m, 'bytes'),
        total: intOrNull(m, 'total'),
        reason: strOrNull(m, 'reason'),
        retryable: boolean(m, 'retryable'),
      );
}

class WakeWordResult {
  const WakeWordResult({required this.ok, this.needs});
  final bool ok;

  /// "mic", "screenControl" or "download".
  final String? needs;
  factory WakeWordResult.fromMap(JsonMap m) => WakeWordResult(ok: boolean(m, 'ok'), needs: strOrNull(m, 'needs'));
}

// ---------------------------------------------------------------- models

class NovaModel {
  const NovaModel({
    required this.id,
    required this.name,
    this.url = '',
    this.sizeBytes,
    this.builtIn = false,
    this.minTotalRamGb,
    this.maxContextTokens,
    this.summary,
    this.vision = false,
    this.tools = true,
    this.architecture,
    this.parameterCount,
  });

  final String id, name, url;
  final int? sizeBytes;
  final bool builtIn;
  final double? minTotalRamGb;
  final int? maxContextTokens;
  final String? summary;
  final bool vision, tools;
  final String? architecture;
  final int? parameterCount;

  factory NovaModel.fromMap(JsonMap m) => NovaModel(
        id: str(m, 'id'),
        name: str(m, 'name'),
        url: str(m, 'url'),
        sizeBytes: intOrNull(m, 'sizeBytes'),
        builtIn: boolean(m, 'builtIn'),
        minTotalRamGb: dblOrNull(m, 'minTotalRamGb'),
        maxContextTokens: intOrNull(m, 'maxContextTokens'),
        summary: strOrNull(m, 'summary'),
        vision: boolean(m, 'vision'),
        tools: boolean(m, 'tools', true),
        architecture: strOrNull(m, 'architecture'),
        parameterCount: intOrNull(m, 'parameterCount'),
      );

  JsonMap toMap() => {
        'id': id,
        'name': name,
        'url': url,
        'sizeBytes': sizeBytes,
        'builtIn': builtIn,
        'minTotalRamGb': minTotalRamGb,
        'maxContextTokens': maxContextTokens,
        'summary': summary,
        'vision': vision,
        'tools': tools,
        'architecture': architecture,
        'parameterCount': parameterCount,
      };
}

class ModelRowStatus {
  const ModelRowStatus({required this.state, this.percent, this.message});

  /// "NotDownloaded", "Downloading", "Ready" or "Error".
  final String state;
  final int? percent;
  final String? message;
  factory ModelRowStatus.fromMap(JsonMap m) =>
      ModelRowStatus(state: str(m, 'state', 'NotDownloaded'), percent: intOrNull(m, 'percent'), message: strOrNull(m, 'message'));
}

class ModelRow {
  const ModelRow({
    required this.model,
    required this.row,
    this.active = false,
    this.maybeTooBig = false,
    this.hasToken = false,
    this.memoryNeedBytes,
    this.downloadedBytes = 0,
    this.totalBytes = 0,
  });
  final NovaModel model;
  final ModelRowStatus row;
  final bool active, maybeTooBig, hasToken;
  final int? memoryNeedBytes;
  final int downloadedBytes, totalBytes;

  factory ModelRow.fromMap(JsonMap m) => ModelRow(
        model: NovaModel.fromMap(asMap(m['model'])),
        row: ModelRowStatus.fromMap(asMap(m['row'])),
        active: boolean(m, 'active'),
        maybeTooBig: boolean(m, 'maybeTooBig'),
        hasToken: boolean(m, 'hasToken'),
        memoryNeedBytes: intOrNull(m, 'memoryNeedBytes'),
        downloadedBytes: integer(m, 'downloadedBytes'),
        totalBytes: integer(m, 'totalBytes'),
      );
}

class ModelOptions {
  const ModelOptions({
    required this.contextTokens,
    required this.cpu,
    required this.temperature,
    required this.thinkingTokens,
    this.min = 512,
    this.max = 32768,
  });
  final int contextTokens;
  final bool cpu;
  final double temperature;
  final int thinkingTokens, min, max;
  factory ModelOptions.fromMap(JsonMap m) => ModelOptions(
        contextTokens: integer(m, 'contextTokens', 4096),
        cpu: boolean(m, 'cpu', true),
        temperature: dbl(m, 'temperature', 0.7),
        thinkingTokens: integer(m, 'thinkingTokens'),
        min: integer(m, 'min', 512),
        max: integer(m, 'max', 32768),
      );
}

class MemoryCheck {
  const MemoryCheck({required this.fits, this.needBytes = 0, this.likelyTooBig = false, this.belowMinRam = false});
  final bool fits;
  final int needBytes;
  final bool likelyTooBig, belowMinRam;
  factory MemoryCheck.fromMap(JsonMap m) => MemoryCheck(
        fits: boolean(m, 'fits', true),
        needBytes: integer(m, 'needBytes'),
        likelyTooBig: boolean(m, 'likelyTooBig'),
        belowMinRam: boolean(m, 'belowMinRam'),
      );
}

class AddModelResult {
  const AddModelResult({this.added, this.invalid});
  final NovaModel? added;
  final String? invalid;
  factory AddModelResult.fromMap(JsonMap m) => AddModelResult(
        added: m['added'] == null ? null : NovaModel.fromMap(asMap(m['added'])),
        invalid: strOrNull(m, 'invalid'),
      );
}

/// Token argument of `models.edit`.
sealed class TokenEdit {
  const TokenEdit();
  Object toWire();
}

class TokenKeep extends TokenEdit {
  const TokenKeep();
  @override
  Object toWire() => const {'keep': true};
}

class TokenClear extends TokenEdit {
  const TokenClear();
  @override
  Object toWire() => const {'clear': true};
}

class TokenSet extends TokenEdit {
  const TokenSet(this.token);
  final String token;
  @override
  Object toWire() => {'set': token};
}

class ModelSlot {
  const ModelSlot({this.state = 'Unloaded', this.backend, this.error, this.status = ''});

  /// "Unloaded", "Loading", "Ready" or "Failed".
  final String state;
  final String? backend, error;
  final String status;
  factory ModelSlot.fromMap(JsonMap m) => ModelSlot(
      state: str(m, 'state', 'Unloaded'), backend: strOrNull(m, 'backend'), error: strOrNull(m, 'error'), status: str(m, 'status'));
}

class ModelPrompt {
  const ModelPrompt({required this.kind, this.id});

  /// "LowSpace", "MaybeTooBig", "MeteredWarning" or "ConfirmRemove".
  final String kind;
  final String? id;
  factory ModelPrompt.fromMap(JsonMap m) => ModelPrompt(kind: str(m, 'kind'), id: strOrNull(m, 'id'));
}

class HfEntry {
  const HfEntry({required this.id, this.author, this.downloads = 0, this.likes = 0, this.raw = const {}});
  final String id;
  final String? author;
  final int downloads, likes;

  /// Every field native sent (files, sizes, the chosen file …).
  final JsonMap raw;
  factory HfEntry.fromMap(JsonMap m) => HfEntry(
      id: str(m, 'id'), author: strOrNull(m, 'author'), downloads: integer(m, 'downloads'), likes: integer(m, 'likes'), raw: m);
}

class HfState {
  const HfState({this.entries = const [], this.loading = false, this.loadingMore = false, this.error, this.query = const {}, this.nextCursor});
  final List<HfEntry> entries;
  final bool loading, loadingMore;
  final String? error;
  final JsonMap query;
  final String? nextCursor;
  factory HfState.fromMap(JsonMap m) => HfState(
        entries: listOf(m['entries'], HfEntry.fromMap),
        loading: boolean(m, 'loading'),
        loadingMore: boolean(m, 'loadingMore'),
        error: strOrNull(m, 'error'),
        query: asMap(m['query']),
        nextCursor: strOrNull(m, 'nextCursor'),
      );
}

class HostedConnection {
  const HostedConnection({this.url = '', this.model = '', this.hasKey = false});
  final String url, model;
  final bool hasKey;
  factory HostedConnection.fromMap(JsonMap m) =>
      HostedConnection(url: str(m, 'url'), model: str(m, 'model'), hasKey: boolean(m, 'hasKey'));
}

// ---------------------------------------------------------------- memory, skills, rules

class MemoryItem {
  const MemoryItem({required this.key, required this.text, this.updatedAt = 0});
  final String key, text;
  final int updatedAt;
  factory MemoryItem.fromMap(JsonMap m) =>
      MemoryItem(key: str(m, 'key'), text: str(m, 'text'), updatedAt: integer(m, 'updatedAt'));
  JsonMap toMap() => {'key': key, 'text': text, 'updatedAt': updatedAt};
}

class Skill {
  const Skill({
    required this.id,
    required this.name,
    this.description = '',
    this.tools = const [],
    this.pickable = false,
    this.hint,
  });
  final String id, name, description;
  final List<String> tools;
  final bool pickable;
  final String? hint;
  factory Skill.fromMap(JsonMap m) => Skill(
        id: str(m, 'id'),
        name: str(m, 'name'),
        description: str(m, 'description'),
        tools: strings(m, 'tools'),
        pickable: boolean(m, 'pickable'),
        hint: strOrNull(m, 'hint'),
      );
  JsonMap toMap() => {
        'id': id,
        'name': name,
        'description': description,
        'tools': tools,
        'pickable': pickable,
        'hint': hint,
      };
}

/// A scheduled rule (`ScheduledTask` plus describe, whenText, actionKey,
/// nextRunMs).
class NovaTask {
  const NovaTask({
    this.id = 0,
    this.name = '',
    required this.request,
    this.time = '',
    this.days = '',
    this.enabled = true,
    this.trigger = 'time',
    this.contact = '',
    this.app = '',
    this.windowFrom = '',
    this.windowTo = '',
    this.action = 'agent',
    this.text = '',
    this.note = '',
    this.deliver = 'notify',
    this.mode = 'auto',
    this.lastRunMs = 0,
    this.lastResult = '',
    this.describe = '',
    this.whenText = '',
    this.actionKey,
    this.nextRunMs,
  });

  final int id;

  /// The name the person gave the rule; empty: the list derives one
  /// ([ruleName] in flow 5).
  final String name;
  final String request, time, days;
  final bool enabled;
  final String trigger, contact, app, windowFrom, windowTo, action, text, note, deliver, mode;
  final int lastRunMs;
  final String lastResult, describe, whenText;
  final String? actionKey;
  final int? nextRunMs;

  bool get isTimed => trigger == 'time';

  factory NovaTask.fromMap(JsonMap m) => NovaTask(
        id: integer(m, 'id'),
        name: str(m, 'name'),
        request: str(m, 'request'),
        time: str(m, 'time'),
        days: str(m, 'days'),
        enabled: boolean(m, 'enabled', true),
        trigger: str(m, 'trigger', 'time'),
        contact: str(m, 'contact'),
        app: str(m, 'app'),
        windowFrom: str(m, 'windowFrom'),
        windowTo: str(m, 'windowTo'),
        action: str(m, 'action', 'agent'),
        text: str(m, 'text'),
        note: str(m, 'note'),
        deliver: str(m, 'deliver', 'notify'),
        mode: str(m, 'mode', 'auto'),
        lastRunMs: integer(m, 'lastRunMs'),
        lastResult: str(m, 'lastResult'),
        describe: str(m, 'describe'),
        whenText: str(m, 'whenText'),
        actionKey: strOrNull(m, 'actionKey'),
        nextRunMs: intOrNull(m, 'nextRunMs'),
      );

  JsonMap toMap() => {
        'id': id,
        'name': name,
        'request': request,
        'time': time,
        'days': days,
        'enabled': enabled,
        'trigger': trigger,
        'contact': contact,
        'app': app,
        'windowFrom': windowFrom,
        'windowTo': windowTo,
        'action': action,
        'text': text,
        'note': note,
        'deliver': deliver,
        'mode': mode,
        'lastRunMs': lastRunMs,
        'lastResult': lastResult,
        'describe': describe,
        'whenText': whenText,
        'actionKey': actionKey,
        'nextRunMs': nextRunMs,
      };

  NovaTask copyWith({bool? enabled, int? id}) =>
      NovaTask.fromMap({...toMap(), 'enabled': ?enabled, 'id': ?id});
}

class RuleCheck {
  const RuleCheck({this.task, this.ask});
  final NovaTask? task;

  /// A question to ask before the rule can be saved.
  final String? ask;
  factory RuleCheck.fromMap(JsonMap m) =>
      RuleCheck(task: m['task'] == null ? null : NovaTask.fromMap(asMap(m['task'])), ask: strOrNull(m, 'ask'));
}

class SuggestedRule {
  const SuggestedRule({required this.title, this.description = '', this.request, this.time = '', this.days = ''});
  final String title, description;
  final String? request;
  final String time, days;
  factory SuggestedRule.fromMap(JsonMap m) => SuggestedRule(
      title: str(m, 'title'),
      description: str(m, 'description'),
      request: strOrNull(m, 'request'),
      time: str(m, 'time'),
      days: str(m, 'days'));
}

class RuleRun {
  /// [status]: "Done", "Waiting" or "Failed".
  const RuleRun({required this.atMs, required this.status, this.label = '', this.text = '', this.canSend = false});
  final int atMs;
  final String status, label, text;
  final bool canSend;
  factory RuleRun.fromMap(JsonMap m) => RuleRun(
      atMs: integer(m, 'atMs'), status: str(m, 'status'), label: str(m, 'label'), text: str(m, 'text'), canSend: boolean(m, 'canSend'));
  JsonMap toMap() => {'atMs': atMs, 'status': status, 'label': label, 'text': text, 'canSend': canSend};
}

// ---------------------------------------------------------------- permissions, activity, screen

class PermStatus {
  const PermStatus({
    this.contacts = false,
    this.calendar = false,
    this.microphone = false,
    this.files = false,
    this.showNotifications = false,
    this.readNotifications = false,
    this.screenControl = false,
    this.shizuku,
    this.supported = true,
    this.present = allKeys,
  });

  static const Set<String> allKeys = {
    'contacts',
    'calendar',
    'microphone',
    'files',
    'showNotifications',
    'readNotifications',
    'screenControl',
    'shizuku',
  };

  final bool contacts, calendar, microphone, files, showNotifications, readNotifications, screenControl;
  final bool? shizuku;

  /// False when `perm.*` is unavailable on this platform.
  final bool supported;

  /// Keys present in the native `perm.status` map. Platforms omit keys that
  /// do not exist there (for example Android-only keys on Apple).
  final Set<String> present;

  bool has(String key) => present.contains(key);

  factory PermStatus.fromMap(JsonMap m) => PermStatus(
        contacts: boolean(m, 'contacts'),
        calendar: boolean(m, 'calendar'),
        microphone: boolean(m, 'microphone'),
        files: boolean(m, 'files'),
        showNotifications: boolean(m, 'showNotifications'),
        readNotifications: boolean(m, 'readNotifications'),
        screenControl: boolean(m, 'screenControl'),
        shizuku: m['shizuku'] is bool ? m['shizuku'] as bool : null,
        supported: boolean(m, 'supported', true),
        present: {for (final k in m.keys) if (allKeys.contains(k)) k},
      );
}

class PermRequestResult {
  const PermRequestResult({required this.granted, this.openedSettings = false});
  final bool granted, openedSettings;
  factory PermRequestResult.fromMap(JsonMap m) =>
      PermRequestResult(granted: boolean(m, 'granted'), openedSettings: boolean(m, 'openedSettings'));
}

class ActivityEntry {
  const ActivityEntry({
    required this.atMs,
    required this.kind,
    required this.title,
    this.result = '',
    this.chatId,
    this.ruleId,
    this.text,
    this.source,
    this.steps = const [],
  });
  final int atMs;

  /// "turn", "rule" or "tool".
  final String kind;
  final String title, result;

  /// A turn's chat, or a rule run's rule and text.
  final String? chatId;
  final int? ruleId;
  final String? text;

  /// Where it started: "chat", "bubble" or "rule" (proposed; absent today,
  /// then [kind] decides).
  final String? source;

  /// What it did, in order ("Opened WhatsApp", "Sent “Goodnight Mom”")
  /// (proposed; absent today).
  final List<String> steps;
  factory ActivityEntry.fromMap(JsonMap m) => ActivityEntry(
        atMs: integer(m, 'atMs'),
        kind: str(m, 'kind', 'turn'),
        title: str(m, 'title'),
        result: str(m, 'result'),
        chatId: strOrNull(m, 'chatId'),
        ruleId: intOrNull(m, 'ruleId'),
        text: strOrNull(m, 'text'),
        source: strOrNull(m, 'source'),
        steps: strings(m, 'steps'),
      );
  JsonMap toMap() => {
        'atMs': atMs,
        'kind': kind,
        'title': title,
        'result': result,
        'chatId': ?chatId,
        'ruleId': ?ruleId,
        'text': ?text,
        'source': ?source,
        if (steps.isNotEmpty) 'steps': steps,
      };
}

class ScreenState {
  const ScreenState({
    this.enabled = false,
    this.connected = false,
    this.frontPackage,
    this.frontLabel,
    this.task,
    this.step,
    this.handBack,
    this.supported = true,
  });
  final bool enabled, connected;
  final String? frontPackage;

  /// The front app's name ("Example Bank") when native knows it (proposed).
  final String? frontLabel;

  /// What the running task is doing now ("Picking the 8 pm table…"); null
  /// when no task runs. `task` is `{label, step?, app?, goal?, handBack?}`
  /// (or a plain string from older hosts).
  final String? task;

  /// The step number of the running task (from 1; null before the first action).
  final int? step;

  /// Set when the task paused for the user (a login, a code, a payment).
  final ScreenHandBack? handBack;
  final bool supported;
  factory ScreenState.fromMap(JsonMap m) {
    final t = m['task'];
    final tm = t is Map ? asMap(t) : null;
    final hb = tm?['handBack'] ?? m['handBack'];
    return ScreenState(
      enabled: boolean(m, 'enabled'),
      connected: boolean(m, 'connected'),
      frontPackage: strOrNull(m, 'frontPackage'),
      frontLabel: strOrNull(m, 'frontLabel'),
      task: tm != null ? strOrNull(tm, 'label') : strOrNull(m, 'task'),
      step: tm != null ? intOrNull(tm, 'step') : intOrNull(m, 'step'),
      handBack: hb is Map ? ScreenHandBack.fromMap(asMap(hb)) : null,
      supported: boolean(m, 'supported', true),
    );
  }
}

/// A screen task paused for the user (`task.handBack`).
class ScreenHandBack {
  const ScreenHandBack({required this.title, required this.message, this.reason});

  /// "SignIn", "Code" or "Payment" when reported by native.
  final String? reason;

  /// "Your turn: sign in".
  final String title;

  /// "This app wants your password. …"
  final String message;
  factory ScreenHandBack.fromMap(JsonMap m) => ScreenHandBack(
        reason: strOrNull(m, 'reason'),
        title: str(m, 'title'),
        message: str(m, 'message'),
      );
}
