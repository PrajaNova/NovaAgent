// Flow 6 · Chats and memory: Menu -> Search chats; Memory -> Memory empty
//
// This file belongs to the flow 6 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../flow1/home_screen.dart';
import '../placeholder.dart';
import '../../widgets/nav_panel.dart';

List<NovaRoute> flow6Routes() => [
      NovaRoute(
        name: 'SearchChats',
        title: 'Search chats',
        flow: 6,
        builder: (_) => const PlaceholderScreen(title: 'Search chats', flow: 6, note: 'chat.search; chat.open.'),
      ),
      NovaRoute(
        name: 'Memory',
        title: 'Memory',
        flow: 6,
        nav: NovaDestination.memory,
        builder: (_) => const PlaceholderScreen(title: 'Memory', flow: 6, note: 'memory.list topic; memory.forget.'),
      ),
      NovaRoute(
        name: 'AddMemory',
        title: 'Add a memory',
        flow: 6,
        screen: 'Memory',
        nav: NovaDestination.memory,
        builder: (_) => const PlaceholderScreen(title: 'Add a memory', flow: 6, note: 'memory.add.'),
      ),
      NovaRoute(
        name: 'MemoryEmpty',
        title: 'Memory, empty',
        flow: 6,
        screen: 'Memory',
        nav: NovaDestination.memory,
        preview: (h) => h.setMemories(const []),
        builder: (_) => const PlaceholderScreen(title: 'Memory, empty', flow: 6, note: 'Memory with an empty list: NovaEmptyState.'),
      ),
      NovaRoute(
        name: 'Menu',
        title: 'Menu',
        flow: 6,
        screen: 'Main',
        drawerOpen: true,
        note: 'Phone: the drawer open over Home. Desktop shows the same content as the sidebar.',
        builder: (_) => const HomeScreen(),
      ),
    ];
