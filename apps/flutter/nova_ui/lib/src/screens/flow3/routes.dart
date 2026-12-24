// Flow 3 · Voice: Talk listening -> speaking; Microphone off; Bubble idle -> listening -> working -> approval -> result
//
// Talk, TalkSpeaking and MicDenied are one screen (TalkScreen); the five
// bubble boards are one preview screen (BubblePreviewScreen). `preview` puts
// the FakeHost into each board's state.
import '../../app/route.dart';
import 'bubble_preview.dart';
import 'talk_screen.dart';

const _heard = 'Turn on the torch and ';
const _spoken = 'Torch is on. I set a reminder for ';
const _bubbleHeard = 'Reply to this comment and say ';

List<NovaRoute> flow3Routes() => [
  NovaRoute(
    name: 'Talk',
    title: 'Talk, listening',
    flow: 3,
    shell: false,
    preview: (h) => h
      ..clearChat()
      ..setVoice({'phase': 'Listening', 'partial': '${_heard}remind me to', 'talkMode': true, 'stableChars': _heard.length})
      ..setVoiceLevels(0.5, 0),
    builder: (_) => const TalkScreen(),
  ),
  NovaRoute(
    name: 'TalkSpeaking',
    title: 'Talk, speaking',
    flow: 3,
    screen: 'Talk',
    shell: false,
    preview: (h) => h
      ..showVoiceExample('talk')
      ..setVoice({'phase': 'Speaking', 'partial': '', 'talkMode': true, 'spokenChars': _spoken.length})
      ..setVoiceLevels(0, 0.5),
    builder: (_) => const TalkScreen(),
  ),
  NovaRoute(
    name: 'MicDenied',
    title: 'Microphone off',
    flow: 3,
    screen: 'Talk',
    shell: false,
    preview: (h) => h
      ..clearChat()
      ..setPerm({'microphone': false}),
    builder: (_) => const TalkScreen(),
  ),
  NovaRoute(
    name: 'BubbleIdle',
    title: 'Bubble, idle',
    flow: 3,
    screen: 'BubblePreview',
    shell: false,
    note: 'Preview only: the real bubble is native Compose (apps/flutter/BUBBLE.md).',
    preview: (h) => h.clearChat(),
    builder: (_) => const BubblePreviewScreen(),
  ),
  NovaRoute(
    name: 'BubbleListening',
    title: 'Bubble, listening',
    flow: 3,
    screen: 'BubblePreview',
    shell: false,
    preview: (h) => h
      ..clearChat()
      ..setVoice({'phase': 'Listening', 'partial': '${_bubbleHeard}thanks for', 'bubbleConversation': true, 'stableChars': _bubbleHeard.length})
      ..setVoiceLevels(0.5, 0),
    builder: (_) => const BubblePreviewScreen(),
  ),
  NovaRoute(
    name: 'BubbleWorking',
    title: 'Bubble, working',
    flow: 3,
    screen: 'BubblePreview',
    shell: false,
    preview: (h) => h
      ..showVoiceExample('working')
      ..setVoice({'phase': 'Thinking', 'partial': '', 'bubbleConversation': true}),
    builder: (_) => const BubblePreviewScreen(),
  ),
  NovaRoute(
    name: 'Bubble',
    title: 'Bubble, approval',
    flow: 3,
    screen: 'BubblePreview',
    shell: false,
    preview: (h) => h
      ..showVoiceExample('approval')
      ..setVoice({'phase': 'Listening', 'partial': '', 'bubbleConversation': true}),
    builder: (_) => const BubblePreviewScreen(),
  ),
  NovaRoute(
    name: 'BubbleResult',
    title: 'Bubble, result',
    flow: 3,
    screen: 'BubblePreview',
    shell: false,
    preview: (h) => h
      ..showVoiceExample('result')
      ..setVoice({'phase': 'Speaking', 'partial': '', 'bubbleConversation': true})
      ..setVoiceLevels(0, 0.5),
    builder: (_) => const BubblePreviewScreen(),
  ),
];
