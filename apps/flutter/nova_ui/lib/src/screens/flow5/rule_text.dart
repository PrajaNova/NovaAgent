// The words of the Scheduled screens for a rule and its runs, and the rule
// editor's form. Mirrors apps/android/.../settings/RuleText.kt, RuleForm.kt
// and ScheduledTask.kt (days), so every platform says the same thing.
import '../../host/models.dart';

/// Monday first, as `DateTime.weekday` 1..7.
const kDayShort = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const _dayTitle = ['Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday', 'Sunday'];
const _dayLong = ['monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday', 'sunday'];

/// The days a `days` string names, as indexes 0 (Mon) .. 6 (Sun).
/// Accepts "daily", "weekdays", "weekends" or a comma list of day names.
Set<int> parseDays(String days) {
  switch (days.trim().toLowerCase()) {
    case '' || 'daily':
      return {0, 1, 2, 3, 4, 5, 6};
    case 'weekdays':
      return {0, 1, 2, 3, 4};
    case 'weekends':
      return {5, 6};
  }
  final out = <int>{};
  for (final part in days.split(',')) {
    final p = part.trim().toLowerCase();
    if (p.length < 3) continue;
    final i = _dayLong.indexWhere((d) => d.startsWith(p.substring(0, 3)));
    if (i >= 0) out.add(i);
  }
  return out;
}

/// The `days` string native stores for [selected] (ScheduledTask.formatDays).
String formatDays(Set<int> selected) {
  final s = selected.toList()..sort();
  final k = s.join();
  if (k == '0123456') return 'daily';
  if (k == '01234') return 'weekdays';
  if (k == '56') return 'weekends';
  return [for (final i in s) _dayLong[i]].join(',');
}

/// "Every day", "Weekdays", "Weekends", "Every Mon" or "Mon, Wed".
String daysText(String days) {
  final set = parseDays(days);
  final k = (set.toList()..sort()).join();
  if (k == '0123456') return 'Every day';
  if (k == '01234') return 'Weekdays';
  if (k == '56') return 'Weekends';
  final names = [for (final i in set.toList()..sort()) kDayShort[i]];
  if (names.length == 1) return 'Every ${names.single}';
  return names.join(', ');
}

/// True when the rule sends something to someone (so "Ask me first" applies).
bool ruleSends(String action, String deliver) => action != 'agent' || deliver != 'notify';

/// What the rule does, as its name in the list.
String ruleName(NovaTask t) {
  if (t.name.trim().isNotEmpty) return t.name.trim();
  if (t.action == 'send_text' && !t.isTimed) return 'Reply to ${t.contact}: “${t.text}”';
  if (t.action == 'send_text') return 'Message ${t.contact}: “${t.text}”';
  if (t.action == 'write_reply') return 'Reply to ${t.contact}';
  final r = t.request.trim();
  return r.isEmpty ? 'A task' : r[0].toUpperCase() + r.substring(1);
}

/// When it runs: "Every day at 22:00 · WhatsApp", "When Mom messages, 22:00 to 08:00".
String ruleWhen(NovaTask t) {
  final String start;
  if (t.isTimed) {
    start = '${daysText(t.days)} at ${t.time}${t.action != 'agent' || t.deliver != 'notify' ? ' · WhatsApp' : ''}';
  } else {
    start = t.windowFrom.isEmpty ? 'When ${t.contact} messages' : 'When ${t.contact} messages, ${t.windowFrom} to ${t.windowTo}';
  }
  return t.mode == 'ask_me' ? '$start · Ask me first' : start;
}

/// "Today at 22:00", "Tomorrow at 07:00", "Monday at 07:00" (or weekday + date beyond a week).
String nextRunTime(NovaTask t, DateTime now) {
  final ms = t.nextRunMs;
  if (ms == null || ms <= 0) return '';
  final at = DateTime.fromMillisecondsSinceEpoch(ms);
  final d = DateTime(at.year, at.month, at.day).difference(DateTime(now.year, now.month, now.day)).inDays;
  final day = switch (d) {
    0 => 'Today',
    1 => 'Tomorrow',
    _ when d > 1 && d < 7 => _dayTitle[at.weekday - 1],
    _ => '${_dayTitle[at.weekday - 1]}, ${at.day} ${_months[at.month - 1]}',
  };
  return '$day at ${hhmm(at)}';
}

/// Third line on a list card: "Next: Tomorrow at 07:00", "Waits for Mom's next message", or paused.
String ruleMeta(NovaTask t, DateTime now) {
  if (!t.enabled) return 'Paused. Turn it on to run again.';
  if (!t.isTimed) return t.contact.isEmpty ? 'Waits for the next message' : "Waits for ${t.contact}'s next message";
  final next = nextRunTime(t, now);
  return next.isNotEmpty ? 'Next: $next' : '';
}

/// The "Next run: ..." row on a rule's page.
String ruleNextText(NovaTask t, DateTime now) {
  if (!t.enabled) return 'Paused';
  if (!t.isTimed) {
    return t.windowFrom.isEmpty ? 'Runs when ${t.contact} messages' : 'Runs when ${t.contact} messages, ${t.windowFrom} to ${t.windowTo}';
  }
  final next = nextRunTime(t, now);
  return next.isNotEmpty ? 'Next run: $next' : 'Next run: ${daysText(t.days)} at ${t.time}';
}

/// Sorts enabled rules by `nextRunMs`, with message rules (null) after timed ones.
int compareNextRun(NovaTask a, NovaTask b) {
  final an = a.nextRunMs;
  final bn = b.nextRunMs;
  if (an != null && bn != null) {
    final c = an.compareTo(bn);
    if (c != 0) return c;
  } else if (an != null) {
    return -1;
  } else if (bn != null) {
    return 1;
  }
  return a.id.compareTo(b.id);
}

/// Summary row: "Each time it".
String ruleEachTime(NovaTask t) => switch (t.action) {
  'send_text' => 'Sends “${t.text}”',
  'write_reply' => 'Writes a reply: ${t.note}',
  _ => t.request,
};

/// Summary row: "Tells you".
String ruleTellsYou(NovaTask t) {
  final base = t.isTimed ? 'Every time' : 'When ${t.contact} messages on WhatsApp';
  return t.mode == 'ask_me' ? '$base, after your tap' : base;
}

/// Summary row: "Answer goes to".
String ruleAnswerTo(NovaTask t) {
  if (t.action == 'agent') {
    return t.deliver == 'notify' || t.deliver.isEmpty ? 'Notification' : '${t.deliver} on WhatsApp';
  }
  return t.contact.isEmpty ? 'Notification' : '${t.contact} on WhatsApp';
}

/// Summary row: "On its own it can".
String ruleCanDo(NovaTask t) {
  if (!ruleSends(t.action, t.deliver)) return 'Read what it needs. It never sends anything.';
  if (t.action == 'write_reply') return 'Write and send one reply to ${t.contact}, at most once every 15 minutes.';
  final target = t.action == 'agent' ? t.deliver : t.contact;
  return 'Send this one message to $target${t.mode == 'ask_me' ? ', only after you tap Send' : ''}.';
}

String hhmm(DateTime t) => '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}';

const _months = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/// Days between [at]'s date and [now]'s date (0 today, 1 yesterday).
int daysAgo(DateTime at, DateTime now) => DateTime(now.year, now.month, now.day).difference(DateTime(at.year, at.month, at.day)).inDays;

/// "Today", "Yesterday", "Tue" (this week) or "12 Dec".
String runDay(DateTime at, DateTime now, {bool lower = false}) {
  final d = daysAgo(at, now);
  final s = switch (d) {
    0 => 'Today',
    1 => 'Yesterday',
    _ when d > 1 && d < 7 => kDayShort[at.weekday - 1],
    _ => '${at.day} ${_months[at.month - 1]}',
  };
  return lower && d <= 1 ? s.toLowerCase() : s;
}

/// A run's time line: "Today, 07:00".
String runTime(RuleRun r, DateTime now) {
  final at = DateTime.fromMillisecondsSinceEpoch(r.atMs);
  return '${runDay(at, now)}, ${hhmm(at)}';
}

/// Copy a task with some fields changed.
NovaTask taskWith(NovaTask t, JsonMap changes) => NovaTask.fromMap({...t.toMap(), ...changes});

/// What the rule does, as the editor shows it. "brief" and "task" are both
/// `action: agent`; a brief goes to a notification, a task may send its
/// result to a contact.
enum RuleWhat { sendText, writeReply, task, brief }

/// The rule editor's fields (RuleForm.kt). [toArgs] is what `rules.check`
/// takes.
class RuleFormData {
  RuleFormData({
    this.name = '',
    this.trigger = 'time',
    this.time = '07:00',
    this.days = 'daily',
    this.contact = '',
    this.windowFrom = '',
    this.windowTo = '',
    this.what = RuleWhat.sendText,
    this.text = '',
    this.note = '',
    this.request = '',
    this.deliverTo = '',
    this.askMe = false,
  });

  /// Optional; empty sends no `name` and the list derives one.
  String name;
  String trigger, time, days, contact, windowFrom, windowTo;
  RuleWhat what;
  String text, note, request;

  /// A "do a task" rule's result goes to this contact; empty = notification.
  String deliverTo;
  bool askMe;

  bool get isTimed => trigger == 'time';

  String get action => switch (what) {
    RuleWhat.sendText => 'send_text',
    RuleWhat.writeReply => 'write_reply',
    _ => 'agent',
  };

  String get deliver => what == RuleWhat.task && deliverTo.trim().isNotEmpty ? deliverTo.trim() : 'notify';

  bool get sends => ruleSends(action, deliver);

  /// A message starts it, or it sends the same words to someone.
  bool get needsContact => !isTimed || what == RuleWhat.sendText;

  /// Switches what starts the rule; a written reply only exists for
  /// messages, so a timed rule sends words instead.
  void setTrigger(String t) {
    trigger = t;
    if (t == 'time') {
      if (what == RuleWhat.writeReply) what = RuleWhat.sendText;
      windowFrom = '';
      windowTo = '';
    }
  }

  /// Picks what the rule does; a written reply needs a message to start it.
  void setWhat(RuleWhat w) {
    what = w;
    if (w == RuleWhat.writeReply) trigger = 'message';
  }

  factory RuleFormData.fromTask(NovaTask t) => RuleFormData(
    name: t.name,
    trigger: t.trigger,
    time: t.time.isEmpty ? '07:00' : t.time,
    days: t.days.isEmpty ? 'daily' : t.days,
    contact: t.contact,
    windowFrom: t.windowFrom,
    windowTo: t.windowTo,
    what: switch (t.action) {
      'send_text' => RuleWhat.sendText,
      'write_reply' => RuleWhat.writeReply,
      _ => t.deliver == 'notify' ? RuleWhat.brief : RuleWhat.task,
    },
    text: t.text,
    note: t.note,
    request: t.request,
    deliverTo: t.deliver == 'notify' ? '' : t.deliver,
    askMe: t.mode == 'ask_me',
  );

  /// The `rules.check` args (the fields native's RulesBridge reads).
  JsonMap toArgs() => {
    if (name.trim().isNotEmpty) 'name': name.trim(),
    'trigger': trigger,
    'time': isTimed ? time : '',
    'days': isTimed ? days : '',
    'contact': needsContact ? contact.trim() : '',
    'windowFrom': isTimed ? '' : windowFrom,
    'windowTo': isTimed ? '' : windowTo,
    'action': action,
    'text': what == RuleWhat.sendText ? text.trim() : '',
    'note': what == RuleWhat.writeReply ? note.trim() : '',
    'request': action == 'agent' ? request.trim() : '',
    'deliver': deliver,
    'mode': sends && askMe ? 'ask_me' : 'auto',
  };
}
