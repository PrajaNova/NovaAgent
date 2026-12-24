// Flow 3 · Voice: Talk listening -> speaking; Microphone off; Bubble idle -> listening -> working -> approval -> result
//
// This file belongs to the flow 3 screen agent. List every board of the
// flow here; boards that are states of one real screen share `screen` and
// the same widget, with `preview` putting the FakeHost into that state.
import '../../app/route.dart';
import '../placeholder.dart';

List<NovaRoute> flow3Routes() => [
      NovaRoute(
        name: 'Talk',
        title: 'Talk, listening',
        flow: 3,
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Talk, listening', flow: 3, shell: false, note: 'Full-screen. voice.state phase Listening, voice.levels for the bars.'),
      ),
      NovaRoute(
        name: 'TalkSpeaking',
        title: 'Talk, speaking',
        flow: 3,
        screen: 'Talk',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Talk, speaking', flow: 3, shell: false, note: 'voice.state phase Speaking.'),
      ),
      NovaRoute(
        name: 'MicDenied',
        title: 'Microphone off',
        flow: 3,
        screen: 'Talk',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Microphone off', flow: 3, shell: false, note: 'perm.request microphone / perm.openSettings appDetails.'),
      ),
      NovaRoute(
        name: 'BubbleIdle',
        title: 'Bubble, idle',
        flow: 3,
        screen: 'BubblePreview',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Bubble, idle', flow: 3, shell: false, note: 'Preview only: the real bubble is native Compose.'),
      ),
      NovaRoute(
        name: 'BubbleListening',
        title: 'Bubble, listening',
        flow: 3,
        screen: 'BubblePreview',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Bubble, listening', flow: 3, shell: false, note: 'Preview only: the real bubble is native Compose.'),
      ),
      NovaRoute(
        name: 'BubbleWorking',
        title: 'Bubble, working',
        flow: 3,
        screen: 'BubblePreview',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Bubble, working', flow: 3, shell: false, note: 'Preview only: the real bubble is native Compose.'),
      ),
      NovaRoute(
        name: 'Bubble',
        title: 'Bubble, approval',
        flow: 3,
        screen: 'BubblePreview',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Bubble, approval', flow: 3, shell: false, note: 'Preview only: the real bubble is native Compose.'),
      ),
      NovaRoute(
        name: 'BubbleResult',
        title: 'Bubble, result',
        flow: 3,
        screen: 'BubblePreview',
        shell: false,
        builder: (_) => const PlaceholderScreen(title: 'Bubble, result', flow: 3, shell: false, note: 'Preview only: the real bubble is native Compose.'),
      ),
    ];
