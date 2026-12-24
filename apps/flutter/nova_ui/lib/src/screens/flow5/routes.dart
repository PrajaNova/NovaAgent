// Flow 5 · Scheduled rules: Rules -> New rule -> Rule history
//
// This file belongs to the flow 5 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../placeholder.dart';
import '../../widgets/nav_panel.dart';

List<NovaRoute> flow5Routes() => [
      NovaRoute(
        name: 'Scheduled',
        title: 'Scheduled rules',
        flow: 5,
        nav: NovaDestination.scheduled,
        builder: (_) => const PlaceholderScreen(title: 'Scheduled rules', flow: 5, note: 'rules.list topic, rules.setEnabled, rules.suggested.'),
      ),
      NovaRoute(
        name: 'RuleEditor',
        title: 'New rule',
        flow: 5,
        nav: NovaDestination.scheduled,
        builder: (_) => const PlaceholderScreen(title: 'New rule', flow: 5, note: 'rules.check then rules.add / rules.update.'),
      ),
      NovaRoute(
        name: 'RuleHistory',
        title: 'Rule history',
        flow: 5,
        nav: NovaDestination.scheduled,
        builder: (_) => const PlaceholderScreen(title: 'Rule history', flow: 5, note: 'rules.runs topic (arg id), rules.sendWaiting.'),
      ),
    ];
