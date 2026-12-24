// Flow 4 · Screen control: Turn on -> Task running (Stop) -> Your turn at a login -> Activity
//
// This file belongs to the flow 4 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../placeholder.dart';
import '../../widgets/nav_panel.dart';

List<NovaRoute> flow4Routes() => [
      NovaRoute(
        name: 'ScreenControlOn',
        title: 'Turn on screen control',
        flow: 4,
        screen: 'ScreenControl',
        builder: (_) => const PlaceholderScreen(title: 'Turn on screen control', flow: 4, note: 'perm.openSettings accessibility; screen.state topic.'),
      ),
      NovaRoute(
        name: 'TaskRunning',
        title: 'Task running',
        flow: 4,
        screen: 'ScreenControl',
        builder: (_) => const PlaceholderScreen(title: 'Task running', flow: 4, note: 'screen.state task; screen.stop.'),
      ),
      NovaRoute(
        name: 'HandBack',
        title: 'Your turn (hand back)',
        flow: 4,
        screen: 'ScreenControl',
        builder: (_) => const PlaceholderScreen(title: 'Your turn (hand back)', flow: 4, note: 'Hand back at a login: the user types, NovaAgent never does.'),
      ),
      NovaRoute(
        name: 'Activity',
        title: 'Activity',
        flow: 4,
        nav: NovaDestination.activity,
        builder: (_) => const PlaceholderScreen(title: 'Activity', flow: 4, note: 'activity.list with NovaTag outcomes.'),
      ),
    ];
