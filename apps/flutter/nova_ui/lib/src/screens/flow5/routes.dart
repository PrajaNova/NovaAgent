// Flow 5 · Scheduled rules: Rules -> New rule -> Rule history
//
// This file belongs to the flow 5 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../../host/models.dart';
import '../../widgets/nav_panel.dart';
import 'rule_editor_screen.dart';
import 'rule_history_screen.dart';
import 'scheduled_screen.dart';

List<NovaRoute> flow5Routes() => [
  NovaRoute(name: Flow5Routes.scheduled, title: 'Scheduled rules', flow: 5, nav: NovaDestination.scheduled, builder: (_) => const ScheduledScreen()),
  NovaRoute(
    name: Flow5Routes.editor,
    title: 'New rule',
    flow: 5,
    nav: NovaDestination.scheduled,
    // The canvas shows a new "send the same words" rule being filled in.
    preview: (h) => h.previewArguments = const NovaTask(request: '', time: '22:00', days: 'daily', action: 'send_text', contact: 'Mom', text: 'Goodnight Mom'),
    builder: (_) => const RuleEditorScreen(),
  ),
  NovaRoute(
    name: Flow5Routes.history,
    title: 'Rule history',
    flow: 5,
    nav: NovaDestination.scheduled,
    // The canvas opens "Goodnight text to Mom" (example rule 2).
    preview: (h) => h.previewArguments = 2,
    builder: (_) => const RuleHistoryScreen(),
  ),
];
