// Flow 2 · Ask and act: Home -> Chat -> Working -> confirm; + Add -> File attached -> File made; Model for this chat; Delete; What did I miss
//
// Boards that are states of one real screen share `screen` and the same
// widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../../host/fake_host.dart';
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
    preview: (h) {
      h.showChat('c1');
      h.setModelRows([
        FakeHost.exampleModelRow(
          {
            'id': 'lfm3_1_7b',
            'name': 'LFM3 1.7B',
            'url': 'https://example.invalid/lfm3-1.7b-q4_0.gguf',
            'sizeBytes': 1073741824,
            'builtIn': true,
            'minTotalRamGb': 4.0,
            'maxContextTokens': 32768,
            'summary': 'Example: the default. Fast and good with tools.',
            'tools': true,
          },
          {'state': 'Ready'},
          active: true,
          downloaded: 1073741824,
        ),
        FakeHost.exampleModelRow(
          {
            'id': 'qwen3_5_2b',
            'name': 'Qwen3.5 2B',
            'url': 'https://example.invalid/qwen3.5-2b-q4_0.gguf',
            'sizeBytes': 1073741824,
            'builtIn': true,
            'minTotalRamGb': 4.0,
            'maxContextTokens': 32768,
            'summary': 'Example: a little slower, careful answers.',
            'tools': true,
          },
          {'state': 'NotDownloaded'},
        ),
      ]);
    },
    note: 'The model sheet over the chat: chat.setBrain, models.rows.',
    builder: (_) => const ChatScreen(openSheet: ChatSheet.model),
  ),
  NovaRoute(
    name: 'DeleteConfirm',
    title: 'Delete confirm',
    flow: 2,
    screen: 'Chat',
    preview: (h) {
      h.showChat('c4');
      h.setChatTitle('c4', 'Notes'); // Example title matching DeleteConfirm board.
    },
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
