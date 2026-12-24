// Flow 7 · Settings: Settings -> Models -> Add by link; Hosted model; Voice; Always allowed; Phone controls; Skills
//
// This file belongs to the flow 7 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../placeholder.dart';
import 'always_allowed_screen.dart';
import 'phone_controls_screen.dart';
import 'settings_screen.dart';
import 'skills_screen.dart';
import 'voice_settings_screen.dart';
import '../../widgets/nav_panel.dart';

List<NovaRoute> flow7Routes() => [
      NovaRoute(
        name: 'Settings',
        title: 'Settings',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const SettingsScreen(),
      ),
      NovaRoute(
        name: 'ModelSettings',
        title: 'Models (search)',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Models (search)', flow: 7, note: 'models.rows, hf.state, hf.search. Warn that on some phones the GPU gives worse answers.'),
      ),
      NovaRoute(
        name: 'ModelDetail',
        title: 'Model details',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Model details', flow: 7, note: 'models.options.get/set, models.memoryCheck.'),
      ),
      NovaRoute(
        name: 'AddModelLink',
        title: 'Add a model by link',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Add a model by link', flow: 7, note: 'models.add -> {added} or {invalid}.'),
      ),
      NovaRoute(
        name: 'HostedModel',
        title: 'Hosted model',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PlaceholderScreen(title: 'Hosted model', flow: 7, note: 'hosted.get/save/remove. The key goes to native only.'),
      ),
      NovaRoute(
        name: 'VoiceSettings',
        title: 'Voice settings',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const VoiceSettingsScreen(),
      ),
      NovaRoute(
        name: 'AlwaysAllowed',
        title: 'Always allowed',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const AlwaysAllowedScreen(),
      ),
      NovaRoute(
        name: 'PhoneControls',
        title: 'Phone controls',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const PhoneControlsScreen(),
      ),
      NovaRoute(
        name: 'Skills',
        title: 'Skills',
        flow: 7,
        nav: NovaDestination.settings,
        builder: (_) => const SkillsScreen(),
      ),
    ];
