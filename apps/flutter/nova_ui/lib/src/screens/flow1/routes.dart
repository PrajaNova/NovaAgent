// Flow 1 · First run: Welcome -> Choose a model -> (Not enough memory) -> Downloading -> Voice setup -> Home
//
// This file belongs to the flow 1 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import 'home_screen.dart';
import '../placeholder.dart';

List<NovaRoute> flow1Routes() => [
      NovaRoute(
        name: 'Welcome',
        title: 'Welcome',
        flow: 1,
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Welcome', flow: 1, shell: false, note: 'Full-screen moment, no sidebar. 480-520px column.'),
      ),
      NovaRoute(
        name: 'ChooseModel',
        title: 'Choose a model',
        flow: 1,
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Choose a model', flow: 1, shell: false, note: 'Full-screen moment. Rows from models.rows; models.memoryCheck before download.'),
      ),
      NovaRoute(
        name: 'LowMemory',
        title: 'Not enough memory',
        flow: 1,
        screen: 'ChooseModel',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Not enough memory', flow: 1, shell: false, note: 'A state of Choose a model (models.memoryCheck says it does not fit).'),
      ),
      NovaRoute(
        name: 'Download',
        title: 'Downloading',
        flow: 1,
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Downloading', flow: 1, shell: false, note: 'Progress from models.rows (downloadedBytes/totalBytes) with NovaProgress.'),
      ),
      NovaRoute(
        name: 'VoiceSetup',
        title: 'Voice setup',
        flow: 1,
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Voice setup', flow: 1, shell: false, note: 'voice.pack topic; voice.pack.download.'),
      ),
      NovaRoute(
        name: 'Main',
        title: 'Home',
        flow: 1,
        builder: (_) => const HomeScreen(),
      ),
    ];
