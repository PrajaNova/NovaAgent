// Flow 2 · Ask and act: Home -> Chat -> Working -> confirm; + Add -> File attached -> File made; Model for this chat; Delete; What did I miss
//
// Boards that are states of one real screen share `screen` and the same
// widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import 'chat_screen.dart';

List<NovaRoute> flow2Routes() => [
  NovaRoute(name: 'Chat', title: 'Chat with confirm card', flow: 2, preview: (h) => h.showChat('c1'), builder: (_) => const ChatScreen()),
  NovaRoute(
    name: 'Working',
    title: 'Working on it',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showChat('c2'),
    note: 'Chat while a turn runs: steps + the Working composer with Stop.',
    builder: (_) => const ChatScreen(),
  ),
  NovaRoute(
    name: 'PlusMenu',
    title: 'Add to a chat',
    flow: 2,
    screen: 'Main',
    preview: (h) => h.clearChat(),
    note: 'Home with the + menu open: Add files (attach.pick), Phone tools, Skills.',
    builder: (_) => const PlusMenuScreen(),
  ),
  NovaRoute(
    name: 'FileAttached',
    title: 'File attached',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showFileAttachedExample(),
    note: 'A new chat with ChatState.attachment in the composer.',
    builder: (_) => const ChatScreen(),
  ),
  NovaRoute(
    name: 'FileMade',
    title: 'File made',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showFileMadeExample(),
    note: 'StreamCard.media as a file card (files.open / files.share).',
    builder: (_) => const ChatScreen(),
  ),
  NovaRoute(
    name: 'ModelPicker',
    title: 'Model for this chat',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showChat('c1'),
    note: 'The model sheet over the chat: chat.setBrain, models.rows.',
    builder: (_) => const ChatScreen(openSheet: ChatSheet.model),
  ),
  NovaRoute(
    name: 'DeleteConfirm',
    title: 'Delete confirm',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showChat('c4'),
    note: 'Danger confirm card: Keep it / Delete, never Always allow.',
    builder: (_) => const ChatScreen(),
  ),
  NovaRoute(
    name: 'Missed',
    title: 'What did I miss',
    flow: 2,
    screen: 'Chat',
    preview: (h) => h.showChat('c3'),
    note: 'Digest cards; the turn read notifications, so replies ask first.',
    builder: (_) => const ChatScreen(),
  ),
];
