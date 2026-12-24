// Flow 7 · Settings: Settings -> Models -> Add by link; Hosted model; Voice; Always allowed; Phone controls; Skills
//
// This file belongs to the flow 7 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../placeholder.dart';
import '../../widgets/nav_panel.dart';
import 'routes_models.dart';

List<NovaRoute> flow7Routes() => [
      NovaRoute(
        name: 'Settings',
        title: 'Settings',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Settings', flow: 7, note: 'Desktop: 200px section list + detail pane, 40px apart.'),
      ),
      NovaRoute(
        name: 'VoiceSettings',
        title: 'Voice settings',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Voice settings', flow: 7, note: 'settings.set voice*; voice.voices; voice.previewVoice.'),
      ),
      NovaRoute(
        name: 'AlwaysAllowed',
        title: 'Always allowed',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Always allowed', flow: 7, note: 'allowList.list / allowList.remove.'),
      ),
      NovaRoute(
        name: 'PhoneControls',
        title: 'Phone controls',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Phone controls', flow: 7, note: 'perm.status topic, perm.request, perm.openSettings. Android only.'),
      ),
      NovaRoute(
        name: 'Skills',
        title: 'Skills',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Skills', flow: 7, note: 'skills.list.'),
      ),
      ...flow7ModelRoutes(),
    ];
