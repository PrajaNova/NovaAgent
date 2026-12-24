// Flow 4 · Screen control: Turn on -> Task running (Stop) -> Your turn at a login -> Activity
//
// ScreenControlOn is its own screen (also the startup prompt). TaskRunning
// and HandBack are two states of one screen (ScreenTask, from screen.state);
// their previews put a task into the FakeHost.
import '../../app/route.dart';
import '../../widgets/nav_panel.dart';
import 'activity_screen.dart';
import 'screen_control_screen.dart';
import 'screen_task_screen.dart';

List<NovaRoute> flow4Routes() => [
      NovaRoute(
        name: screenControlRoute,
        title: 'Turn on screen control',
        flow: 4,
        screen: 'ScreenControl',
        shell: false,
        builder: (_) => const ScreenControlScreen(),
      ),
      NovaRoute(
        name: 'TaskRunning',
        title: 'Task running',
        flow: 4,
        screen: 'ScreenTask',
        shell: false,
        preview: (h) => h.setScreenTask({'label': 'Picking the 8 pm table…', 'step': 3}),
        builder: (_) => const ScreenTaskScreen(),
      ),
      NovaRoute(
        name: 'HandBack',
        title: 'Your turn (hand back)',
        flow: 4,
        screen: 'ScreenTask',
        shell: false,
        preview: (h) => h.setScreenTask({
          'label': 'Signing in',
          'step': 4,
          'handBack': {
            'reason': 'SignIn',
            'title': 'Your turn: sign in',
            'message': 'This app wants your password. NovaAgent never types passwords, codes or card numbers. '
                'Sign in yourself, then tap Continue.',
          },
        }),
        builder: (_) => const ScreenTaskScreen(),
      ),
      NovaRoute(
        name: 'Activity',
        title: 'Activity',
        flow: 4,
        nav: NovaDestination.activity,
        builder: (_) => const ActivityScreen(),
      ),
    ];
