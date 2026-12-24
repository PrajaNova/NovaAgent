// Flow 6 · Chats and memory: Menu -> Search chats; Memory -> Add a memory; Memory empty
//
// This file belongs to the flow 6 screen agent. Boards that are states of
// one real screen share `screen` and the same widget, with `preview`
// putting the FakeHost into that state.
import '../../app/route.dart';
import '../../widgets/nav_panel.dart';
import '../flow1/home_screen.dart';
import 'add_memory_screen.dart';
import 'memory_screen.dart';
import 'search_chats_screen.dart';

List<NovaRoute> flow6Routes() => [
  NovaRoute(
    name: 'SearchChats',
    title: 'Search chats',
    flow: 6,
    nav: NovaDestination.searchChats,
    preview: (h) => searchPreviewQuery[h] = 'timer',
    note: 'chat.search (debounced; optional `snippet` per item) and chat.open.',
    builder: (_) => const SearchChatsScreen(),
  ),
  NovaRoute(
    name: 'Memory',
    title: 'Memory',
    flow: 6,
    nav: NovaDestination.memory,
    note: 'memory.list topic; memory.forget with an Undo snackbar (memory.add).',
    builder: (_) => const MemoryScreen(),
  ),
  NovaRoute(
    name: addMemoryRoute,
    title: 'Add a memory',
    flow: 6,
    nav: NovaDestination.memory,
    note: 'A page over Memory: memory.add.',
    builder: (_) => const AddMemoryScreen(),
  ),
  NovaRoute(
    name: 'MemoryEmpty',
    title: 'Memory, empty',
    flow: 6,
    screen: 'Memory',
    nav: NovaDestination.memory,
    preview: (h) => h.setMemories(const []),
    builder: (_) => const MemoryScreen(),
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
