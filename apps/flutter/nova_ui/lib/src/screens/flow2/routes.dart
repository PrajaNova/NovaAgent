// Flow 2 · Ask and act: Home -> Chat -> Working -> confirm; + Add -> File attached -> File made; Model for this chat; Delete; What did I miss
//
// This file belongs to the flow 2 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import 'chat_screen.dart';
import '../placeholder.dart';

List<NovaRoute> flow2Routes() => [
      NovaRoute(
        name: 'Chat',
        title: 'Chat with confirm card',
        flow: 2,
        preview: (h) => h.showChat('c1'),
        builder: (_) => const ChatScreen(),
      ),
      NovaRoute(
        name: 'Working',
        title: 'Working on it',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c2'),
        note: 'Chat screen while a turn runs: StepList + Working composer.',
        builder: (_) => const ChatScreen(),
      ),
      NovaRoute(
        name: 'PlusMenu',
        title: 'Add to a chat',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c1'),
        builder: (_) => const PlaceholderScreen(title: 'Add to a chat', flow: 2, note: 'The + sheet over the chat (showNovaSheet): photo, file, camera -> attach.pick.'),
      ),
      NovaRoute(
        name: 'FileAttached',
        title: 'File attached',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h..showChat('c2')..attachExample(),
        note: 'Chat with ChatState.attachment shown in the composer.',
        builder: (_) => const ChatScreen(),
      ),
      NovaRoute(
        name: 'FileMade',
        title: 'File made',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c2'),
        builder: (_) => const PlaceholderScreen(title: 'File made', flow: 2, note: 'Chat with StreamCard.media -> FileCard (files.open / files.share).'),
      ),
      NovaRoute(
        name: 'ModelPicker',
        title: 'Model for this chat',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c1'),
        builder: (_) => const PlaceholderScreen(title: 'Model for this chat', flow: 2, note: 'Sheet over the chat: chat.setBrain phone/hosted.'),
      ),
      NovaRoute(
        name: 'DeleteConfirm',
        title: 'Delete confirm',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c4'),
        note: 'Danger confirm card (no Always allow), or the Delete chat dialog.',
        builder: (_) => const ChatScreen(),
      ),
      NovaRoute(
        name: 'Missed',
        title: 'What did I miss',
        flow: 2,
        screen: 'Chat',
        preview: (h) => h.showChat('c3'),
        note: 'Tainted turn: actions after it ask first.',
        builder: (_) => const ChatScreen(),
      ),
    ];
